#!/usr/bin/env bash
# Installs the app on the radio connected with adb and grants what only adb can grant. A new radio,
# or one where the app was removed, needs this once; updates keep the permissions.
#
#   install-radio.sh <apk>
#
# With more than one device connected, choose one: ANDROID_SERIAL=<serial> install-radio.sh <apk>
set -euo pipefail

[ $# -eq 1 ] && [ -f "$1" ] || { echo "usage: install-radio.sh <apk>" >&2; exit 2; }
app=se.lublin.mumla

adb install -r "$1"
# READ_LOGS: the app sees the keys while the screen is off. WRITE_SECURE_SETTINGS: keys do not light a locked screen.
for permission in READ_LOGS WRITE_SECURE_SETTINGS; do
  adb shell pm grant "$app" "android.permission.$permission"
  state=$(adb shell dumpsys package "$app")
  grep -q "android.permission.$permission: granted=true" <<<"$state" ||
    { echo "error: $permission was not granted" >&2; exit 1; }
  echo "ok: $permission"
done
# READ_LOGS only counts for a process started after the grant.
adb shell am force-stop "$app"
adb shell am start -n "$app/.app.MumlaActivity"
