#!/usr/bin/env bash
# v0.9.287：仓库资产包刷新到当前 Release（词典/模型/词库源数据/PhonoP2C 模型/三 ABI 预编译 .so）。
# 默认从 GitHub Release 资产下载并校验 SHA-256，再**只补齐缺失文件**解压到仓库根目录，避免旧资产包覆盖
# 仓库中已更新的源码/数据；确需强制覆盖时传 MILANIME_REPO_ASSETS_FORCE=1。离线可用：
#   MILANIME_REPO_ASSETS_ARCHIVE=/path/to/milanime-repo-assets-v0.9.287.tar.gz ./scripts/fetch-repo-assets.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSET="milanime-repo-assets-v0.9.287.tar.gz"
URL="${MILANIME_REPO_ASSETS_URL:-https://github.com/iloat20/milanime/releases/download/v0.9.287/${ASSET}}"
EXPECTED="2c6985c654f471866249d569caf540cbbe5411d8f3a97fa4e516e442251bccd1"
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

STAGE="$TMP/extract"
mkdir -p "$STAGE"
tar -xzf "$ARCHIVE" -C "$STAGE"
if [ "${MILANIME_REPO_ASSETS_FORCE:-0}" = "1" ]; then
  echo "强制覆盖模式：将资产包内容覆盖到仓库根目录..."
  cp -a "$STAGE/." "$ROOT/"
else
  restored=0
  skipped=0
  while IFS= read -r -d '' f; do
    rel="${f#./}"
    dest="$ROOT/$rel"
    if [ -e "$dest" ]; then
      skipped=$((skipped + 1))
      continue
    fi
    mkdir -p "$(dirname "$dest")"
    cp -p "$STAGE/$rel" "$dest"
    restored=$((restored + 1))
  done < <(cd "$STAGE" && find . -type f -print0)
  echo "已补齐缺失资产 $restored 个，保留仓库已有文件 $skipped 个（不覆盖）"
fi

# 还原可执行权限（部分解压工具不保留）
for so in "$ROOT"/app/src/main/jniLibs/*/libmilanime.so; do
  [ -f "$so" ] && chmod 755 "$so" || true
done
echo "已恢复仓库大资产（词典/模型/预编译 .so/词库源数据）。"
