#!/usr/bin/env bash
set -euo pipefail

runs=$(gh api --paginate --slurp --method GET "repos/$GITHUB_REPOSITORY/actions/workflows/ci.yml/runs" \
    -f head_sha="$GITHUB_SHA" -f per_page=100)
candidates=$(jq -r --arg sha "$GITHUB_SHA" --arg repo "$REPOSITORY_ID" --arg current "$GITHUB_RUN_ID" '
    [.[].workflow_runs[]
        | select(.head_sha == $sha and (.head_repository.id | tostring) == $repo
            and (.id | tostring) != $current and .event == "push"
            and .status == "completed")]
    | sort_by(.id) | reverse | .[] | [.id, .run_attempt] | @tsv
' <<< "$runs")

while IFS=$'\t' read -r run attempt; do
    [[ -n "$run" ]] || continue
    jobs=$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$run/attempts/$attempt/jobs")
    result=$(jq -r '.jobs[] | select(.name == "Verify") | .conclusion // empty' <<< "$jobs")
    case "$result" in
        success)
            artifacts=$(gh api --method GET "repos/$GITHUB_REPOSITORY/actions/runs/$run/artifacts" \
                -f name="verified-release-branch-$attempt")
            artifact=$(jq -r --arg name "verified-release-branch-$attempt" '
                .artifacts[] | select(.name == $name and .expired == false) | .id
            ' <<< "$artifacts")
            if [[ -n "$artifact" ]]; then
                printf 'artifact-id=%s\nrun-id=%s\n' "$artifact" "$run" >> "$GITHUB_OUTPUT"
                printf 'Reusing the verified build of %s from run %s.\n' "$GITHUB_SHA" "$run"
                exit 0
            fi
            ;;
        failure|timed_out)
            echo "Verification failed in run $run. Verifying this commit again."
            exit 0
            ;;
    esac
done <<< "$candidates"
