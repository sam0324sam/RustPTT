#!/usr/bin/env bash
# Checks the two APKs of one build before anything is published:
#   - the release APK is not debuggable, the debug APK is
#   - both are the same app, versionCode and signing key, so either installs over the other
#     and the app data and granted permissions stay
#
#   check-apks.sh <release.apk> <debug.apk> <version_code> <version_name>
#
# Needs $ANDROID_HOME with build-tools, and Java.
set -euo pipefail

[ $# -eq 4 ] || { echo "usage: check-apks.sh <release.apk> <debug.apk> <version_code> <version_name>" >&2; exit 2; }
release=$1 debug=$2 version_code=$3 version_name=$4
for apk in "$release" "$debug"; do
  [ -f "$apk" ] || { echo "error: $apk is not a file" >&2; exit 2; }
done

tools=$(printf '%s\n' "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -n 1)
apksigner=${tools}apksigner
[ -f "$apksigner" ] || apksigner=${tools}apksigner.bat # Windows

cert() {
  "$apksigner" verify --print-certs "$1" | tr -d '\r' | sed -n 's/^.*certificate SHA-256 digest: //p'
}

failed=0
check() { # WHAT EXPECTED ACTUAL
  if [ "$2" = "$3" ]; then echo "ok: $1 = $3"; else echo "FAIL: $1: expected '$2', got '$3'" >&2; failed=1; fi
}

check_apk() { # LABEL APK VERSION_NAME DEBUGGABLE
  local info
  info=$("${tools}aapt2" dump badging "$2" | tr -d '\r')
  check "$1 package" "se.lublin.mumla" "$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$info")"
  check "$1 versionCode" "$version_code" "$(sed -n "s/^package:.* versionCode='\([^']*\)'.*/\1/p" <<<"$info")"
  check "$1 versionName" "$3" "$(sed -n "s/^package:.* versionName='\([^']*\)'.*/\1/p" <<<"$info")"
  check "$1 debuggable" "$4" "$(grep -q '^application-debuggable' <<<"$info" && echo yes || echo no)"
}

check_apk release "$release" "$version_name" no
check_apk debug "$debug" "$version_name-debug" yes
release_cert=$(cert "$release")
[ -n "$release_cert" ] || { echo "FAIL: the release APK is not signed" >&2; failed=1; }
check "debug signing certificate" "$release_cert" "$(cert "$debug")"
exit "$failed"
