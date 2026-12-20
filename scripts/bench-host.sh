#!/usr/bin/env bash
# 可复现的端侧输入引擎 host 基准：整句拼音逐键延迟 + 峰值常驻内存（用现有 release 示例，不联网）。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
BIN="$ROOT/rust/target/release/examples/host_bench"
if [[ ! -x "$BIN" ]]; then
  echo "缺少 $BIN，请先在 rust/ 目录运行: cargo build --release --example host_bench" >&2
  exit 1
fi
DIR="$(mktemp -d /tmp/milanime-bench.XXXXXX)"
trap 'rm -rf "$DIR"' EXIT
cp "$ROOT/app/src/main/assets/dict/msime-pinyin.db" "$ROOT/app/src/main/assets/dict/msime-english.db" \
   "$ROOT/app/src/main/assets/dict/msime-bigram.bin" "$ROOT/app/src/main/assets/dict/msime-trigram.bin" "$DIR/"
[[ -f "$ROOT/app/src/main/assets/dict/sentence-model.safetensors" ]] && \
  cp "$ROOT/app/src/main/assets/dict/sentence-model.safetensors" "$DIR/"
python3 - "$BIN" "$DIR" <<'PY'
import resource, subprocess, sys, time
bin_path, d = sys.argv[1], sys.argv[2]
text = "jintiantianqizhenhaowomenyiqichukuaiba"
t0 = time.time()
r = subprocess.run([bin_path, d, text, "200"], capture_output=True, text=True, check=True)
ru = resource.getrusage(resource.RUSAGE_CHILDREN)
print(r.stdout.strip())
print(f"wall={time.time()-t0:.2f}s peak_rss={ru.ru_maxrss/1024:.1f}MB")
PY
