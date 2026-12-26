#!/usr/bin/env bash
# Exercise CI without network access or a Gradle build.
set -euo pipefail
trap 'echo "CI script test failed at line $LINENO" >&2' ERR
scripts=$(realpath "$(dirname "$0")")
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

# Supply a tiny runtime with a known digest. Simulate a rate limit followed by
# a successful download, and a corrupt cache followed by an invalid response.
cp "$scripts/prepare-robolectric.sh" .
jar=android-all-instrumented-example.jar
item=org/robolectric/android-all-instrumented/example/$jar
echo "$(printf 'good' | sha256sum | cut -d ' ' -f 1)  $item" > robolectric.sha256
sleep() { echo "$1" >> waits; }
curl() {
    local dest=${@: -2:1} url=${!#}
    echo "$url" >> fetches
    if [[ $url == https://maven-central.storage-download.googleapis.com/* ]]; then
        return 22
    fi
    printf '%s' "$payload" > "$dest"
}
export -f curl sleep
export payload=good
bash prepare-robolectric.sh cache > output 2>&1
[[ $(cat "cache/sdk/$jar") == good && $(wc -l < fetches) == 2 ]]
bash prepare-robolectric.sh cache > output 2>&1
[[ $(wc -l < fetches) == 2 ]]
echo corrupt > "cache/maven/$item"
if payload=bad bash prepare-robolectric.sh cache > output 2>&1; then
    echo 'Accepted an invalid runtime' >&2
    exit 1
fi
[[ $(cat "cache/maven/$item") == corrupt ]]
bash prepare-robolectric.sh cache > output 2>&1
[[ $(cat "cache/sdk/$jar") == good ]]

cat > gradlew <<'GRADLE'
#!/usr/bin/env bash
echo "$LUNA_MAVEN_MIRROR" >> attempts
if [[ $result == transient && $LUNA_MAVEN_MIRROR == false ]]; then exit 0; fi
echo 'Unrelated output containing HTTP status code 429'
echo '* What went wrong:'
case "$result" in
    transient) echo 'Could not GET artifact. Received status code 429 from server' ;;
    plugin) echo 'Plugin Repositories (could not resolve plugin artifact)' ;;
    test) echo 'There were failing tests.' ;;
    missing) echo 'Could not GET artifact. Received status code 404 from server' ;;
esac
echo '* Try:'
exit 42
GRADLE
chmod +x gradlew
result=transient bash "$scripts/ci-gradle.sh" :check > output 2>&1
[[ $(cat attempts) == $'true\nfalse' ]]
for result in plugin test missing; do
    : > attempts
    : > waits
    status=0
    result=$result bash "$scripts/ci-gradle.sh" :check > output 2>&1 || status=$?
    [[ $status == 42 ]]
    if [[ $result == plugin ]]; then
        [[ $(cat attempts) == $'true\nfalse\ntrue' && $(cat waits) == $'10\n30' ]]
    else
        [[ $(cat attempts) == true && ! -s waits ]]
    fi
done
echo 'CI download and retry tests passed.'

# Prefer a fresh verification to using a fork's run, an expired artifact or a
# success superseded by a failed verification of the same commit.
export GITHUB_REPOSITORY=example/project GITHUB_REF_NAME=v1.0.0 GITHUB_SHA=source
export GITHUB_OUTPUT="$work/outputs" GITHUB_RUN_ID=50 REPOSITORY_ID=1
gh() {
    case "$*" in
        */workflows/ci.yml/runs*)
            cat <<'JSON'
[{"workflow_runs":[
  {"id":40,"run_attempt":1,"event":"push","status":"completed","head_sha":"source","head_repository":{"id":2}},
  {"id":35,"run_attempt":1,"event":"workflow_dispatch","status":"completed","head_sha":"source","head_repository":{"id":1}},
  {"id":30,"run_attempt":1,"event":"pull_request","status":"completed","head_sha":"source","head_repository":{"id":1}},
  {"id":20,"run_attempt":2,"event":"push","status":"completed","head_sha":"source","head_repository":{"id":1}},
  {"id":10,"run_attempt":1,"event":"push","status":"completed","head_sha":"source","head_repository":{"id":1}}
]}]
JSON
            ;;
        */runs/20/attempts/2/jobs) printf '{"jobs":[{"name":"Verify","conclusion":"%s"}]}\n' "$result" ;;
        */runs/20/artifacts*)
            printf '{"artifacts":[{"id":90,"name":"verified-release-branch-1","expired":false},
              {"id":91,"name":"verified-release-branch-2","expired":%s},
              {"id":92,"name":"verified-release-tag-2","expired":false}]}\n' "$expired"
            ;;
        */runs/10/attempts/1/jobs) echo '{"jobs":[{"name":"Verify","conclusion":"success"}]}' ;;
        */runs/10/artifacts*) echo '{"artifacts":[]}' ;;
        */git/ref/tags/*) echo 'tag annotated' ;;
        */git/tags/annotated*) echo "commit $target" ;;
        */releases\?*) echo "$existing" ;;
        *) return 1 ;;
    esac
}
export -f gh
export expired=false result=success target=source existing=v0.1.0
bash "$scripts/reuse-verified-release.sh"
[[ $(cat "$GITHUB_OUTPUT") == $'artifact-id=91\nrun-id=20' ]]
: > "$GITHUB_OUTPUT"
result=failure bash "$scripts/reuse-verified-release.sh"
[[ ! -s $GITHUB_OUTPUT ]]
expired=true bash "$scripts/reuse-verified-release.sh"
[[ ! -s $GITHUB_OUTPUT ]]
bash "$scripts/check-release-tag.sh"
if target=moved bash "$scripts/check-release-tag.sh" > output 2>&1; then exit 1; fi
if existing=v1.0.0 bash "$scripts/check-release-tag.sh" > output 2>&1; then exit 1; fi
echo 'CI release guard tests passed.'
