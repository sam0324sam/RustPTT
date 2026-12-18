#!/usr/bin/env bash
# Tests push-ota.sh against the real rustptt-ota-receive from the RustPTT-Server repo, inside a
# throwaway debian:trixie container (nothing on this PC is touched):
#   bash tools/ota/test-push-ota.sh [path/to/RustPTT-Server/rust/rustptt-server/deploy/ota]
# The receiver directory can also come from RUSTPTT_OTA_DEPLOY_DIR.
set -euo pipefail
export MSYS_NO_PATHCONV=1
here=$(cd "$(dirname "$0")" && pwd)
recv_dir=${1:-${RUSTPTT_OTA_DEPLOY_DIR:-$here/../../../RustPTT-Server/rust/rustptt-server/deploy/ota}}
[ -f "$recv_dir/rustptt-ota-receive" ] || { echo "rustptt-ota-receive not found in $recv_dir" >&2; exit 2; }
winpath() { (cd "$1" && (pwd -W 2>/dev/null || pwd)); }

exec docker run --rm -v "$(winpath "$here"):/client:ro" -v "$(winpath "$recv_dir"):/ota:ro" debian:trixie bash -c '
set -u
apt-get update -q >/dev/null && DEBIAN_FRONTEND=noninteractive apt-get install -y -q --no-install-recommends jq >/dev/null
fail=0
ok()  { echo "ok   $1"; }
bad() { echo "FAIL $1"; fail=1; }
useradd -m -s /bin/sh otauser
b=/tmp/t; rm -rf $b; mkdir -p $b/a $b/b $b/c
chown otauser $b/a $b/b $b/c; chmod 755 $b/a $b/b $b/c
head -c 20000 /dev/urandom >$b/app.apk
want_sha=$(sha256sum $b/app.apk | cut -d" " -f1)

# OTA_SSH_CMD stands in for ssh: the target port picks the directory (7001 a, 7002 b, 7003 c,
# 7099 always fails), the tar arrives on stdin and goes to the real receiver as otauser.
cat >$b/ssh.sh <<EOS
#!/bin/bash
case "\$OTA_PORT" in
  7001) d=$b/a;; 7002) d=$b/b;; 7003) d=$b/c;;
  *) echo "connection refused" >&2; exit 255;;
esac
echo "\$OTA_HOST:\$OTA_PORT" >>$b/calls
exec su otauser -s /bin/bash -c "/ota/rustptt-ota-receive \$d"
EOS
chmod 755 $b/ssh.sh
export OTA_SSH_CMD=$b/ssh.sh OTA_RETRY_DELAY=0

# --- missing script / bad usage
if [ ! -x /client/push-ota.sh ]; then bad "push-ota.sh exists and is executable"; echo "1 check(s) failed"; exit 1; fi

# --- all targets good (comments, blanks, CRLF and ipv6 form accepted)
export OTA_TARGETS=$(printf "# the NAS\n10.0.0.1:7001\r\n\n  10.0.0.2:7002  \n[::1]:7003\n")
: >$b/calls
/client/push-ota.sh $b/app.apk 3070411 2.2.0 0123abc >$b/out 2>&1; rc=$?
[ $rc -eq 0 ] && ok "all good: exit 0" || bad "all good: exit $rc ($(cat $b/out))"
for d in a b c; do
  if [ "$(jq -r .version_code $b/$d/latest.json)" = 3070411 ] \
     && [ "$(jq -r .sha256 $b/$d/latest.json)" = "$want_sha" ] \
     && [ "$(jq -r .size $b/$d/latest.json)" = 20000 ] \
     && [ "$(jq -r .version_name $b/$d/latest.json)" = 2.2.0 ] \
     && [ "$(jq -r .commit $b/$d/latest.json)" = 0123abc ] \
     && [ "$(sha256sum $b/$d/latest.apk | cut -d" " -f1)" = "$want_sha" ]; then ok "target $d published"; else bad "target $d published"; fi
done
[ "$(cat $b/calls)" = "$(printf "10.0.0.1:7001\n10.0.0.2:7002\n::1:7003")" ] && ok "targets pushed in order, one try each, ipv6 unbracketed" || bad "call order: $(tr "\n" " " <$b/calls)"

# --- one target fails: others still pushed, exit non-zero, failure listed, 3 tries
rm -f $b/?/latest.*; : >$b/calls
export OTA_TARGETS=$(printf "10.0.0.1:7001\n10.9.9.9:7099\n10.0.0.2:7002\n")
/client/push-ota.sh $b/app.apk 3070412 2.2.1 0123abc >$b/out 2>&1; rc=$?
[ $rc -ne 0 ] && ok "one failed: exit non-zero" || bad "one failed: exit 0"
grep -q "10.9.9.9:7099" $b/out && ok "failed target listed" || bad "failed target listed"
for d in a b; do [ "$(jq -r .version_code $b/$d/latest.json 2>/dev/null)" = 3070412 ] && ok "good target $d still pushed" || bad "good target $d still pushed"; done
tries=$(grep -c . $b/calls || true)   # only successful receiver runs are logged; failing target logs nothing
[ "$tries" = 2 ] && ok "good targets pushed once each" || bad "good targets pushed $tries times"
[ "$(grep -c "attempt" $b/out)" -ge 3 ] && ok "failed target retried 3 times" || bad "retries: $(cat $b/out)"

# --- no targets configured: nothing to do, still success
export OTA_TARGETS=$(printf "# only a comment\n\n")
/client/push-ota.sh $b/app.apk 1 1 x >$b/out 2>&1 && ok "no targets: exit 0" || bad "no targets: exit non-zero"

# --- bad input
export OTA_TARGETS=10.0.0.1:7001
/client/push-ota.sh $b/missing.apk 1 1 x >/dev/null 2>&1 && bad "missing apk refused" || ok "missing apk refused"
/client/push-ota.sh $b/app.apk abc 1 x >/dev/null 2>&1 && bad "non-numeric version_code refused" || ok "non-numeric version_code refused"
/client/push-ota.sh $b/app.apk 1 "bad name\"" x >/dev/null 2>&1 && bad "odd version_name refused" || ok "odd version_name refused"
OTA_TARGETS=nonsense /client/push-ota.sh $b/app.apk 1 1 x >/dev/null 2>&1 && bad "malformed target fails" || ok "malformed target fails"

[ $fail -eq 0 ] && echo "ALL PASSED" || echo "SOME FAILED"
exit $fail
'
