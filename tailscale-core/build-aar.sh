#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
TARGETS="${TARGETS:-android/arm64,android/arm,android/amd64}"
ANDROID_API="${ANDROID_API:-26}"
OUTPUT_AAR="${OUTPUT_AAR:-${REPO_ROOT}/android-app/app/libs/tailscale-core.aar}"

export PATH="$(go env GOPATH)/bin:${PATH}"

if [[ -z "${ANDROID_NDK_HOME:-}" && -n "${ANDROID_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
  ANDROID_NDK_HOME="$(find "${ANDROID_HOME}/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
  export ANDROID_NDK_HOME
fi

if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ANDROID_NDK_HOME is not set and no NDK was found under ${ANDROID_HOME:-<unset>}/ndk" >&2
  exit 1
fi

if ! command -v gomobile >/dev/null 2>&1 || ! command -v gobind >/dev/null 2>&1; then
  go install golang.org/x/mobile/cmd/gomobile@latest
  go install golang.org/x/mobile/cmd/gobind@latest
fi

mkdir -p "$(dirname "${OUTPUT_AAR}")"
cd "${SCRIPT_DIR}"

export CGO_LDFLAGS="-Wl,-z,max-page-size=16384"
gomobile bind \
  -v \
  -target="${TARGETS}" \
  -androidapi "${ANDROID_API}" \
  -javapkg="com.antigravity.remote.tsnet" \
  -ldflags="-s -w -checklinkname=0" \
  -o "${OUTPUT_AAR}" \
  ./tailscalecore

ls -lh "${OUTPUT_AAR}"
