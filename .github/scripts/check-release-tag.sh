#!/usr/bin/env bash
set -euo pipefail

# A lightweight tag names the commit directly. Follow annotated tags to
# the commit before comparing it with the verified source.
ref=$(gh api "repos/$GITHUB_REPOSITORY/git/ref/tags/$GITHUB_REF_NAME" --jq '.object | [.type, .sha] | @tsv')
read -r kind sha <<< "$ref"
while [[ $kind == tag ]]; do
    ref=$(gh api "repos/$GITHUB_REPOSITORY/git/tags/$sha" --jq '.object | [.type, .sha] | @tsv')
    read -r kind sha <<< "$ref"
done
if [[ $kind != commit || $sha != "$GITHUB_SHA" ]]; then
    echo "The release tag moved after verification." >&2
    exit 1
fi

# Listing with write access includes drafts. A failed query must stop the release.
tags=$(gh api --paginate "repos/$GITHUB_REPOSITORY/releases?per_page=100" --jq '.[].tag_name')
if grep -Fxq -- "$GITHUB_REF_NAME" <<< "$tags"; then
    echo "A release or draft already exists for this tag. Review it manually." >&2
    exit 1
fi
