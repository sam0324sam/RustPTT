#!/usr/bin/env bash
# Prints the version numbers app/build.gradle bakes into the APK, as lines that can be
# appended to $GITHUB_OUTPUT. Usage: version-info.sh [<commit>]  (default HEAD)
set -euo pipefail

if [ "$(git rev-parse --is-shallow-repository)" = "true" ]; then
  echo "version-info.sh: shallow clone; versionCode needs full history (use fetch-depth: 0)" >&2
  exit 3
fi

commit="${1:-HEAD}"
if ! full="$(git rev-parse --verify --quiet "${commit}^{commit}")"; then
  echo "version-info.sh: cannot resolve commit '$commit'" >&2
  exit 2
fi

count="$(git rev-list --count "$full")"
tag="$(git describe --tags --match 'v*' --abbrev=0 "$full" 2>/dev/null || true)"
name="${tag#v}"
[ -n "$name" ] || name="2.2.0"

echo "version_code=$((3070300 + count))"
echo "version_name=$name"
echo "commit=$(git rev-parse --short=7 "$full")"
