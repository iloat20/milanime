# 水杉输入法 Android 0.11.0 深度研究报告

> 对照对象：米兰键盘 `v0.9.230`（commit `da47a07`）
> 上游基线：`metasequoiaime/msime` Android `0.11.0` tag `android-v0.11.0`（`f50d0e7dfd08ab08cf448390d71a05c2f410d763`）
> 本地 `rust/vendor/msime-engine` 来源版本：`d10a01bc5710b853a979da911535c09ed5b21283`（晚于 0.11.0 tag，已包含 0.11.0 引擎侧修复）
> 研究日期：2026-12-28
> 状态：只读研究 + `/tmp` 原型验证；**未修改生产代码、未提交、未发布**

---

## 1. 结论摘要

| 优先级 | 发现 | 证据 | 建议 |
| --- | --- | --- | --- |
| **P0** | **中文模式下 `3.14` 会变成 `3。14`**：本地缺少水杉「智能标点上下午文」 | 水杉 0.11.0 默认开启智能标点：中文模式空闲时，ASCII 数字/字母后按 `, . :` 输出 ASCII（`shared/contracts/punctuation/policy.json` + `crate/client-core/src/punctuation.rs`）；米兰 `commitPunctuation()` 无条件走 `mapChinesePunctuation()` | 新增纯 Kotlin `PunctuationPolicy` + `ImeService` 读取光标前 1 个码点，默认开启；覆盖 `3.14`、`12:30`、`v1.2`、邮箱/URL 等 |
| **P0** | **模糊音整词被纠错候选压后**：`xinqiyi` 排第 2、`xinqisi` 第 5、`xinqiliu` 第 2 | 本地 `snapshot_of_into` 的 `top_strong_weight` 把 `CAND_SOURCE_CORRECTION` 当强候选，触发了 `defer_fuzzy_weighted`；与上游 #12598 修的问题同构 | 从 `top_strong_weight` 与 `defer_fuzzy_when_exact.first_strong` 移除 `CORRECTION`；原型已使 `xinqiyi/xinqisi/xinqiliu` 首选，评测无回归 |
| **P1** | **学习使用频次缓存启动扫描**：20 万行时启动期 `ORDER BY use_count DESC LIMIT 16384` 无 `use_count` 索引 | 本地 `rust/src/engine/usage_store.rs`；合成 20 万行 Python SQLite 实测：无索引 132–138 ms、加索引 45–51 ms（桌面量级，手机放大） | 与上游 #12600「大用户词库别在启动期全扫」同思路：加覆盖/部分索引，或首启只载入较小热集、其余按需读 |
| **P1** | **标点成对/跨过/重复标点**：体验完整度高，但涉及编辑器一致性 | 水杉 `PairedPunctuationPolicy`、`arm_repeat`/`should_replace_repeat`、`arm_space_convert`；有 `editor_generation`/文档标识/光标校验和 vivo 光标异常兜底 | 分两阶段：先做「中文数字双击空格转 `。`」与空格转换补齐；再做成对引号/括号的 Stack + 跨过；最后做 2 秒重复标点替换 |
| **P2** | **空格转换覆盖不齐**：本地 `SpaceConvertPolicy` 少了 `、` 与 `「」『』〖〗` | 上游 `ascii_for_chinese_mark` 覆盖 `、`、`「」`、`『』`、`〖〗` 等；本地只有 `，。！？；：“”‘’（）《》【】` | 按本地符号面板实际键位补齐；`、` 不补空格，且需先对齐本地 `mapEnglishPunctuation('、') → ','` 的规则 |
| **不适用/已覆盖** | 0.11.0 其余更新 | 见第 2 节逐项审计 | 不需要为「对齐版本号」而移植 |

**一句话判断**：水杉 0.11.0 最值得学的不是某个大功能，而是两点：**智能标点必须结合编辑上文**、**引擎/宿主策略要能防止排序层把正确结果降级**。这两项在米兰都能用很小的改动拿到可验证收益。

---

## 2. Android 0.11.0 PR 逐项审计

| PR | 上游内容 | 米兰现状 | 结论 |
| --- | --- | --- | --- |
| `#12542` | 中文标点后按空格转 ASCII，并补英文空格（`SpaceConvertPolicy`） | v0.9.230 已移植主路径；「反悔手势」上游也只做 Windows/macOS，Android 未提供 | **已学**；可选补齐 `、`、`「」『』〖〗` |
| `#12600` | 大用户词库启动慢：空队列不读全部导入文件；首次上屏做 `stale_pinyin_upserts` 部分索引清理；失焦版本扫描移到低优先级线程 | 米兰已取消个人导入词库，无导入文件/版本扫描；但 `load_usage_cache` 启动全表排序扫描仍属同构风险 | **部分不适用**；提取「启动期只做有界读」原则，见第 5 节 |
| `#12561` | 模糊音调频查询批量读日志权重 | `options.frequency.mode = Disabled`，vendor 已含修复 | **不适用** |
| `#12598` | 模糊音整词被纠错整句顶掉 | vendor 已含 `drop_corrected_sentences_with_fuzzy_words`；但宿主的 `top_strong_weight` 仍把 `CORRECTION` 算强候选，出现同类回归 | **部分适用，P0**，见第 4 节 |
| `#12599` | 读不通简拼前段邻键纠错 | vendor 已含 `merge_alternative_tails`/`unreadable_input`；探针 `dhis` 第 6、`sgis` 第 1、`xhif` 第 4、`vunz` 第 1 | **已覆盖**，可补评测样本防漂移 |
| `#12595` | 备份恢复 | 米兰无备份/恢复功能 | **不适用** |
| `#12593` | 双拼显示原始键 | 米兰无双拼 | **不适用** |
| `#12563/#12564` | V 模式小数 | 米兰无 V 模式 | **不适用** |
| `#12565` | 大写日期 | 米兰无大写日期功能 | **不适用** |
| `#12566` | 本地语音数字 | 米兰已移除离线语音 | **不适用** |
| `#12597` | 构建重试 | 与输入体验无关 | **不适用** |

---

## 3. 深入发现 1：智能标点上下文（P0）

### 3.1 上游规则

文件：`crates/client-core/src/punctuation.rs`、`shared/contracts/punctuation/policy.json`、`docs/windows-parity.md`。

- **默认开启**：`smart_punctuation_default()` 在 Android 等宿主返回 `true`，中文标点模式下自动生效，用户无需先找开关。
- **触发条件**（`route`）：
  - 当前是中文标点模式 + 智能标点开启；
  - 当前按键是 `,`、`.`、`:` 三者之一；
  - 编辑器光标前紧邻字符是 ASCII 数字（`direct_digit`）或 ASCII 字母（`direct_letter`）；
  - 没有正在进行的组字/候选状态（组字中仍按中文标点结束组字）。
- **效果**：
  - `3.14` 保持 `3.14`（不变成 `3。14`）；
  - `12:30` 保持 `12:30`；
  - `v1.2`、`name@gmail.com`、`https://a.b` 的点/冒号保持 ASCII；
  - `!`、`?`、`;` 不在直接 ASCII 集合内，仍输出中文 `！？；`，避免过度切换。
- **读取上文的边界**：Android `MSIMEInputService.punctuation()` 用 `connection.getTextBeforeCursor(2, 0)`（最多 2 个 UTF-16 单元，足够还原前一个码点），异常直接忽略且不记录文本，读不到就按中文标点返回，保证隐私与兼容性。
- **后续联动**：智能标点直接提交 ASCII 时，不触发「空格转换」arm；只有中文标点进入后续 `armSpaceConvert` / 重复标点状态。

### 3.2 米兰现状与复现

`app/src/main/java/com/milanime/ImeService.kt`：

```kotlin
private fun commitPunctuation(key: String) {
    val text = if (chineseMode) mapChinesePunctuation(key) else mapEnglishPunctuation(key)
    commitAuxiliaryText(text, armSpaceConvert = chineseMode)
}
```

`mapChinesePunctuation()` 对 `.` 无条件返回 `。`，对 `,` 返回 `，`，对 `:` 返回 `：`，且没有读取光标前字符。因此在中文模式下：

- 输入 `3.14` → 上屏 `3。14`
- 输入 `12:30` → 上屏 `12：30`
- 输入 `v1.2` → 上屏 `v1。2`
- 输入 `a,b` → 上屏 `a，b`

v0.9.230 的 `SpaceConvertPolicy` 只解决「已上屏中文标点后按空格转 ASCII」，**无法修复标点当时就已错误上屏的问题**。

### 3.3 建议实现

1. 新增纯 Kotlin `PunctuationPolicy.kt`：
   - 输入：`chineseMode`、`smartPunctuation`、`composing`、`key`、`precedingCodePoint`（读不到传 `null`）；
   - 返回：`CHINESE`（走现有 `mapChinesePunctuation`）或 `ASCII`（直接提交半角）；
   - 规则严格对齐上游：仅 `, . :` + ASCII 字母/数字 + 空闲状态 → ASCII；其余保持中文。
2. `ImeService.commitPunctuation()`：
   - 仅在 `chineseMode && 智能标点 && !composing`（且无候选面板/无组字）时，尝试 `currentInputConnection?.getTextBeforeCursor(2, 0)`；
   - 捕获 `RuntimeException`，绝不日志/持久化编辑器文本；
   - 返回 `ASCII` 时直接 `commitText(key)`，不设置 `spaceConvertMark`；
   - 读不到前文时回退现有中文路径。
3. 设置项：
   - 推荐默认**开启**（与上游一致，且只影响 ASCII 数字/字母后的 `, . :`，风险低）；
   - 如担心用户习惯，可在「输入设置」增加开关，默认 ON，说明文案：「数字或英文后输入 . , : 时保持半角」。
4. 测试：
   - JVM 单测覆盖：`3.14`、`12:30`、`v1.2`、`a,b`、`中文.`→`。`、`中文:`→`：`、`!?;` 不变、组字中不变、关闭开关不变、前文为 `null` 回退中文；
   - 手工验收：备忘录输入 `3.14`、`12:30`、`v1.2`、`gmail.com`、`中文，中文`、`中文句号。`。

---

## 4. 深入发现 2：模糊音整词被纠错候选压后（P0，已做原型验证）

### 4.1 现象

产品路径评测探针（`eval_engine`，rerank on，本地 `v0.9.230` 词库）输入 `星期X` 全拼，期望首选被一组纠错候选挤掉：

| 输入 | 期望 | 基线名次 | 原型补丁后名次 | 基线前面的干扰候选 |
| --- | --- | ---: | ---: | --- |
| `xinqiyi` | 星期一 | 2 | **1** | 辛弃疾（CORR）、邢其毅（FUZZY） |
| `xinqisan` | 星期三 | 1 | 1 | — |
| `xinqisi` | 星期四 | 5 | **1** | 辛弃疾、新去死、新意思、辛吉斯 |
| `xinqiliu` | 星期六 | 2 | **1** | 信息流 |
| `xinqitian` | 星期天 | 2 | 2 | 星期提案 |
| `xinqiri` | 星期日 | 3 | 2 | 辛弃疾（CORR）、星期六 |
| `xinqier` | 星期二 | 2 | 2 | 心气儿 |
| `xinqiwu` | 星期五 | 1 | 1 | — |

对照上游 #12598 修复后期望：`星期一/三/四/六/天/日` 首选，`星期二/五` 可为第 2（因「心气儿」「辛其物」等精确词竞争）。米兰的 `xinqier`/`xinqiwu` 与上游一致；`xinqiyi`、`xinqisi`、`xinqiliu`、`xinqitian`、`xinqiri` 明显偏后。

### 4.2 根因

`rust/src/engine.rs` → `snapshot_of_into()`：

```rust
} else if matches!(
    src_code,
    CAND_SOURCE_EXACT | CAND_SOURCE_COMPLETION | CAND_SOURCE_CORRECTION
) && !item.sentence_association
{
    // 注释本意：只有真实词库词才配把模糊整词后置
    top_strong_weight = top_strong_weight.max(item.weight);
}
```

- `CAND_SOURCE_CORRECTION`（纠错候选，如把 `xinqiyi` 纠成「辛弃疾」）被计入 `top_strong_weight`，但注释与设计都只应把**同输入精确/补全词**当作强候选；
- 随后 `host_policy::should_defer_fuzzy_weighted` 判定模糊整词不能领跑，把 `FUZZY(2)` 降为 `FUZZY_DEFERRED(10)`；
- 结果纠错候选（层级 2）稳定压在模糊整词（层级 10）前面；
- `defer_fuzzy_when_exact()` 的 `first_strong` 也包含 `CAND_SOURCE_CORRECTION`，是同一类边界，建议同步改。

### 4.3 原型验证

临时 diff（保存于 `/tmp/fuzzy_defer_patch.diff`，**未入库**）：只从 `top_strong_weight` 的匹配里移除 `CAND_SOURCE_CORRECTION`。

验证结果：

- 目标恢复：`xinqiyi` 2→1、`xinqisi` 5→1、`xinqiliu` 2→1；`xinqiri` 3→2；`xinqier` 2、`xinqiwu` 1 保持；
- 全量离线评测无回归：
  - `eval_baseline`：Top1/Top5/Top8 = `42/47/47`（与基线一致）；
  - `eval_engine`：rerank on/off 均 `51/53/53`；延迟 on p50≈12.5 ms、p95≈77 ms（与基线相近）；
- 未跑：全量 `cargo test` / Android 单测（原型阶段只重建 release 评测二进制并还原了工作树）。

**残留未解**：
- `xinqitian` 仍被「星期提案」压第 2；
- `xinqiri` 改为第 2 后被「星期六」压；
- 这两项不是本次 `top_strong_weight` 一处能解，需要继续查候选来源（词库权重/联想/重排），不要在上线补丁里顺手猜测。

### 4.4 建议落地

1. 修改两处：
   - `snapshot_of_into` 中 `top_strong_weight` 匹配移除 `CAND_SOURCE_CORRECTION`；
   - `defer_fuzzy_when_exact` 的 `first_strong` 同样只认 `EXACT | COMPLETION`。
2. 增加回归测试：
   - Rust 单测锁定 `xinqiyi → 星期一`、`xinqisi → 星期四`、`xinqiliu → 星期六` 首选，以及模糊整词不被纠错压后的 source 层级；
   - 评测集新增 8 个 `星期X` 用例，今后升级 vendor 自动防漂移；
   - 保留 typo 用例（`zhonngguo`、`niko` 等）对比，确认没有把「真正纠错」弄坏。
3. 风险说明：移除 `CORRECTION` 强候选后，某些「输入确实是错拼、且模糊整词权重很高」的边界可能换成模糊词领先；必须用 typo 评测集 + 单测覆盖后再发布。

---

## 5. 深入发现 3：学习使用频次缓存的启动扫描（P1）

### 5.1 与 #12600 同构的风险

上游 #12600 的核心不是某个 SQL，而是原则：**键盘启动/首次上屏不要同步扫描大用户表**。

米兰对应位置：`rust/src/engine/usage_store.rs` → `load_usage_cache_limited()`：

```sql
SELECT context, word, use_count, updated_at FROM candidate_usage_counts
WHERE use_count > 0
ORDER BY use_count DESC, updated_at DESC
LIMIT ?1
```

- 表最大约 `USAGE_CACHE_MAX_ENTRIES = 16_384` 条进入内存，但 **SQL 需要先把表中所有 `use_count > 0` 的行按 `use_count` 排序再取前 16,384**；
- 现有索引只有 `idx_candidate_usage_counts_context(context)`，对 `ORDER BY use_count` 无效；
- `engine::init()` 在键盘启动的后台线程执行 `load_usage_cache()`，但宿主 `pendingEngineKeys` 的首次按键要等 `engineReady = true` 才回放，因此这段耗时会直接进入**首键延迟**。

### 5.2 数量级实测（合成 20 万行）

用与本项目相同 SQL/表结构的 Python SQLite（桌面环境，仅看数量级）：

| 条件 | 三次查询耗时 | 说明 |
| --- | ---: | --- |
| 无 `use_count` 索引 | 137.8 / 135.1 / 131.8 ms | 全表扫描 + 排序后取 16,384 行 |
| 增加 `(use_count DESC, updated_at DESC)` 索引 | 51.1 / 48.4 / 47.1 / 45.2 / 44.5 ms | 一次建索引 173.5 ms；仍需读 16k 行 |
| 再优化方向 | 未测 | 启动只载入较小热集（如 2–4k）+ 上下文缺失时按需查；或建立部分覆盖索引 `WHERE use_count > 0` |

注：真实手机上 SQLite 与 Rust `rusqlite` 读取转换开销会叠加，但 Python 测的是同一 SQLite 排序/扫描量级，足够说明「无索引 O(N log N)」值得修。学习库到 20 万行上限前，这个开销会随使用增长。

### 5.3 建议

1. 优先加索引：`CREATE INDEX IF NOT EXISTS idx_candidate_usage_counts_use ON candidate_usage_counts(use_count DESC, updated_at DESC) WHERE use_count > 0;`（需在 schema 初始化处创建，注意旧库升级时只建一次）。
2. 复测 `load_usage_cache` 在 1 万 / 5 万 / 20 万行下的冷启动耗时，记录到启动性能审计；若仍 > 20 ms，缩小启动热集或改为「上下文首次查询时懒加载」。
3. 这项与上游 #12600 的 `stale_pinyin_upserts` 部分索引清理不是同一个表，但设计原则一致，可作为 v0.9.231 的小型性能项。

---

## 6. 深入发现 4：水杉标点体系的交互完整度

### 6.1 水杉的分层

- 规则契约：`shared/contracts/punctuation/policy.json`（`simple`/`alternating`/`nested`/`enumerationComma`/`preserveEnglish` 等）；
- 纯策略：`crates/client-core/src/punctuation.rs`（路由、重复标点、空格转换、双空格句号）；
- 纯 Kotlin/Java 宿主策略：`platforms/android/java/app/msime/android/policy/`，可在 JVM 直接 smoke test；
- 编辑器状态：Android `MSIMEInputService` 只负责读取前/后文、跟踪输入框、调用策略并写回；
- 每次替换带 `editor_generation`/会话标识，异步回包过期不会误删编辑器内容。

这种拆分方式正是米兰 v0.9.230 `SpaceConvertPolicy` 的方向，值得继续把标点规则从 `ImeService` 的 `when` 中抽出来。

### 6.2 三个可借鉴交互

**(1) 重复标点转中文（成本低，体验细）**

- 智能标点输出 ASCII `, . :` 时记录「上次提交字符 + editor generation + 2 秒窗口」；
- 2 秒内再按同一键，且编辑器光标前仍是上次那个 ASCII 字符、无组字/候选，则把 ASCII 替换为对应中文 `，。：`；
- 结果：中文模式写数字 `3.14` 第一次是 `.`，再按一次 `.` 变 `。`；既能写小数又能快速回到中文句读。

**(2) 成对标点自动补后半 + 跨过（成本中高，价值高）**

- Engine 只上屏半个左括号/引号，Android 宿主补右半并维护 `PairedPunctuationPolicy.Stack`（最多 16 层，按输入框/文档隔离）；
- 用户再按右半键时「跨过」已补的右半，不重复输入；
- 必须防的坑（上游笔记 `2026-10-08-android-paired-punctuation.md` 的真实事故）：
  - 关闭「跨过」或读不到光标后文时不跨过，直接清栈；
  - `commitText(closing, 0)` 在部分 vivo 设备光标参数异常，需要同步读取 `getTextBeforeCursor/getTextAfterCursor` 并用左方向键纠正；
  - 符号面板中 ASCII `<` 和 ASCII 引号不配对；书名号自动闭合后要通知 Engine 该层已闭合，否则下一次 `<` 会按嵌套处理；
  - 输入框切换/文档变化时清栈，避免跨输入框误删。
- 产品顺序建议：先做 `()（）/“”/《》` 自动闭合 + 跨过，且默认关闭或灰度，跑真机兼容性后再开。

**(3) 中文双空格句号（成本低）**

- 上游 `double_space_period`：500 ms 内双击空格，前文不是空白且不是 ASCII 字母/数字 → 输出 `。`；ASCII 句内 → `. `；
- 米兰现状：`ImeService` 只在英文模式做 700 ms 双击空格补 `. `，中文模式没有；
- 可选优化：中文空闲模式双击空格补 `。`（需确认不与「空格选首选/上屏空格」冲突，且组字中必须禁用）。

### 6.3 米兰 `SpaceConvertPolicy` 的覆盖差异

本地 `SpaceConvertPolicy.asciiFor()` 当前支持：

`。，！？；：“”‘’（）《》【】`

水杉 `ascii_for_chinese_mark` 还包含：

- `、` → `,`（按源键 `\` 或 `/` 解析，`enumeration_comma_ascii`；不补空格）；
- `「」` → `'`、`『』` → `"`、`〖〗` → `[]`。

米兰当前符号面板没有 `「」『』〖〗`，可暂不处理；`、` 已有独立键（本地 `mapEnglishPunctuation('、') → ','`），若补齐需同步处理「转 ASCII 后不补空格」与中文直接映射规则的一致性，建议单独小 PR 做。

---

## 7. 工程方法与可迁移经验

1. **规则属于纯策略，宿主只做 I/O**：水杉把标点规则做成契约 JSON + Rust 纯函数 + 宿主纯策略，便于跨平台一致和 JVM 测试。米兰的 `SpaceConvertPolicy` 已是正确样板，下一步应把 `PunctuationPolicy`（智能标点/重复/成对）继续按这个方式拆，避免在 `ImeService` 堆分支。
2. **候选来源语义要在排序层说清楚**：这次模糊音回归的根因不是 vendor 引擎缺功能，而是米兰宿主把 `CORRECTION` 与 `EXACT/COMPLETION` 混为强候选。凡是「某类候选是否可以压过另一类」的权重，都应显式按来源分层，并用单测锁定 source 层级。
3. **异步状态必须带代次**：水杉用 `editor_generation`、文档标识、会话令牌拒绝过期写回；米兰已有 `inputSessionToken`、`selectInFlight`、`displayIndex→engineIndex`，可继续在标点写回、成对栈、空格转换上复用同样的 guard 模式。
4. **回归样本从上游 release note 复制**：上游 0.11.0 的 `星期X`、简拼邻键、空格转换用例都是现成的回归资产。建议把本次探针用例并入 `eval/` 的固定集，升级 vendor 时自动跑，避免「引擎已修、宿主又引入漂移」。
5. **启动热路径的数据库访问要有上限**：上游 #12600 的三个修复共同指向「启动/首次上屏不扫描全表」。米兰的 `load_usage_cache` 应按这一标准重新审计（第 5 节）。

---

## 8. 建议落地顺序

### 第一批（小改动、可量化，建议作为下一版核心）

1. **P0 智能标点上下文**：`PunctuationPolicy.kt` + `ImeService` 接线 + 设置默认开启 + JVM 单测；手工验收 `3.14`、`12:30`、`v1.2`、`name@gmail.com`。
2. **P0 模糊整词排序修复**：移除两处 `CAND_SOURCE_CORRECTION` 强候选 + 8 个 `星期X` 回归用例 + typo 对比；跑 Rust 单测、Android 单测、`eval_baseline`/`eval_engine`、`verify-all.sh`、签名/隐私检查后，按只发 release APK 的流程发布。
3. **评测集补样本**：将 `星期X`、`3.14` 类场景写入固定评测，防止后续反复。

### 第二批（体验补齐）

4. `SpaceConvertPolicy` 补 `、`（以及符号面板未来新增的引号类型）。
5. 中文双空格句号（需先确认空格键在中文空闲态的现有行为）。
6. 学习使用频次缓存加索引，并实测 1 万/5 万/20 万行冷启动耗时。

### 第三批（较大交互改造）

7. 重复标点 2 秒内二次按键转中文（依赖智能标点先落地）。
8. 成对括号/引号自动闭合 + 跨过：先做默认关闭的灰度实现，按上游笔记逐个处理 vivo 光标异常、输入框切换清栈、书名号嵌套通知 Engine 等边界。

---

## 9. 验证与局限声明

- 本报告没有修改生产代码、没有提交、没有发布任何 APK；v0.9.230 资产与 tag 保持不变。
- 模糊音补丁只在临时工作树验证，并已 `git checkout -- rust/src/engine.rs` 还原；`/tmp/fuzzy_defer_patch.diff` 为唯一草稿，正式实现需要重新走完整测试/发布流程。
- 启动缓存耗时是桌面 Python SQLite 合成 20 万行数据，仅用于证明查询计划数量级；上线前需在 Rust/真机数据上复测。
- 智能标点结论基于源码阅读（`MSIMEInputService.punctuation()` 与本地 `commitPunctuation()`），尚未在真机做输入录屏回归；落地时需按 3.3 的验收用例逐项验证。
- 上游版本引用：`metasequoiaime/msime` tag `android-v0.11.0`（`f50d0e7d`）；本地 vendor `d10a01bc`。0.11.0 PR 列表与补丁摘要来自上游 release notes/PR；如果上游后续追加 PR，应以最新 tag 复核。

---

## 附：关键文件索引

| 文件 | 用途 |
| --- | --- |
| `/tmp/msime-upstream/crates/client-core/src/punctuation.rs` | 上游标点路由/重复/空格转换/双空格句号 |
| `/tmp/msime-upstream/shared/contracts/punctuation/policy.json` | 上游标点映射契约 |
| `/tmp/msime-upstream/platforms/android/java/app/msime/android/core/MSIMEInputService.java` | 上游 Android 标点、成对、空格转换接入 |
| `/tmp/msime-upstream/.agents/notes/implemented/feature/2026-10-08-android-paired-punctuation.md` | 上游成对标点踩坑记录 |
| `/tmp/msime-upstream/.agents/notes/implemented/feature/2026-12-18-space-convert-trailing-space.md` | 上游空格转换说明 |
| `app/src/main/java/com/milanime/ImeService.kt` | 本地 `commitPunctuation` / 空格 / 标点入口 |
| `app/src/main/java/com/milanime/SpaceConvertPolicy.kt` | 本地 v0.9.230 空格转换策略 |
| `rust/src/engine.rs` | 本地 `snapshot_of_into`、`top_strong_weight`、`defer_fuzzy_when_exact` |
| `rust/src/host_policy.rs` | 本地模糊后置策略 `should_defer_fuzzy_weighted` |
| `rust/src/engine/usage_store.rs` | 本地 `load_usage_cache_limited` 启动查询 |
| `/tmp/fuzzy_defer_patch.diff` | 本次模糊音原型 diff（未应用） |