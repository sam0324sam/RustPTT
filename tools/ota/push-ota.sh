#!/usr/bin/env bash
# Pushes one APK to every RustPTT-Server OTA target over a restricted SSH login.
#
#   push-ota.sh <apk> <version_code> <version_name> <commit>
#
# Environment:
#   OTA_TARGETS           one target per line, host:port (or [ipv6]:port); blank lines and
#                         lines starting with # are skipped
#   OTA_KEY_FILE          private key for the rustptt-ota account
#   OTA_KNOWN_HOSTS_FILE  known_hosts with the target host keys (checked strictly)
#   OTA_SSH_CMD           test hook: a shell command run instead of ssh, tar bundle on stdin,
#                         target in $OTA_HOST / $OTA_PORT
#   OTA_RETRY_DELAY       seconds between tries (default 10)
#
# The bundle is a tar with exactly latest.apk and latest.json, which is what
# rustptt-ota-receive on the server accepts. Targets are pushed strictly one after another;
# each gets 3 tries. Exit status is non-zero if any target failed.
set -euo pipefail

[ $# -eq 4 ] || { echo "usage: push-ota.sh <apk> <version_code> <version_name> <commit>" >&2; exit 2; }
apk=$1 version_code=$2 version_name=$3 commit=$4
[ -f "$apk" ] || { echo "error: $apk is not a file" >&2; exit 2; }
[[ $version_code =~ ^[0-9]+$ ]] || { echo "error: version_code must be a number" >&2; exit 2; }
[[ $version_name =~ ^[A-Za-z0-9._+-]+$ ]] || { echo "error: version_name has unexpected characters" >&2; exit 2; }
[[ $commit =~ ^[A-Za-z0-9]*$ ]] || { echo "error: commit has unexpected characters" >&2; exit 2; }

tries=3
delay=${OTA_RETRY_DELAY:-10}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

mkdir "$work/b"
cp "$apk" "$work/b/latest.apk"
printf '{"version_code":%s,"version_name":"%s","sha256":"%s","size":%s,"commit":"%s"}\n' \
  "$version_code" "$version_name" \
  "$(sha256sum "$work/b/latest.apk" | cut -d' ' -f1)" \
  "$(stat -c %s "$work/b/latest.apk")" "$commit" >"$work/b/latest.json"
tar -cf "$work/bundle.tar" -C "$work/b" latest.apk latest.json

push() {  # HOST PORT
  if [ -n "${OTA_SSH_CMD:-}" ]; then
    OTA_HOST=$1 OTA_PORT=$2 bash -c "$OTA_SSH_CMD" <"$work/bundle.tar"
  else
    ssh -i "$OTA_KEY_FILE" -o UserKnownHostsFile="$OTA_KNOWN_HOSTS_FILE" \
      -o StrictHostKeyChecking=yes -o BatchMode=yes -o ConnectTimeout=20 -o IdentitiesOnly=yes \
      -o ServerAliveInterval=15 -o ServerAliveCountMax=4 \
      -p "$2" "rustptt-ota@$1" <"$work/bundle.tar"
  fi
}

failed=()
while IFS= read -r line || [ -n "$line" ]; do
  line=${line%$'\r'}
  line=${line#"${line%%[![:space:]]*}"}; line=${line%"${line##*[![:space:]]}"}
  case $line in ''|'#'*) continue;; esac
  host=${line%:*} port=${line##*:}
  host=${host#[} host=${host%]}
  if [ "$host" = "$line" ] || [ -z "$host" ] || ! [[ $port =~ ^[0-9]+$ ]]; then
    echo "bad target (want host:port): $line" >&2; failed+=("$line"); continue
  fi
  n=1
  while :; do
    echo "push to $host:$port, attempt $n/$tries"
    if push "$host" "$port"; then echo "pushed to $host:$port"; break; fi
    if [ "$n" -ge "$tries" ]; then failed+=("$line"); echo "giving up on $host:$port" >&2; break; fi
    n=$((n + 1)); sleep "$delay"
  done
done <<<"${OTA_TARGETS:-}"

if [ ${#failed[@]} -gt 0 ]; then
  echo "OTA push failed for ${#failed[@]} target(s):" >&2
  printf '  %s\n' "${failed[@]}" >&2
  exit 1
fi
