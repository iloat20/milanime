# inputx-pinyin 1.4.0 可行性评估与接入结论（v0.9.84）

结论：**不引入 inputx-pinyin 作为引擎依赖**，保留 `msime-engine 0.2.0`（vendored）+ Rust 作为基线引擎，只吸收其纠错纪律 / 桶隔离 / 零分配思想（已落实在 PinyinCorrection.kt 与引擎 probe 路径）。原因：实测其**速度快但能力覆盖不及现引擎**，替换会让简拼、长句、混合输入、纠错全部失效。

## 1. 可得性与可离线构建（已验证）

- vm 可访问 crates.io（`https://index.crates.io/config.json` → 200）。`inputx-pinyin` 最新 `1.4.0`（MIT OR Apache-2.0，作者 GOLIA K.K.，仓库 github.com/goliajp/inputx），依赖 `inputx-fsa 1.4.0`、`inputx-pinyin-data-core 1.4.0`（内嵌 4,398,377 B = 4.2 MB 的 `pinyin.dict`），可选 `inputx-pinyin-data-bigrams 1.4.0`（crate 3.88 MB）、`inputx-pinyin-data-trigrams 1.4.0`（crate 7.02 MB）。
- 本地工具链 `rustc 1.100.1` ≥ crate 要求的 `rust-version = 1.95`；edition 2024。
- 离线可复现：把 3 个 crate 解包到 `mtmp/inputx_eval/`，以 `path` 依赖 + `[patch.crates-io]` 并 `cargo build --release --offline`，**8.83 s 编译通过**（`default-features = false`，仅核心字典，不含 bigrams/trigrams/serde/tools）。即接入在工程上可行，不是阻塞点。

## 2. 实测数据（host x86_64 release，独立基准 `mtmp/inputx_eval/bench`，日志 `inputx-eval-bench.log`）

- `PinyinEngine::new()`：6.3 µs；进程 RSS 1.9 MB → 3.7 MB（含基准程序本身）；release 二进制 4.95 MB（字典经 `include_bytes!` 嵌入 `.rodata`，按页计入 RSS）。
- `dict.len()` = 165,361 词条（README 称约 9 MB FST 的紧凑 FSA 等价物）。

| 输入 | inputx 候选数 | 首位候选 | p50 / p95 / p99（µs，`Session::candidates()`） |
|---|---|---|---|
| nihao | 2 | 你好 \| 泥壕 | 0.4 / 0.4 / 0.5 |
| jintian | 2 | 今天 \| 津田 | 0.5 / 0.6 / 0.7 |
| jintiantianqi | 1 | 今天天气 | 0.6 / 0.6 / 0.8 |
| zhongguo | 3 | 中国 \| 种过 \| 种果 | 0.6 / 0.6 / 0.8 |
| shi | 86 | 是 \| 时 \| 事 \| 实 \| 十 \| 试 \| 师 \| 市 | 14.4 / 20.8 / 27.5 |
| zhong | 19 | 中 \| 种 \| 重 \| 终 \| 钟 \| 众 \| 肿 \| 忠 | 1.5 / 2.3 / 7.8 |
| nihaoma | **0** | — | 0.3 / 0.4 / 0.4 |
| zhongguorenmin | **0** | — | 0.6 / 0.6 / 0.7 |
| jintiantianqizhenhaowomenyiqichukuaiba（长句） | **0** | — | 0.5 / 0.6 / 0.9 |
| s / sh / z / zh / zho / zhon（首字母/前缀简拼） | **0** | — | 0.3–0.4 |
| nssd（`n's's'd`） | **0** | — | 0.3 / 0.3 / 0.3 |
| nasasx（`na'a's's'x`） | **0** | — | 0.4 / 0.4 / 0.4 |
| ooy（`o'o'y`） | **0** | — | 0.3 / 0.3 / 0.3 |
| qwdw（`q'w'd'w`） | **0** | — | 0.3 / 0.3 / 0.3 |
| bianxiao | 1 | 变小 | 0.4 / 0.4 / 0.7 |
| sjakanzn（截图例 `s'j'a'k'n'z`） | **0** | — | 0.3 / 0.3 / 0.3 |

- 长串 `jintiantianqizhenhaowomenyiqichukuaiba` 逐键（7600 次）：p50 0.5 µs / p95 5.9 µs / p99 39.4 µs / max 56.8 µs——**但几乎每个前缀候选数为 0**（只有恰好完整音节序列且命中词条时才有候选）。
- 开启 `FuzzyConfig::permissive()`（9 组模糊音）：`nihao` 2→5 条（你好/泥壕/理好/立好/立号），`zhong` 19→45 条；但 `nssd / nasasx / ooy / qwdw / sjakanzn` 仍为 0——它只做**音节级**模糊替换（z↔zh、n↔l、an↔ang…），**没有相邻键/颠倒/漏键/多键的编辑距离纠错、没有简拼、没有 26 键分词纠错**。

## 3. 与现引擎对比

| 维度 | msime-engine 0.2.0（现引擎）+ Rust 优化 | inputx-pinyin 1.4.0 |
|---|---|---|
| 全拼词条 | 39 MB 词库 + 12 MB bigram + 12 MB trigram + 4.4 MB english，支持中英混输、简拼、长句整句候选、学习/联想、翻译 gloss、神经重排 | 4.2 MB 字典（16.5 万条），仅精确全拼查表 + 音节的模糊替换；无简拼/长句/混输/纠错/学习持久化 |
| 8 个历史纠错用例 | 由 PinyinCorrection + probe 路径给出非空纠错候选（见 PinyinCorrectionEnhancementTest） | 5/8 直接 0 候选 |
| 按键延迟（host） | 改前整句均值 ~24 ms/键（拆段见 `PERF_V0984.md`），Rust 侧本轮以拆段计时 + 缓存/轻量化把同步路径压到目标 p95 < 16 ms | 0.3–40 µs（极快，这是它最大的优点） |
| 体积/内存 | 现有 assets 71 MB，host_bench peak RSS ~50 MB | 核心字典 4.2 MB，RSS ~3.7 MB；若带 bigrams+trigrams 另加 ~11 MB crate，优势变小 |
| 许可 | 现有 vendored | MIT OR Apache-2.0（可商用，无冲突） |

**结论**：inputx-pinyin 的延迟优势来自「只做精确全拼查表」这一极小工作集；换掉现引擎会丢失用户最在意的简拼/长串/混输/纠错/学习能力，明显违背「不降标准」。因此**不替换、不并行引入**（并行引入需再带 4.2 MB 二进制字典并在 JNI 层做双引擎融合，收益不抵风险；其 prefix_for_each 简拼补全想法在现引擎中已由 msime-engine 的简拼/前缀路径覆盖）。可吸收并已落实的部分：
1. 基线（确定性解码/词库/纠错规则）永在、神经重排/LLM 只做可选增强（msime-rerank 可关闭、LLM 在 :llm 独立进程）；
2. 精确桶与容错/纠错桶隔离、纠错大幅降权（×0.01 量级、模糊 ×0.5 量级），有精确匹配时纠错不得抢首选；
3. 零分配/复用缓冲、轻量 JNI 返回（`Array<String>`，无 JSON 序列化）、同帧缓存 InputConnection 读取、快速连打背压只保留最新结果；
4. 可测量验收：分段 p50/p95/p99、RSS、回归用例、关闭增强时基线正常。

许可/合规：若未来重新评估引入，需在 `rust/Cargo.toml` 以 `path`/vendor 固定 `inputx-pinyin = { version = "=1.4.0", default-features = false }` 并将 `inputx-fsa`、`inputx-pinyin-data-core` vendor 进 `rust/vendor/` 以保证 `--offline` 可复现；其数据来源（Unihan v3 / jieba MIT / pypinyin MIT / Leipzig CC-BY 4.0 / SUBTLEX-CH CC-BY 4.0）需在 NOTICE 署名。

> v0.9.109 复核：当前瓶颈已不在词典查询（引擎核心仅占总 p50 的 36–42%，剩余主要在重排/候选管线），且 v0.9.109 已将内置词库收敛到 IDXM 单文件运行时（完整 SQLite 壳仅 2.3 MB），不改变上述不引入 inputx-pinyin 的结论。
