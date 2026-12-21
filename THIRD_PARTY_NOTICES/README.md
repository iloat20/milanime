# 第三方许可与来源索引

- 原生文本引擎 `libmilanime.so`：由本仓 `rust/` 构建（msime-engine 0.2.0 见 `rust/Cargo.lock` 与 `rust/vendor/`），外围 JNI 代码按根目录 `LICENSE` 分发；内置词典数据的逐项来源与许可见 `app/src/main/assets/dict/licenses/msime-engine-dictionary-NOTICE.md`。
- 中文词库（rime-ice、万象、rime-wanxiang 等）：GPL-3.0 / CC BY 4.0 等，详见随 APK 打包的 `app/src/main/assets/dict/licenses/` 以及上述 NOTICE 全文。
- `libmilanime_llm.so`（v0.9.134 起已移除，不再随 APK 分发）：裁剪版 llama.cpp（MIT），历史来源见 `llama.cpp-PREBUILT.md` 与 `llama.cpp-LICENSE`。
- TensorFlow Lite 2.16.1（Apache-2.0）：用于端侧拼音纠错模型 `assets/models/pinyin_seq2seq.tflite`。
