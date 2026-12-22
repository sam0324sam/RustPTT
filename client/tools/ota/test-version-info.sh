#!/usr/bin/env bash
# Tests client/tools/ota/version-info.sh against a throwaway git repo.
set -euo pipefail

SCRIPT="$(cd "$(dirname "$0")" && pwd)/version-info.sh"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
cd "$WORK"
git init -q .
g() { git -c user.name=t -c user.email=t@example.invalid "$@"; }
g commit -q --allow-empty -m one
C1="$(git rev-parse HEAD)"
g commit -q --allow-empty -m two
C2="$(git rev-parse HEAD)"
g commit -q --allow-empty -m three
HEAD7="$(git rev-parse --short=7 HEAD)"
C17="$(git rev-parse --short=7 "$C1")"

fail=0
check() { # name expected actual
  if [ "$2" != "$3" ]; then
    echo "FAIL: $1"
    diff <(printf '%s\n' "$2") <(printf '%s\n' "$3") || true
    fail=1
  fi
}

out="$(bash "$SCRIPT")"
check "no tag, HEAD" "version_code=3070303
version_name=2.2.0
commit=$HEAD7" "$out"

git tag "v1.4.0" "$C2"
out="$(bash "$SCRIPT")"
check "tag on commit 2, HEAD" "version_code=3070303
version_name=1.4.0
commit=$HEAD7" "$out"

out="$(bash "$SCRIPT" "$C1")"
check "first commit argument" "version_code=3070301
version_name=2.2.0
commit=$C17" "$out"

rc=0
bash "$SCRIPT" nope >/dev/null 2>&1 || rc=$?
check "unresolvable commit exit code" "2" "$rc"

# A shallow clone must be refused, not yield a too-low versionCode.
SHALLOW="$WORK/shallow"
git clone -q --depth 1 "file://$WORK" "$SHALLOW"
rc=0
(cd "$SHALLOW" && bash "$SCRIPT" >/dev/null 2>&1) || rc=$?
check "shallow clone exit code" "3" "$rc"

[ "$fail" -eq 0 ] || exit 1
echo ok
