#!/usr/bin/env bash
set +x
set -euo pipefail

export -n LUNA_KEYSTORE_FILE LUNA_KEYSTORE_PASSWORD LUNA_KEY_ALIAS LUNA_KEY_PASSWORD
unset LUNA_KEYSTORE_BASE64

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

case ${1-} in
    check) tag=${4-} ;;
    sign-local) output=$2; tag='' ;;
    sign) output=${4:?Supply the output directory}; tag=${5-} ;;
    *) fail 'Usage: release-apk.sh check|sign-local|sign apk-directory mapping.txt [sign-output] [tag]' ;;
esac
apk="$2/app-release-unsigned.apk"
mapping=$3
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
tools="$sdk/build-tools/36.0.0"
[[ -x $tools/apksigner ]] || fail "Set ANDROID_HOME to the SDK with Build Tools 36.0.0."
[[ -s $mapping ]] || fail "Missing R8 mapping file."

metadata=$(jq -ers --arg tag "$tag" '
    select(length == 1) | .[0]
    | select(.applicationId == "com.lunanet.app" and .variantName == "release"
        and .artifactType.type == "APK" and (.elements | length) == 1)
    | .elements[0]
    | select(.type == "SINGLE" and .filters == [] and .outputFile == "app-release-unsigned.apk"
        and (.versionCode | type == "number" and . > 0 and floor == .)
        and (.versionName | test("^[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z.-]+)?(\\+[0-9A-Za-z.-]+)?\\z"))
        and ($tag == "" or ("v" + .versionName) == $tag))
    | [.versionName, .versionCode] | @tsv
' "$2/output-metadata.json") || fail 'Expected one Luna Net release APK and a matching version tag.'
read -r version code <<< "$metadata"

badging=$("$tools/aapt2" dump badging "$apk")
expected="package: name='com.lunanet.app' versionCode='$code' versionName='$version'"
[[ "${badging%%$'\n'*} " == "$expected "* ]] || fail "APK package or version differs from build metadata."
grep -Fxq "minSdkVersion:'29'" <<< "$badging" || fail "Expected Android 10 as the minimum SDK."
grep -Fxq "targetSdkVersion:'37'" <<< "$badging" || fail "Unexpected target SDK."
grep -Fxq "native-code: 'arm64-v8a' 'x86_64'" <<< "$badging" || fail "Unexpected Android ABIs."
grep -Fxq "uses-permission: name='android.permission.INTERNET'" <<< "$badging" || fail "Missing network permission."
manifest=$("$tools/aapt2" dump xmltree "$apk" --file AndroidManifest.xml)
if grep -Eq ':(debuggable|testOnly)\([^)]+\)=true' <<< "$manifest"; then
    fail "Refusing a debuggable or test-only release."
fi
for flag in allowBackup usesCleartextTraffic; do
    grep -Eq ":${flag}\([^)]+\)=false" <<< "$manifest" || fail "Expected $flag to be disabled."
done
grep -Fq '"android.permission.BIND_VPN_SERVICE"' <<< "$manifest" || fail "Missing VPN service permission."
python3 "$(dirname "$0")/check-package.py" "$apk" "$mapping"
if "$tools/apksigner" verify "$apk" >/dev/null 2>&1; then
    fail "Refusing to replace an existing APK signature."
fi
"$tools/zipalign" -c -P 16 4 "$apk"
if [[ $1 == check ]]; then
    exit 0
fi

: "${LUNA_KEYSTORE_FILE:?Supply the signing keystore}"
: "${LUNA_KEYSTORE_PASSWORD:?Supply the keystore password}"
: "${LUNA_KEY_ALIAS:?Supply the signing alias}"
: "${LUNA_KEY_PASSWORD:?Supply the key password}"

fingerprint=$(LUNA_KEYSTORE_PASSWORD=$LUNA_KEYSTORE_PASSWORD keytool -exportcert \
    -keystore "$LUNA_KEYSTORE_FILE" -storepass:env LUNA_KEYSTORE_PASSWORD -alias "$LUNA_KEY_ALIAS" \
    | sha256sum | cut -d ' ' -f 1)
if [[ -n ${LUNA_CERT_SHA256-} ]]; then
    expected_cert=${LUNA_CERT_SHA256//:/}
    [[ $(tr '[:upper:]' '[:lower:]' <<< "$expected_cert") == "$fingerprint" ]] || fail "Unexpected release certificate."
fi

if [[ $1 == sign-local ]]; then
    name=app-release
else
    name="LunaNet-$version"
    for suffix in .apk .apk.sha256 -signing-certificate.txt -mapping.txt; do
        path="$output/$name$suffix"
        [[ ! -e $path && ! -L $path ]] || fail "Refusing to overwrite $path"
    done
fi

# Stage on the same filesystem so the verified APK can be renamed or linked atomically.
umask 077
mkdir -p "$output"
work=$(mktemp -d "$output/.release.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
signed="$work/$name.apk"
report="$work/$name-signing-certificate.txt"
LUNA_KEYSTORE_PASSWORD=$LUNA_KEYSTORE_PASSWORD LUNA_KEY_PASSWORD=$LUNA_KEY_PASSWORD \
    "$tools/apksigner" sign --ks "$LUNA_KEYSTORE_FILE" --ks-key-alias "$LUNA_KEY_ALIAS" \
    --ks-pass env:LUNA_KEYSTORE_PASSWORD --key-pass env:LUNA_KEY_PASSWORD --v4-signing-enabled false \
    --out "$signed" "$apk"
"$tools/zipalign" -c -P 16 4 "$signed"
"$tools/apksigner" verify --verbose --print-certs "$signed" > "$report"
grep -Fx "Signer #1 certificate SHA-256 digest: $fingerprint" "$report" || fail "Signing certificate mismatch."

if [[ $1 == sign-local ]]; then
    [[ ! -d "$output/$name.apk" ]] || fail "Expected a file at $output/$name.apk"
    mv -f "$signed" "$output/$name.apk"
    echo "Signed APK: $output/$name.apk"
    exit 0
fi

cp "$mapping" "$work/$name-mapping.txt"
(cd "$work" && sha256sum "$name.apk" > "$name.apk.sha256")
ln "$work/$name.apk" "$output/"
ln "$work/$name.apk.sha256" "$report" "$work/$name-mapping.txt" "$output/"
echo "Signed release: $output/$name.apk"
