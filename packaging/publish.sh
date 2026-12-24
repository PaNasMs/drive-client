#!/usr/bin/env bash
set -euo pipefail

version=$(python3 -c 'import xml.etree.ElementTree as ET; print(ET.parse("pom.xml").findtext("{*}version"))')
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
tag=v$version
[[ $GITHUB_REF == refs/heads/main || $GITHUB_REF == "refs/tags/$tag" ]]
export GH_REPO=$GITHUB_REPOSITORY

cd packages
files=(PaNas-Drive-"$version"-{linux-x86_64.{deb,rpm},windows-x86_64.{exe,msi},darwin-{x86_64,arm64}.dmg})
for file in "${files[@]}"; do
  test -s "$file"
done
sha256sum "${files[@]}" > SHA256SUMS

# A rerun may resume a draft, but must never replace a published installer.
state=$(gh api --paginate "repos/$GH_REPO/releases" |
  jq -r --arg tag "$tag" '.[] | select(.tag_name == $tag) | if .draft then "draft" else "published" end')
if [[ $state == published ]]; then
  echo "$tag is already published."
  exit 0
fi
if [[ $state != draft && $GITHUB_REF == refs/heads/main ]]; then
  head=$(gh api "repos/$GH_REPO/commits/main" --jq .sha)
  if [[ $head != "$GITHUB_SHA" ]]; then
    echo "A newer main build owns publication."
    exit 0
  fi
fi
refs="repos/$GH_REPO/git"
existing=$(gh api "$refs/matching-refs/tags/$tag" --jq ".[] | select(.ref == \"refs/tags/$tag\") | .ref")
if [[ -z $existing ]]; then
  gh api -X POST "$refs/refs" -f ref="refs/tags/$tag" -f sha="$GITHUB_SHA" --silent
fi
test "$(gh api "repos/$GH_REPO/commits/$tag" --jq .sha)" = "$GITHUB_SHA"

if [[ $state != draft ]]; then
  printf 'Source commit %s\nBuild %s/actions/runs/%s\n' "$GITHUB_SHA" "$GITHUB_SERVER_URL/$GH_REPO" "$GITHUB_RUN_ID" > ../notes
  printf '\nSee the [installation guide](https://github.com/%s/blob/%s/README.md) for filesystem drivers and platform limitations. The installers lack platform code signatures.\n' "$GH_REPO" "$GITHUB_SHA" >> ../notes
  gh release create "$tag" --verify-tag --draft --title "PaNas Drive $version" --notes-file ../notes
fi
gh release upload "$tag" "${files[@]}" SHA256SUMS --clobber
gh release edit "$tag" --draft=false
