#!/usr/bin/env bash
# 从不可变基线源与可审计 TSV 词表幂等重建米兰键盘离线词典：
#   sources/base-rime-frost-bd804bd.db.gz（白霜拼音） + 项目 TSV → 清洗/词频校准 → msime-pinyin.full.db.gz
#     → tools/lexicon/msime-pinyin.full.db.gz（完整 SQLite 源）
#     → app/src/main/assets/dict/msime-pinyin.qj（青简 .qj Dictionary v1 只读 mmap 词典）
#     → app/src/main/assets/dict/msime-pinyin.db（最小 schema 壳）
#     → app/src/main/assets/dict/msime-nextword.bin（NWX1 下一词索引，含 v11 短上下文 + v12 长后缀/词级 bigram + v13 低阈值词级 bigram）
#     → app/src/main/assets/dict/msime-contextlm.bin（纯 CLM1 字符 bigram，v0.9.222 起无 WFQ1 词频先验，仅当 CONTEXT_CHARLM_CORPUS=文章级 train_articles.jsonl 时重建）
# 不再生成 msime-english.db：v0.9.219 起引擎把英文库改为可选资源。
# 用法：bash scripts/rebuild-lexicon.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SRC_GZ="tools/lexicon/msime-pinyin.full.db.gz"
QJ="app/src/main/assets/dict/msime-pinyin.qj"
SHELL_DB="app/src/main/assets/dict/msime-pinyin.db"
NEXT_WORD="app/src/main/assets/dict/msime-nextword.bin"
ATTR_ASSET="app/src/main/assets/dict/msime-word-attrs.tsv"
VERSION="$(tr -d '[:space:]' < tools/lexicon/DICT_VERSION)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
FULL="$TMP/full.db"
OLD_FULL="$TMP/old-full.db.gz"
# 构建前先校验 Qwen v8~v12 统一管线指纹（若提供 QWEN_DIR 则完整重算比对）
if [ -n "${QWEN_DIR:-}" ]; then
  python3 tools/lexicon/check_qwen_calibration.py --qwen-dir "$QWEN_DIR"
else
  python3 tools/lexicon/check_qwen_calibration.py
fi
if [ -f "$SRC_GZ" ]; then
  cp "$SRC_GZ" "$OLD_FULL"
fi

python3 tools/build_clean_lexicon.py \
  --lock tools/lexicon/sources.lock.json \
  --level1 tools/lexicon/level1_3500.tsv \
  --stoplist tools/lexicon/stoplist.tsv \
  --syllables tools/lexicon/syllables_413.txt \
  --overrides tools/lexicon/polyphone_overrides.tsv \
  --out-db "$FULL" \
  --revision "$VERSION"
# v0.9.279 同音组全量语料重估：按离线 bigram 表统一打分微调同键高频词（±8% 有界），随后仍走 diff/回归门禁。
python3 tools/lexicon/reestimate_homophones.py --db "$FULL" --apply \
  --report "docs/LEXICON_HOMOPHONE_REESTIMATE_${VERSION}.md"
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
  --contexts tools/lexicon/context_bigram_v14.tsv \
  --contexts tools/lexicon/nextword_distilled_v15.tsv
# v0.9.279 词条领域/语体属性位只读表（离线生成，随清单发布；运行时缺失自动退化）。
python3 tools/lexicon/build_word_attrs.py --out tools/lexicon/word_style_attrs.tsv --asset "$ATTR_ASSET"
if [ -n "${CONTEXT_CHARLM_CORPUS:-}" ]; then
  python3 tools/lexicon/build_context_charlm.py --corpus-jsonl "$CONTEXT_CHARLM_CORPUS" \
    --out app/src/main/assets/dict/msime-contextlm.bin \
    --audit tools/lexicon/CONTEXT_CHARLM_V13.md
fi
python3 tools/generate_dict_manifest.py
python3 tools/check_dict_manifest.py
# 词库 diff 门禁：对比重建前后的 full.db，拦截大面积增删/降权/高权重 Top1 被抢占。
if [ -f "$OLD_FULL" ] && [ -z "${LEXICON_SKIP_DIFF_GATE:-}" ]; then
  DIFF_REPORT="${LEXICON_DIFF_REPORT:-docs/LEXICON_DIFF_${VERSION}.md}"
  if [ "$(sha256sum "$OLD_FULL" | awk '{print $1}')" = "$(sha256sum "$SRC_GZ" | awk '{print $1}')" ] && [ -f "$DIFF_REPORT" ]; then
    echo "词库与旧库一致，跳过 diff 门禁并保留 $DIFF_REPORT"
  else
    HOTWORD_BASE="$(python3 -c 'import json; print(json.load(open("tools/lexicon/sources.lock.json", encoding="utf-8"))["base"]["path"])')"
    python3 tools/lexicon_diff_gate.py --old-db "$OLD_FULL" --new-db "$SRC_GZ" --report "$DIFF_REPORT" \
      --hotword-base "$HOTWORD_BASE"
  fi
fi
# 词库回归门禁：固定热词生存集 / 同音保护集 / 词库质量评测 Top1/Top5/noise@8/生僻字率/Top1 位移。
if [ -z "${LEXICON_SKIP_REGRESSION_GATE:-}" ]; then
  REG_REPORT="${LEXICON_REGRESSION_REPORT:-docs/LEXICON_REGRESSION_${VERSION}.md}"
  if [ -f "$OLD_FULL" ]; then
    python3 tools/lexicon/lexicon_regression_gate.py --db "$SRC_GZ" --old-db "$OLD_FULL" --report "$REG_REPORT"
  else
    python3 tools/lexicon/lexicon_regression_gate.py --db "$SRC_GZ" --report "$REG_REPORT"
  fi
fi
# v0.9.279 多音字/专名自动发现：离线审计清单，不自动改库。
python3 tools/lexicon/audit_polyphone_candidates.py --db "$FULL" \
  --out-tsv "docs/POLYPHONE_CANDIDATES_${VERSION}.tsv" \
  --report "docs/POLYPHONE_AUDIT_${VERSION}.md"
echo "词典重建完成（revision $VERSION）：已自动刷新 dict_manifest.json 与 DictManifestData.kt；Rust 从 .qj META 读取代次，无需手改版本/指纹。"
