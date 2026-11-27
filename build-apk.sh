#!/usr/bin/env bash
set -euo pipefail
project="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
tools="${ANDROID_BUILD_TOOLS:-$sdk/build-tools/35.0.0}"
output="${1:-$project/Notes-1.6.0.apk}"
: "${POLYA_KEYSTORE:?Set the path to the release keystore}"
: "${POLYA_KEY_ALIAS:?Set the release key alias}"
: "${POLYA_KEY_PASS_FILE:?Set the path to the release key password file}"

"${GRADLE:-$project/gradlew}" -p "$project" :app:assembleRelease
"$tools/apksigner" sign --ks "$POLYA_KEYSTORE" --ks-key-alias "$POLYA_KEY_ALIAS" \
    --ks-pass "file:$POLYA_KEY_PASS_FILE" --v4-signing-enabled false \
    --out "$output" "$project/app/build/outputs/apk/release/app-release-unsigned.apk"
"$tools/apksigner" verify --verbose "$output"
