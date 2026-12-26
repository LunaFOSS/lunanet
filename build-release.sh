#!/usr/bin/env bash
set +x
set -euo pipefail

# Keep credentials out of Gradle, test workers and all other child processes.
export -n LUNA_KEYSTORE_FILE LUNA_KEYSTORE_PASSWORD LUNA_KEY_ALIAS LUNA_KEY_PASSWORD
unset LUNA_KEYSTORE_BASE64

usage() {
    cat <<'EOF'
Usage: ./build-release.sh [keystore [alias]]

Verify and sign a local release with an existing key. The defaults are
~/LunaSigning/lunanet/release.jks and alias lunanet. Relative paths
start in the current directory. Missing passwords are prompted for privately.
You can also set LUNA_KEYSTORE_FILE, LUNA_KEY_ALIAS, LUNA_KEYSTORE_PASSWORD
and LUNA_KEY_PASSWORD in the environment.

Requires Bash, jq, sha256sum, Python 3 and the documented Android and Go toolchains.
Each successful run replaces app/build/outputs/apk/release/app-release.apk.
EOF
}

fail() {
    printf '%s\n' "$1" >&2
    exit 1
}

password() {
    [[ -t 0 ]] || fail "Set $1 or run in a terminal."
    IFS= read -r -s -p "$2" "$1" || fail "Input cancelled."
    printf '\n' >&2
}

if [[ ${1-} == --help || ${1-} == -h ]]; then
    usage
    exit 0
fi
if (( $# > 2 )); then
    usage >&2
    exit 1
fi

LUNA_KEYSTORE_FILE=${1-${LUNA_KEYSTORE_FILE-$HOME/LunaSigning/lunanet/release.jks}}
LUNA_KEY_ALIAS=${2-${LUNA_KEY_ALIAS-lunanet}}
[[ -n $LUNA_KEY_ALIAS ]] || fail "Key alias is required."
[[ -f $LUNA_KEYSTORE_FILE && -r $LUNA_KEYSTORE_FILE ]] || fail "Specify a readable keystore file."
if [[ $LUNA_KEYSTORE_FILE != /* ]]; then
    LUNA_KEYSTORE_FILE="$PWD/$LUNA_KEYSTORE_FILE"
fi

CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
bash .github/scripts/check-engine.sh
./gradlew :check :app:assembleDebug :app:assembleRelease -PsignReleaseWithDebugKey=false
python3 tools/notices.py --check --apk app/build/outputs/apk/release/app-release-unsigned.apk

if [[ -z ${LUNA_KEYSTORE_PASSWORD-} ]]; then
    password LUNA_KEYSTORE_PASSWORD 'Keystore password: '
fi
[[ -n $LUNA_KEYSTORE_PASSWORD ]] || fail "Keystore password is required."
if [[ -z ${LUNA_KEY_PASSWORD-} ]]; then
    password LUNA_KEY_PASSWORD 'Key password (Enter for keystore password): '
    LUNA_KEY_PASSWORD=${LUNA_KEY_PASSWORD:-$LUNA_KEYSTORE_PASSWORD}
fi

export LUNA_KEYSTORE_FILE LUNA_KEY_ALIAS LUNA_KEYSTORE_PASSWORD LUNA_KEY_PASSWORD
exec bash .github/scripts/release-apk.sh sign-local "$PWD/app/build/outputs/apk/release" \
    app/build/outputs/mapping/release/mapping.txt
