#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../../engine"

# Keep dependency retries separate from compilation and test failures.
log=$(mktemp)
trap 'rm -f "$log"' EXIT
for delay in 0 10 30; do
    if (( delay )); then sleep "$delay"; fi
    if go mod download 2>&1 | tee "$log"; then break; fi
    if (( delay == 30 )) || ! grep -Eiq '429|5[0-9]{2} |timeout|timed out|connection (reset|refused)|temporary failure' "$log"; then
        exit 1
    fi
done
go mod verify
unformatted=$(gofmt -l .)
if [[ -n $unformatted ]]; then
    printf 'Run gofmt on these files\n%s\n' "$unformatted" >&2
    exit 1
fi

tags=$(cat tags)
go vet -mod=readonly -tags "$tags" ./...
go test -mod=readonly -race -count=1 -tags "$tags" ./...
# Only the local test peer needs to advertise a subnet.
go test -mod=readonly -race -count=1 -tags "${tags/ts_omit_advertiseroutes,/}" -run '^TestTailnetLocalRegistration$' ./tailnet
