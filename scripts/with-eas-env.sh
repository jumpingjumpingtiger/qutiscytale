#!/usr/bin/env bash
# Wrapper for EAS / Expo CLI: IPv4 DNS + optional local HTTP proxy (Clash etc.).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
FORCE_IPV4="$ROOT/scripts/force-ipv4.cjs"

# Prefer IPv4; use absolute --require so Gradle-spawned `node` still works from android/.
# Do not inherit a prior relative --require (it breaks settings.gradle).
export NODE_OPTIONS="--require ${FORCE_IPV4} --dns-result-order=ipv4first"

# Local proxy (default 7897). Set EAS_NO_PROXY=1 to disable.
if [[ "${EAS_NO_PROXY:-}" != "1" ]]; then
  PROXY_HOST="${PROXY_HOST:-127.0.0.1}"
  PROXY_PORT="${PROXY_PORT:-7897}"
  export http_proxy="${http_proxy:-http://${PROXY_HOST}:${PROXY_PORT}}"
  export https_proxy="${https_proxy:-http://${PROXY_HOST}:${PROXY_PORT}}"
  export HTTP_PROXY="${HTTP_PROXY:-$http_proxy}"
  export HTTPS_PROXY="${HTTPS_PROXY:-$https_proxy}"
  export ALL_PROXY="${ALL_PROXY:-socks5://${PROXY_HOST}:${PROXY_PORT}}"
  export NO_PROXY="${NO_PROXY:-localhost,127.0.0.1,::1}"
fi

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"

exec "$@"
