#!/usr/bin/env bash
# 构建前确认 release 签名配置存在且密钥文件可读；仅输出指纹，不打印任何密码。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROPS="$ROOT/keystore.properties"
STORE="${MILANIME_RELEASE_STORE_FILE:-}"
PASS="${MILANIME_RELEASE_STORE_PASSWORD:-}"
ALIAS="${MILANIME_RELEASE_KEY_ALIAS:-}"
KEYPASS="${MILANIME_RELEASE_KEY_PASSWORD:-}"
if [[ -z "$STORE$PASS$ALIAS$KEYPASS" && -f "$PROPS" ]]; then
  STORE=$(sed -n 's/^storeFile=//p' "$PROPS" | head -1)
  PASS=$(sed -n 's/^storePassword=//p' "$PROPS" | head -1)
  ALIAS=$(sed -n 's/^keyAlias=//p' "$PROPS" | head -1)
  KEYPASS=$(sed -n 's/^keyPassword=//p' "$PROPS" | head -1)
fi
if [[ -z "$STORE" || -z "$PASS" || -z "$ALIAS" || -z "$KEYPASS" ]]; then
  echo "ERROR: 缺少 release 签名配置（keystore.properties 或 MILANIME_RELEASE_* 环境变量）" >&2
  exit 1
fi
STORE_PATH="$(cd "$ROOT" && realpath -m "$STORE")"
[[ -f "$STORE_PATH" ]] || { echo "ERROR: keystore 不存在: $STORE_PATH" >&2; exit 1; }
keytool -list -v -keystore "$STORE_PATH" -storepass "$PASS" -alias "$ALIAS" 2>/dev/null | grep -E 'Alias name:|SHA256:'
