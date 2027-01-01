#!/usr/bin/env bash
# v0.9.280：恢复不入 Git 历史的大体积词典/模型资产、预编译 .so 与词库源数据。
# v0.9.279 重建 DICT_VERSION 2.4.39 后旧 v0.9.266 资产包词典指纹已过期，改为随版本刷新资产包。
# 默认从 GitHub Release 资产下载并校验 SHA-256 后解压到仓库根目录；离线可用
#   MILANIME_REPO_ASSETS_ARCHIVE=/path/to/milanime-repo-assets-v0.9.280.tar.gz ./scripts/fetch-repo-assets.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSET="milanime-repo-assets-v0.9.280.tar.gz"
URL="${MILANIME_REPO_ASSETS_URL:-https://github.com/iloat20/milanime/releases/download/v0.9.280/${ASSET}}"
EXPECTED="55db4af12f48669a77b84ed0564ac342e0b645b4c7a885eb0c68238ae156aa70"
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
