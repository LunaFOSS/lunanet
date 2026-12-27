#!/usr/bin/env bash
set -euo pipefail
trap 'echo "CI script test failed at line $LINENO" >&2' ERR
scripts=$(realpath "$(dirname "$0")")
bash "$scripts/test-ci-downloads.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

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
