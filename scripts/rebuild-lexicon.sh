#!/usr/bin/env bash
# 从可审计 TSV 词表幂等重建米兰键盘离线词典：
#   common_lexicon.tsv + finance_stock_lexicon.tsv
#     → tools/lexicon/msime-pinyin.full.db.gz（完整 SQLite 源）
#     → app/src/main/assets/dict/msime-pinyin.idx（IDXM v1 只读 mmap 索引）
#     → app/src/main/assets/dict/msime-pinyin.db（最小 schema 壳）
#     → app/src/main/assets/dict/msime-english.db（缩写/混输展示词）
# 用法：bash scripts/rebuild-lexicon.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SRC_GZ="tools/lexicon/msime-pinyin.full.db.gz"
IDX="app/src/main/assets/dict/msime-pinyin.idx"
SHELL_DB="app/src/main/assets/dict/msime-pinyin.db"
EN_DB="app/src/main/assets/dict/msime-english.db"
NEXT_WORD="app/src/main/assets/dict/msime-nextword.bin"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
FULL="$TMP/full.db"

gunzip -c "$SRC_GZ" > "$FULL"
python3 scripts/merge-common-lexicon.py --db "$FULL" --en-db "$EN_DB" --tsv tools/lexicon/common_lexicon.tsv
python3 scripts/merge-common-lexicon.py --db "$FULL" --en-db "$EN_DB" --tsv tools/lexicon/finance_stock_lexicon.tsv
python3 scripts/merge-common-lexicon.py --db "$FULL" --en-db "$EN_DB" --tsv tools/lexicon/supplement_common_v2.tsv
gzip -9 -n -c "$FULL" > "$SRC_GZ.tmp"
mv "$SRC_GZ.tmp" "$SRC_GZ"
python3 tools/build_pinyin_index.py "$FULL" "$IDX" --verify-sample 2000
python3 tools/build_runtime_shell_db.py "$FULL" "$SHELL_DB"
python3 tools/build_nextword_index.py "$FULL" "$NEXT_WORD" --collocations tools/lexicon/nextword_collocations.tsv
echo "词典重建完成；如索引长度变化，请同步 DictInstaller.PINYIN_INDEX_BYTES、DATA_VERSION 与 Rust DICT_CONTENT_ID。"
