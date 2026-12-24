#!/usr/bin/env bash
# Moves the radio connected with adb to the test server on this computer, and back. See radio-test.md.
#
#   radio-test.sh to-test <debug apk>      back up, install, connect to the test server
#   radio-test.sh back <release apk>       restore, install, check the original server, lock
#   radio-test.sh key <name> <seconds> [times] [gap]    press a key: ptt ok vol-down vol-up power
#
# With more than one radio connected: ANDROID_SERIAL=usb:<port> radio-test.sh ...
# to-test reads TEST_HOST, TEST_PORT and TEST_PASSWORD. Backups hold passwords and stay outside the
# repository, in RADIO_TEST_DIR (default ~/.rustptt-radio-test), until "back" has succeeded.
set -euo pipefail

export MSYS_NO_PATHCONV=1 # Git Bash must not rewrite the paths on the radio
app=se.lublin.mumla
config=/sdcard/mumla_config.json
private="databases shared_prefs files no_backup"
name=radio-test
here=$(cd "$(dirname "$0")" && pwd)
die() { echo "error: $*" >&2; exit 1; }
sh_() { adb shell "$@" </dev/null | tr -d '\r'; }
local_path() { if command -v cygpath >/dev/null; then cygpath -m "$1"; else echo "$1"; fi; }

# Where the app is connected to, as the kernel writes it; empty without a connection.
remote() {
  local uid
  uid=$(sh_ dumpsys package $app | awk -F'[= ]+' '/userId=/ && !n++ { print $3 }')
  sh_ 'cat /proc/net/tcp /proc/net/tcp6' |
    awk -v u="$uid" '$4 == "01" && $8 == u { print substr($3, length($3) - 12) }' | sort -u
}
key() { # name seconds [times] [gap]
  local dev code
  case $1 in
    vol-down) dev=0 code=62 ;; power) dev=0 code=116 ;; ok) dev=1 code=108 ;;
    vol-up) dev=2 code=115 ;; ptt) dev=2 code=59 ;; *) die "unknown key $1" ;;
  esac
  sh_ "e=/dev/input/event$dev; i=0; while [ \$i -lt ${3:-1} ]; do [ \$i -gt 0 ] && sleep ${4:-0.2}
    sendevent \$e 1 $code 1; sendevent \$e 0 0 0; sleep $2; sendevent \$e 1 $code 0; sendevent \$e 0 0 0
    i=\$((i+1)); done"
}
locked() { [ "$(sh_ settings get global theater_mode_on)" = 1 ]; }
files_of() { python -c '
import hashlib, sys, tarfile
t = tarfile.open(sys.argv[1])
for m in sorted((m for m in t if m.isfile()), key=lambda m: m.name):
    print(hashlib.md5(t.extractfile(m).read()).hexdigest(), m.name)' "$1"; }
save_private() { adb exec-out run-as $app tar cf - $private </dev/null >"$1" 2>/dev/null; }

to_test() {
  : "${TEST_HOST:?}" "${TEST_PORT:?}" "${TEST_PASSWORD:?}"
  [ ! -e "$dir" ] || die "$dir exists: the radio is already moved, or an earlier run stopped. Run \"back\" first."
  local before
  before=$(remote)
  [ -n "$before" ] || die "the app is not connected, so \"back\" could not check the server later"
  mkdir -p "$dir"
  echo "$before" >"$dir/remote"
  sh_ settings get global wifi_on >"$dir/wifi"
  adb pull $config "$dir/config.json" >/dev/null
  "$here/install-radio.sh" "$1"
  sh_ am force-stop $app
  save_private "$dir/data.tar" || die "cannot read the app's files: is this the debug apk?"
  files_of "$dir/data.tar" | grep 'mumble.db$' >/dev/null || die "the backup in $dir is not complete; nothing was changed yet"
  touch "$dir/complete"

  sh_ svc wifi enable
  printf '{"defaultServer":"Test","servers":[{"name":"Test","host":"%s","port":%s,"username":"%s","password":"%s"}]}' \
    "$TEST_HOST" "$TEST_PORT" $name "$TEST_PASSWORD" >"$dir/test.json"
  adb push "$dir/test.json" $config >/dev/null
  sh_ am start -n $app/.app.MumlaActivity >/dev/null
  for _ in $(seq 20); do
    sleep 2
    # The notification shows the name we are connected with.
    if sh_ dumpsys notification --noredact | grep "android.text=.*$name" >/dev/null; then
      echo "ok: connected to the test server as $name"; return
    fi
  done
  die "not connected to the test server; \"back\" undoes this"
}

back() {
  [ -e "$dir/complete" ] || die "no complete backup in $dir"
  sh_ run-as $app true 2>/dev/null || die "install the debug apk of this version first: only it can restore"
  sh_ am force-stop $app
  adb push "$dir/data.tar" /data/local/tmp/d.tar >/dev/null
  sh_ "run-as $app rm -rf $private; cat /data/local/tmp/d.tar | run-as $app tar xf -; rm /data/local/tmp/d.tar"
  adb push "$dir/config.json" $config >/dev/null
  save_private "$dir/after.tar"
  [ "$(files_of "$dir/data.tar")" = "$(files_of "$dir/after.tar")" ] || die "the restored files differ from $dir"
  echo "ok: settings restored"
  [ "$(cat "$dir/wifi")" != 0 ] || sh_ svc wifi disable
  "$here/install-radio.sh" "$1"
  local ok=
  for _ in $(seq 30); do
    sleep 2
    if remote | grep -xFf "$dir/remote" >/dev/null; then ok=1; break; fi
  done
  [ -n "$ok" ] || die "not connected to the original server; the backup stays in $dir"
  echo "ok: connected to the original server"
  sh_ input keyevent 224; sleep 1
  locked || key vol-down 1.5
  sleep 2
  locked || die "the radio did not lock; the backup stays in $dir"
  echo "ok: locked, Wi-Fi $(sh_ settings get global wifi_on)"
  sh_ dumpsys package $app | grep -E 'versionCode|versionName'
  rm -r "$dir"
}

case ${1:-} in
  key) [ $# -ge 3 ] || die "key <name> <seconds> [times] [gap]"; shift; key "$@"; exit ;;
  to-test | back) [ $# -eq 2 ] && [ -f "$2" ] || die "$1 needs an apk" ;;
  *) sed -n '2,12s/^# \{0,1\}//p' "$0" >&2; exit 2 ;;
esac
radio=$(sh_ getprop ro.serialno)
[ -n "$radio" ] || die "no radio"
dir=$(local_path "${RADIO_TEST_DIR:-$HOME/.rustptt-radio-test}")/$radio
umask 077
if [ "$1" = back ]; then back "$(local_path "$2")"; else to_test "$(local_path "$2")"; fi
