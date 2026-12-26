#!/usr/bin/env bash
# The Gradle release guard checks this identity's exact public certificate.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${KEYSTORE_FILE:?Use the private KiLink release keystore}"
: "${KEYSTORE_PASSWORD:?Unlock the private KiLink release keystore}"
: "${KEY_ALIAS:?Set the release key alias}"
: "${KEY_PASSWORD:?Unlock the release key}"
exec bash gradlew --no-configuration-cache -Pcsqtt.abis=arm64-v8a :app:assembleRelease
