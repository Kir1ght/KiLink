#!/usr/bin/env bash
# Verify a signed KiLink release; optionally also compare it to a previous release in this line.
# Put SDK Build Tools on PATH. This script reads APKs; it never installs them.
set -euo pipefail
current=${1:?Usage: check-release.sh NEW.apk [OLD.apk]}
readonly expected=d9d5331e9ed7e84a9ad21be6109fcb27a93537c927807f359e4c1e2dc4d8e694
check_id() {
  local apk=$1 badging cert line
  badging=$(aapt dump badging "$apk")
  line=$(sed -n '1p' <<< "$badging")
  [[ "$line" == *"name='com.kilink.next' "* ]] || { echo "wrong package" >&2; return 1; }
  grep -Fxq "application-label:'KiLink'" <<< "$badging" || { echo "wrong app label" >&2; return 1; }
  if grep -Fq "application-debuggable" <<< "$badging"; then echo "not a release APK" >&2; return 1; fi
  cert=$(apksigner verify --verbose --print-certs "$apk")
  grep -Fq "Verified using v2 scheme (APK Signature Scheme v2): true" <<< "$cert" || { echo 'v2 signature missing' >&2; return 1; }
  grep -Fxq "Signer #1 certificate SHA-256 digest: $expected" <<< "$cert" || { echo "wrong release certificate" >&2; return 1; }
  sed -n "s/.*versionCode='\([0-9][0-9]*\)'.*/\1/p" <<< "$line"
}
# The second APK, if supplied, must use the same validated package and signer.
new=$(check_id "$current")
[[ "$new" =~ ^[0-9]+$ ]]
if [[ $# -ge 2 ]]; then
  old=$(check_id "$2")
  if ! [[ "$old" =~ ^[0-9]+$ ]] || (( new <= old )); then
    echo "versionCode did not increase" >&2
    exit 1
  fi
fi
printf 'OK: KiLink, com.kilink.next, versionCode %s, pinned signer verified.\n' "$new"
