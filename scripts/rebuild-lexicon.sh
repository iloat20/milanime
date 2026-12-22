#!/usr/bin/env bash
# 从不可变基线源与可审计 TSV 词表幂等重建米兰键盘离线词典：
#   sources/base-rime-frost-e69c8d9.db.gz（白霜拼音） + 项目 TSV → 清洗/词频校准 → msime-pinyin.full.db.gz
#     → tools/lexicon/msime-pinyin.full.db.gz（完整 SQLite 源）
#     → app/src/main/assets/dict/msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典）
#     → app/src/main/assets/dict/msime-pinyin.db（最小 schema 壳）
#     → app/src/main/assets/dict/msime-nextword.bin（NWX1 下一词索引）
# msime-english.db 保持不变（含拉丁字母/数字展示词）。
# 用法：bash scripts/rebuild-lexicon.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SRC_GZ="tools/lexicon/msime-pinyin.full.db.gz"
QJ="app/src/main/assets/dict/msime-pinyin.qj"
SHELL_DB="app/src/main/assets/dict/msime-pinyin.db"
NEXT_WORD="app/src/main/assets/dict/msime-nextword.bin"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
FULL="$TMP/full.db"

python3 tools/build_clean_lexicon.py \
  --lock tools/lexicon/sources.lock.json \
  --level1 tools/lexicon/level1_3500.tsv \
  --stoplist tools/lexicon/stoplist.tsv \
  --syllables tools/lexicon/syllables_413.txt \
  --overrides tools/lexicon/polyphone_overrides.tsv \
  --out-db "$FULL" \
  --revision 2.2.0
gzip -9 -n -c "$FULL" > "$SRC_GZ.tmp"
mv "$SRC_GZ.tmp" "$SRC_GZ"
python3 tools/build_pinyin_index.py "$FULL" "$TMP/msime-pinyin.idx" --verify-sample 2000
python3 tools/build_qj_index.py "$TMP/msime-pinyin.idx" "$QJ"
python3 tools/build_runtime_shell_db.py "$FULL" "$SHELL_DB"
python3 tools/build_nextword_index.py "$FULL" "$NEXT_WORD" --collocations tools/lexicon/nextword_collocations.tsv
echo "词典重建完成；如 .qj 体积变化，请同步 DictInstaller.PINYIN_INDEX_BYTES、DATA_VERSION 与 Rust DICT_CONTENT_ID。"
