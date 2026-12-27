#!/usr/bin/env bash
# 从不可变基线源与可审计 TSV 词表幂等重建米兰键盘离线词典：
#   sources/base-rime-frost-bd804bd.db.gz（白霜拼音） + 项目 TSV → 清洗/词频校准 → msime-pinyin.full.db.gz
#     → tools/lexicon/msime-pinyin.full.db.gz（完整 SQLite 源）
#     → app/src/main/assets/dict/msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典）
#     → app/src/main/assets/dict/msime-pinyin.db（最小 schema 壳）
#     → app/src/main/assets/dict/msime-nextword.bin（NWX1 下一词索引，含 v11 短上下文 + v12 长后缀/词级 bigram + v13 低阈值词级 bigram）
#     → app/src/main/assets/dict/msime-contextlm.bin（CLM1+WFQ1 字符 bigram + 词频先验，仅当 CONTEXT_CHARLM_CORPUS=文章级 train_articles.jsonl 时重建）
# msime-english.db 保持不变（含拉丁字母/数字展示词）。
# 用法：bash scripts/rebuild-lexicon.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SRC_GZ="tools/lexicon/msime-pinyin.full.db.gz"
QJ="app/src/main/assets/dict/msime-pinyin.qj"
SHELL_DB="app/src/main/assets/dict/msime-pinyin.db"
NEXT_WORD="app/src/main/assets/dict/msime-nextword.bin"
VERSION="$(tr -d '[:space:]' < tools/lexicon/DICT_VERSION)"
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
  --revision "$VERSION"
gzip -9 -n -c "$FULL" > "$SRC_GZ.tmp"
mv "$SRC_GZ.tmp" "$SRC_GZ"
python3 tools/build_pinyin_index.py "$FULL" "$TMP/msime-pinyin.idx" --verify-sample 2000
python3 tools/build_qj_index.py "$TMP/msime-pinyin.idx" "$QJ" --version "$VERSION"
python3 tools/build_runtime_shell_db.py "$FULL" "$SHELL_DB"
python3 tools/build_nextword_index.py "$FULL" "$NEXT_WORD" --collocations tools/lexicon/nextword_collocations.tsv \
  --contexts tools/lexicon/context_homophones_v11.tsv \
  --contexts tools/lexicon/context_homophones_long_v12.tsv \
  --contexts tools/lexicon/context_bigram_v12.tsv \
  --contexts tools/lexicon/context_bigram_v13.tsv \
  --contexts tools/lexicon/context_bigram_v14.tsv
if [ -n "${CONTEXT_CHARLM_CORPUS:-}" ]; then
  python3 tools/lexicon/build_context_charlm.py --corpus-jsonl "$CONTEXT_CHARLM_CORPUS" \
    --lexicon-db "$FULL" \
    --out app/src/main/assets/dict/msime-contextlm.bin \
    --audit tools/lexicon/CONTEXT_CHARLM_V13.md
fi
python3 tools/generate_dict_manifest.py
python3 tools/check_dict_manifest.py
echo "词典重建完成（revision $VERSION）：已自动刷新 dict_manifest.json 与 DictManifestData.kt；Rust 从 .qj META 读取代次，无需手改版本/指纹。"
