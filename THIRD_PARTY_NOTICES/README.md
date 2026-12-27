# 第三方许可与来源索引

- 原生文本引擎 `libmilanime.so`：由本仓 `rust/` 构建，引擎以水杉主仓 `metasequoiaime/msime` 的 `crates/engine`（提交 `d10a01b`，版本 0.2.0）为上游基线并保留本地定制，vendor 位于 `rust/vendor/msime-engine/`（MPL-2.0，许可文本见 `rust/vendor/msime-engine/LICENSE`；修改与来源见 `docs/ENGINE_VENDOR_PROVENANCE.md` 与 `THIRD_PARTY_NOTICES/msime-engine-NOTICE.md`），外围 JNI 代码按根目录 `LICENSE`（GPL-3.0）分发。随包词典与模型的逐项来源、署名和许可见 `app/src/main/assets/dict/licenses/`（入口说明：`rime-frost-NOTICE.md`、`chinese-ime-lm-NOTICE.md`、`zhwiki-CC-BY-SA-NOTICE.md`、`rime-wanxiang-CC-BY-4.0.txt`、`rime-qwen-freq-MIT.txt`、`pinyin-data-MIT.txt`、`chinese-xinhua-MIT.txt`、`ECDICT-MIT.txt`、`Administrative-divisions-of-China-WTFPL.txt`、`wikipedia-ngram-CC-BY-SA-4.0.md` 等）。
- 中文词库与整句模型：白霜拼音 rime-frost（GPL-3.0）、chinese-xinhua / ECDICT / pinyin-data（MIT）、中国行政区划（WTFPL）、万象错音提示与 Qwen 搭配模型（CC BY 4.0 / MIT）、中文维基 n-gram（CC BY-SA 4.0）等，详见随 APK 打包的 `app/src/main/assets/dict/licenses/`。
- `libmilanime_llm.so`（v0.9.134 起已移除，不再随 APK 分发）：裁剪版 llama.cpp（MIT），历史来源见 `llama.cpp-PREBUILT.md` 与 `llama.cpp-LICENSE`。
- TensorFlow Lite 2.17.0（Apache-2.0，依赖 `org.tensorflow:tensorflow-lite:2.17.0`）：用于端侧拼音纠错模型 `assets/models/pinyin_seq2seq.tflite`。
