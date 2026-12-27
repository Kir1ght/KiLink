#!/usr/bin/env bash
# Do not expose the host control socket, home, profile, system bus or network.
set -euo pipefail
src=$(cd -- "$(dirname -- "$0")" && pwd)
exec bwrap --die-with-parent --unshare-all --clearenv \
  --ro-bind /usr /usr --symlink usr/bin /bin --symlink usr/lib /lib --symlink usr/lib /lib64 \
  --proc /proc --dev /dev --tmpfs /tmp --tmpfs /run --dir /etc \
  --ro-bind /etc/ssl /etc/ssl --ro-bind /etc/ca-certificates /etc/ca-certificates \
  --setenv HOME /tmp --setenv LANG C.UTF-8 --setenv PATH /usr/bin \
  --ro-bind "$src/../mobile/app/src/main/assets/geosite" /mobile/app/src/main/assets/geosite \
  --ro-bind "$src" /src --chdir /src \
  /usr/bin/python -B -m unittest discover
