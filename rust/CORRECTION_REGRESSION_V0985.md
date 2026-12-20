# 纠错 / 切分回归基线记录（v0.9.85 采集时点）

> 用途：Rust 引擎「mmap 前缀索引 + 词格解码增量/剪枝」大改**之前**的工作区基线，供改后同口径对比。
> 采集人：纠错/切分子代理；采集时未改动 `rust/src`、`rust/vendor`、`build.gradle.kts`、Kotlin View 与 ImeService/NativeBridge，只复用现有 `rust/examples/` 命令行示例。
> 注意：采集时点 Rust 性能子代理已在 `rust/src`、`rust/vendor` 有并行改动；本表记录的是**当前工作区实际输出**，改完后需按同一命令复跑对比。

## 0. 采集方法与隔离

- 词典版本：词库 2.0.46（`app/src/main/assets/dict`，pinyin.db 581,431 条 / english.db 74,187 条，含常用/金融词与英文混输策略）。
- 词典副本：`app/src/main/assets/dict` → `mtmp/dict_reg`（71 MB，只读使用）；未触碰 `mtmp/dict`（本就不存在）。引擎运行目录落在 `mtmp/msime/`，host_eval 临时目录落在系统 temp `milanime_eval_*`。
- 所有 cargo 命令均经 `flock heavy.lock` 串行；工具链 rustc/cargo 1.100.1，release profile。
- 复用示例：`host_eval --probe <串>`（单串回放，取前 15 候选）、`correction_probe`（内置纠错探针）、`host_smoke`（内置断言冒烟）、`host_bench`（单键延迟分布）。未新增/修改示例源码。
- 原始日志：`mtmp/baseline_raw.txt`（批量 probe）、`mtmp/baseline_probe.txt`（correction_probe）、`mtmp/baseline_smoke.txt`（host_smoke）；复现脚本 `mtmp/run_baseline.sh`。

## 1. 指定用例基线结果（引擎侧候选）

判定口径：`top1 ✓` = 首选即期望词；`top5 ✓` = 期望词进前 5；`未命中` = 前 15 未见。

### 1.1 中文 / 拼音（默认会话，模糊音开，混输英文关闭）

| 展示输入 | 喂给引擎串 | 期望 | 引擎首选 | 前 5 候选（实际） | 判定 |
| --- | --- | --- | --- | --- | --- |
| `nihao` | `nihao` | 你好 | 你好 | 你好 / 你好像 / 你好好 / 你好多 / 拟好 | **top1 ✓** |
| `diushi` | `diushi` | 丢失 | 丢失 | 丢失 / 丢失了 / 丢失在 / 丢失率 / 丢 | **top1 ✓** |
| `jin'tian'tian'qi` | `jintiantianqi` | 今天天气真好 | 今天天气 | 今天天气 / 今天天气好 / 今天提案其 / 进提案天气 / 进提案提案其 | **未命中**「今天天气真好」；「今天天气好」top2 |
| `jintiantianqizhenhaowomenyiqichukuaiba` | 同左（长串 38 字母） | 整句 | 今天天气真好我们一起出快把 | 今天天气 / 今天 / 金田 / 锦田 / 进 | 首段「今天天气真好」正确；**末段「出快把」为别字**（pinyin `chukuaiba` 未正确切到目标词），长串整句解码见 §5 待复核 |
| `n's's'd` | `nssd` | 你身上的… | 你身上的 | 你身上的 / 年少时 / 你是谁 / 你身上 / 你试试 | **top1 ✓** |
| `o'o'y` | `ooy` | （Kotlin 纠错 8 条，见 §2） | 哦哦 | 哦哦 / 噢噢 / 哦 / 欧 / 噢 | 引擎侧为感叹词候选；纠错变体见 §2 |
| `na'a's's'x` | `naassx` | （Kotlin 纠错 8 条，见 §2） | 纳爱斯 | 纳爱斯 / 拿啊 / 哪啊 / 那 / 哪 | 同上；引擎未做整串纠错 |
| `bian'xiao` | `bianxiao` | 合法全拼，**不误纠** | 变小 | 变小 / 变小了 / 边笑 / 边笑边 / 边笑边说 | 合法切分正常；`probeCorrections` 返回空 ✓ |
| `q'w'd'w` | `qwdw` | 纯简拼，**不误纠** | 权威地位 | 权威地位 / 权威的 / 去外地 / 气温度 / 气味的 | 简拼出词正常；`probeCorrections` 返回空 ✓ |
| `zongguo` | `zongguo` | 中国（zh/z 模糊） | 中国 | 中国 / 种过 / 种果 / 中过 / 中果 | **top1 ✓**（zh/z 模糊由引擎 fuzzy 规则生效） |
| `shnjhcms`（截图例） | `shnjhcms` | 十年九旱 / 三年计划 / 三年级 / 四年级 / 十年间 | 十年九旱 | 十年九旱 / 十年间 / 是哪家 / 受难节 / 水凝胶 | 十年九旱 top1 ✓、十年间 top2 ✓；**三年计划 / 三年级 / 四年级 未召回** |
| `aijinlong` | `aijinlong` | 新词观察 | 哎金龙 | 哎金龙 / 挨近 / 哀矜 / 爱静 / 爱警 | 库内无明确目标词条，未命中 |
| `gupiao` | `gupiao` | 股票 | 股票 | 股票 / 股票市场 / 股票价格 / 股票基金 / 孤僻奥 | **top1 ✓** |
| `damoxing` | `damoxing` | 大模型 | 大模型 | 大模型 / 打磨 / 大漠 / 达摩 / 大摩 | **top1 ✓** |
| `aigc`（中文会话） | `aigc` | AIGC | 爱国 | 爱国 / 挨个 / 爱过 / 艾格 / 挨过 | 中文会话未出 AIGC；英文会话见 1.2 ✓ |
| `kxian` | `kxian` | K线（观察） | 空闲 | 空闲 / 可先 / 刻线 / 快线 / 康县 | **未见「K线」** |
| `ai`（中文会话） | `ai` | AI | 哎 | 哎 / 唉 / 爱 / 癌 / 挨 | AI 未进中文 top5；英文会话 top2 |

### 1.2 中英混输英文候选（`--english`）

| 输入 | 期望 | 引擎首选 | 前 5 候选 | 判定 |
| --- | --- | --- | --- | --- |
| `teacher` | teacher | teacher | teacher / 特爱 / 特案 / 特 / 忒 | **top1 ✓** |
| `glass` | glass | glass | glass / 格拉斯 / 格拉索 / 过辣 / 旮旯 | **top1 ✓** |
| `class` | class | class | class / 吃辣 / 欻啦 / 查啦 / 错啦 | **top1 ✓** |
| `etf` | ETF | ETF | ETF / 儿童房 / 儿童 / 而他 / 额头 | **top1 ✓** |
| `ipo` | IPO | IPO | IPO / 皮哦 / 皮 / 批 / 披 | **top1 ✓** |
| `deepseek` | deepseek | deepseek | deepseek / 得而 / 德尔 / 的 / 得 | **top1 ✓** |
| `chatgpt` | ChatGPT | ChatGPT | ChatGPT / 插图 / 插头 / 茶汤 / 查体 | **top1 ✓** |
| `aigc` | AIGC | AIGC | AIGC / 爱国 / 挨个 / 爱过 / 艾格 | **top1 ✓** |
| `ai` | AI | 哎 | 哎 / **AI** / 唉 / 爱 / 癌 | AI top2（中文感叹词占位首选） |

## 2. Kotlin 纠错层基线（`PinyinCorrection.variants`，纯 JVM 已锁定断言）

合法全拼 / 纯声母简拼返回空，不打扰引擎；非法含噪串才生成可切分候选，去重后 ≤ `MAX_VARIANTS=8`。

| 输入 | variants 输出（按代价排序，已去重） | 理由 |
| --- | --- | --- |
| `o'o'y` | `oyo`、`oo`、`oou`、`ooya`、`ooye`、`ooyi`、`ooyo`、`ooyu`（8 条） | 元音段 `o` 不算声母简拼；整串 `ooy` 切分失败，走颠倒/删除/邻键/插入 |
| `na'a's's'x` | `naasasaxi`、`naasesaxi`、`naasisaxi`、`naasusaxi`、`naasasexi`、`naasasixi`、`naasasuxi`、`naasasaxu`（8 条） | 分段级纠错：辅音段补成 `sa/se/si/su`、`xi/xu`；基线 `na+a+sa+sa+xi` |
| `bian'xiao` / `bianxiao` | 空列表 | `segmentCount("bianxiao")==2`（bian\|xiao），输入合法，纠错层不介入 |
| `q'w'd'w` | 空列表 | q/w/d/w 全部合法声母，纯简拼跳过 |
| `s'j'a'k'n'z`（截图混合简拼） | 非空，候选均合法、去重、≤8 | 夹杂元音段 `a`，不按纯简拼跳过 |

## 3. 内置示例基线

### 3.1 `correction_probe`（内置 10 条探针，原始日志 `mtmp/baseline_probe.txt`）

| 标签 | 引擎首选 / 代表候选 | `probeCorrections` 返回 |
| --- | --- | --- |
| `na'a's's'x` | 纳爱斯 / 拿啊 / 哪啊 / 那 / 哪 | `[]`（变体 `nax`） |
| `bian'xiao` | 变小 / 变小了 / 边笑 / 边笑边 / 边笑边说 | `[]`（变体 `bianxiao bianxiao`） |
| `o'o'y` | 哦哦 / 噢噢 / 哦 / 欧 / 噢 | `[]`（变体 `oy`） |
| `q'w'd'w` | 权威地位 / 权威的 / 去外地 / 气温度 / 气味的 | `[]`（变体 `wudu`） |
| `zongguo`（zh/z） | **中国** / 种过 / 种果 / 中过 / 中果 | `[]`（变体 `zhongguo`） |
| `nifuli`（n/l） | 礼服呢 / 你福利 / 尼弗 / 匿伏 / 礼服 | `[]`（变体 `lifeli`） |
| `ansheng`（an/ang） | 安生 / 安盛天平 / 按省份 / 按剩余 / 安神 | `[]`（变体 `angsheng`） |
| `qindian`（in/ing） | 寝殿 / 钦点 / 亲弟按 / 轻点 / 清点 | `["qingdian","轻点","清点","庆典","请点","请点击这里","请点这里"]`（唯一探测出纠错串的一条） |
| `nihao`（基线） | **你好** / 你好像 / 你好好 / 你好多 / 拟好 | — |
| `xiexie`（基线） | **谢谢** / 写写 / 歇歇 / 写些 / 斜斜 | — |

### 3.2 `host_smoke`（内置断言全部通过）

- `init -> true`；`select(0)` 上屏「你好」；上屏后进入联想态。
- 用户短语：`setUserPhrases=true`、`resetLearning=true`、短语恢复 `pos=3`、声母简拼命中 `true`。
- 单字候选删除：`handled=false`（引擎拒绝，符合预期）。
- 学习开关：off=true（676ms）commit=你好，on=true（654ms）短语保留=true。
- 神经整句重排：off=true（675ms）/ on=true（656ms），首选均为「今天天气真好」，短语保留=true。
- `shutdown` 完成。

### 3.3 `host_eval` 内置套件（40 条）

| 模式 | top1 | top5 | 备注 |
| --- | --- | --- | --- |
| 默认（混输英文关） | 26/40 | 29/40 | 未命中集中在英文词（meeting/hello/python/iphone/github/email/wifi/ok/pdf）与 `ai→AI` |
| `--english`（混输英文开） | 32/40 | 37/40 | 残余未命中：`ok`（首选 `OK`，大小写差异）、`pdf`（首选 `PDF`，大小写差异）、`woyaomeeting`（中英混输短语未命中） |

## 4. 性能基线（`host_bench`，release，开发机，单键延迟）

| 串 | 轮数 | avg | p50 | p95 | p99 | max |
| --- | --- | --- | --- | --- | --- | --- |
| `nihao` | 300 | 39629.6 µs | 40041 µs | **47180 µs** | 55764 µs | 77054 µs |
| `jintiantianqizhenhaowomenyiqichukuaiba` | 100 | 39903.0 µs | 40013 µs | **43364 µs** | 51474 µs | 102144 µs |

阶段拆分（`nihao`，p50）：`refresh` 15960 µs、`dict` 15811 µs、`fuzzy` 7993 µs、`mixed` 23866 µs、`quick` 8008 µs；`snapshot` 98 µs、`rerank` 59 µs（p99 120 µs）。前缀 KV 复用 4159 / 计算 1601。

> 目标：单键 **p95 < 16 ms**。当前基线 p95 ≈ 43–47 ms，差距明显；热点在 `dict / mixed / refresh / fuzzy / quick` 阶段，解码 `decode/sql/scheme` 阶段当前为 0（未启用）。改后需用同一串、同一轮数复跑对比 p50/p95/p99 与阶段拆分。

## 5. 待改后复核的退化点 / 未命中清单

1. **整句切分**：`jintiantianqi` 不出「今天天气真好」（仅到「今天天气好」）；长串 `…chukuaiba` 末段出「出快把」别字，需复核词格增量解码后的整句召回与切分边界。
2. **截图例 `shnjhcms`**：`三年计划 / 三年级 / 四年级` 未召回（当前仅十年九旱、十年间）。
3. **金融/新词**：`kxian` 未出「K线」；`aijinlong` 库内无目标词条；`aigc` 在纯中文会话未召回（需英文混输策略）。
4. **英文大小写与混输短语**：`ok`/`pdf` 展示为 `OK`/`PDF` 与期望大小写不一致；`woyaomeeting` 中英混输短语未命中。
5. **性能**：p95 远超 16 ms 目标，重点盯 `dict / mixed / refresh / fuzzy / quick` 阶段随 mmap 前缀索引与增量剪枝的回落幅度。
6. **纠错探测**：基线仅 `qindian→qingdian` 一条 `probeCorrections` 出结果；改后确认纠错串试算路径未被解码重构破坏（`bianxiao`/`qwdw` 仍须不误纠）。

## 6. 复现命令

```bash
export PATH="$HOME/.cargo/bin:$PATH"
cd milanime/rust
# 词典副本（首次）
rm -rf ../mtmp/dict_reg && cp -r ../app/src/main/assets/dict ../mtmp/dict_reg
# 构建（串行锁）
flock heavy.lock cargo build --release --examples
# 批量中文/英文探针
flock heavy.lock ./target/release/examples/host_eval ../mtmp/dict_reg --tag base --probe <串>
flock heavy.lock ./target/release/examples/host_eval ../mtmp/dict_reg --tag base --english --probe <英文串>
# 内置探针 / 冒烟 / 基准
flock heavy.lock ./target/release/examples/correction_probe ../mtmp/dict_reg
flock heavy.lock ./target/release/examples/host_smoke ../mtmp/dict_reg nihao
flock heavy.lock ./target/release/examples/host_bench ../mtmp/dict_reg nihao 300
```

批量脚本：`mtmp/run_baseline.sh`；原始日志：`mtmp/baseline_raw.txt`、`mtmp/baseline_probe.txt`、`mtmp/baseline_smoke.txt`。
