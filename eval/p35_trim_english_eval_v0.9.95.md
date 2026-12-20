# v0.9.95 P3-5 vendor 裁剪与英文 Top12k 外按需查询评估

## 1. 英文词表 Top12k 之外（仅评估，未改代码）
- `assets/dict/msime-english.db`：`english_words` 共 74,187 行；当前 `EnglishLexiconStore.MAX_WORDS=12000` 全量加载到内存。
- Top12k 截断权重 `3,459,025`（第 12000 名 `aussie`，第 12001 名 `advisories`）。
- Top12k 外的常见/开发者词抽样（按 weight 降序名次）：`codex` 21,021、`android` 30,058、`docker` 51,747、`iphone` 60,241、`chatgpt` 72,090（weight 15000）、`github`/`kubernetes` weight=0（字典中存在但无词频权重）。常用词 `keyboard` 3,492、`python` 3,945、`podcast` 5,231、`deadline` 5,038、`startup` 7,096、`wifi` 7,667、`smartphone` 10,757、`feedback` 495 已在 Top12k 内。
- 现有英文固定评测：Top1 32/33（97.0%）、Top5/8 33/33（100%），typo Top1 11/12，保护 token 8/8，前缀留出 12/12；本次无退化。
- 结论：不建议本轮在逐键前缀路径同步查 SQLite。实现“Top12k 不足时按需查 DB”需新增查询连接/缓存与异步结果回填，容易给逐键输入增加 SQLite 延迟或改变现有首选顺序；且 `github/kubernetes` 在库中权重为 0，`chatgpt` 权重仅 15k，查询收益集中在专有名词/开发者术语，可通过后续独立候选源（不改主 Top12k 排序）评估。本轮只记录评估，不改运行时代码。

## 2. P3-5 vendor 裁剪前置评估（未实施裁剪）
- `rust/vendor/msime-engine/Cargo.toml` 没有 `[features]` 段；`src/lib.rs` 无条件 `mod` 全拼/双拼/九键/五笔/日文/韩文/多语言等模块，依赖（`vi`、`ewts`、`lindera` 等）也未按 feature 可选。
- 因此不存在“现成 Cargo feature 一键关闭且不改查询语义”的纯裁剪项；若要裁剪必须改上游 vendor 源码，把语言模块与字典/解码依赖做条件编译并重新验证核心查询，不符合本轮“低风险、可一键回退”的界限，先只评估不实施。
- 体积现状：`libmilaniem.so` 7,555,512 B（APK 内 Stored 7,555,496 B；v0.9.94 为 7,552,000 B，增量约 3.5 KB 来自展开缓存/纠错逻辑）；release APK 73,643,096 B，主要由 `assets/dict`（`msime-pinyin.db` 40.5MB、`msime-pinyin.idx` 37.6MB、`msime-bigram.bin` 12MB、`msime-trigram.bin` 12MB、`msime-english.db` 4.6MB）决定。裁剪 .so 对 APK 总体积收益有限，风险不成比例。
- `PrefixIndex` 零拷贝/RSS 现状未改；`host_bench` `nihao` p50 195→190us、p95 291→287us，无退化。
