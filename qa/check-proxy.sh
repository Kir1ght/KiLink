#!/usr/bin/env bash
# Only localhost is available. The sandbox has neither a TUN device nor host settings.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
input=${1:?KILINK_TRAFFIC_QA directory with generated Android fixtures}
exec bwrap --die-with-parent --unshare-all --clearenv \
  --ro-bind /usr /usr --symlink usr/bin /bin --symlink usr/lib /lib --symlink usr/lib /lib64 \
  --proc /proc --dev /dev --tmpfs /tmp --tmpfs /run --dir /etc \
  --setenv HOME /tmp --setenv LANG C.UTF-8 --setenv PATH /usr/bin \
  --ro-bind "$root/mobile/app/src/main/assets/geosite" /usr/share/kilink \
  --setenv XRAY_LOCATION_ASSET /usr/share/kilink \
  --ro-bind "$root/linux" /src --chdir /src --setenv PYTHONPATH /src \
  --ro-bind "$input/shops.json" /shops.json --ro-bind "$input/strict.json" /strict.json \
  --ro-bind "$root/qa/proxy_check.py" /test.py /usr/bin/python -B /test.py
