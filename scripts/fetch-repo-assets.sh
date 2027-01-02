#!/usr/bin/env bash
# v0.9.284：新增 PhonoP2C 模型（assets/phono，48 MB）与 arm64 原生库（libphono_core/libmilanime_phono/libc++_shared）；
# 词库/预编译 Rust .so 等原 v0.9.280 资产保持同包分发，资产包上传在 v0.9.283 Release。
# 默认从 GitHub Release 资产下载并校验 SHA-256 后解压到仓库根目录；离线可用
#   MILANIME_REPO_ASSETS_ARCHIVE=/path/to/milanime-repo-assets-v0.9.284.tar.gz ./scripts/fetch-repo-assets.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSET="milanime-repo-assets-v0.9.284.tar.gz"
URL="${MILANIME_REPO_ASSETS_URL:-https://github.com/iloat20/milanime/releases/download/v0.9.283/${ASSET}}"
EXPECTED="127f921f0036614d7eb785b8e1cb2bbbafa959adea333ac4f2263fa8099184d0"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

if [ -n "${MILANIME_REPO_ASSETS_ARCHIVE:-}" ]; then
  ARCHIVE="$MILANIME_REPO_ASSETS_ARCHIVE"
else
  ARCHIVE="$TMP/$ASSET"
  echo "下载仓库大资产: $URL"
  if command -v curl >/dev/null 2>&1; then
    curl -fL --retry 3 --retry-delay 2 -o "$ARCHIVE" "$URL"
  else
    wget -O "$ARCHIVE" "$URL"
  fi
fi
if [ ! -f "$ARCHIVE" ]; then
  echo "找不到资产包: $ARCHIVE" >&2
  exit 1
fi
if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL="$(sha256sum "$ARCHIVE" | awk '{print $1}')"
else
  ACTUAL="$(shasum -a 256 "$ARCHIVE" | awk '{print $1}')"
fi
if [ "$ACTUAL" != "$EXPECTED" ]; then
  echo "资产包 SHA-256 不匹配: 期望 $EXPECTED 实际 $ACTUAL" >&2
  exit 1
fi
tar -xzf "$ARCHIVE" -C "$ROOT"
# 还原可执行权限（部分解压工具不保留）
for so in "$ROOT"/app/src/main/jniLibs/*/libmilanime.so; do
  [ -f "$so" ] && chmod 755 "$so" || true
done
echo "已恢复仓库大资产（词典/模型/预编译 .so/词库源数据）。"
