# 水杉 Android 0.11.0 触控 / 无障碍 / 词格与重排模块深挖（2026-12-29）

对照基线：水杉 Android 0.11.0（`metasequoiaime/msime` 提交 `d10a01bc`，本机只读检出 `/tmp/msime-upstream`）与米兰 `v0.9.232`（`f7ccfca`）。本轮仍严格只做**全拼 26 键**，不引入双拼、九键、14/18 键、五笔、滑行、震动或音效；不复制上游 GPL-3.0 Android Java 代码。

## 1. 结论先行

| 能力 | 水杉 0.11.0 的做法 | 米兰 v0.9.232 现状 | 本轮结论 / 动作 |
|---|---|---|---|
| 键区最近键命中 | 每个键是独立 View，键缝用 `KeyboardGapPolicy` 把外边距还给所属键；按下点另由 `TouchPointPolicy` 交给引擎做 26 键双拼触点纠错 | Canvas 单 View；`findKey()` 先精确命中键帽，再在 16dp `tapSlop` 内按到矩形边的欧氏距离找最近键；抬手仍在容差内时始终按初始按下键生效 | **已有且对全拼足够**。不引入双拼触点纠错（只做全拼）；最近键命中语义已覆盖水杉的“键缝不死区”，本轮不扩大键区误触半径 |
| 多指独立 | 各按键 View 各自处理按下；触点纠错按“键”存按下点 | 10 槽 `ptrIds/ptrKeys` 独立跟踪，每指独立计时、滑动、抬起；按下/移动/抬起只失效关联键脏区 | **已有**。本轮新增按压高亮按槽位独立绘制，多指同时按下的每个键都有各自反馈；涟漪按每个按键最早按下时刻计算 |
| 按下即反馈 | `KeyPressFeedbackPolicy` 在 ACTION_DOWN 命中即给按键音/振动，并把随后 click 的第二次反馈消耗掉 | `ACTION_DOWN` 立即 `invalidateKeyArea`，但玻璃/实色页静态键帽原本**不画按键按下态**（功能键、数字九宫格键除预览外几乎没有视觉反馈） | **本轮补齐**：所有键按下立即叠一层按压底色（玻璃轻压暗 `#26000000`，实色轻提亮 `#2EFFFFFF`），不再只依赖字母预览气泡 |
| 按键动画 | `KeyboardPressFeedback`：按下 60ms 缩到 0.94 并下移 1dp，抬起 180ms Overshoot 回弹；跟随系统动画时长缩放 | v0.9.130 为省 120Hz 帧把预览气泡改成静态；Canvas 烘焙层无法对单键直接改 View scale | **本轮以低开销方案补齐**：按住前 140ms 从键心扩散短涟漪（先快后慢），与按压底色一起只重绘当前按键脏区；系统 `ANIMATOR_DURATION_SCALE=0` 或设置关闭时退化为静态高亮。不恢复每键 60/180ms 缩放动画，避免把 120Hz 管线重新顶满 |
| 长按/滑动选项 | `SwipeHintPolicy`：字母键沿设置方向滑过 14dp（14–48dp 可调）输入键顶提示字符；组字中长按/滑动都退化为普通点按；长按逗号弹常用标点 | 字母键长按出键顶字符、退格长按连删/左滑删/上滑快删、空格长按设置/左右滑移光标；**缺**字母上滑提示，逗号长按只有固定句号 | **本轮补齐**：① `SwipeSymbolPolicy` 字母上滑 14dp 出键顶符号/数字（预览气泡同步显示将输入字符，组字中自动禁用）；② `CommaLongPressPolicy` 长按逗号弹 6 项常用标点条（`。！？、；：`），默认 `。`，手指右滑每 18dp 切换，松手上屏；不滑直接松手保持旧行为 |
| 无障碍描述 | 原生 View/Button，节点文本 + 长按语义由系统控件给出 | Canvas 虚拟按键节点，支持 click / long-click / accessibility focus；v0.9.232 已有按键说明 | **本轮补齐新手势说明**：空格（左右滑动移光标/长按设置）、退格（按住连删/左滑删/上滑快删）、逗号（长按选择常用标点）、字母键（长按或上滑输入键顶字符）；TalkBack 长按仍可直达默认项 |
| 词格/整句 | `lattice/decode.rs` + bigram/trigram + octagram + neural，词格 n-best 走神经重排；`offensive_words` + `mild_slang` 数据治理 | vendor 同源词格（本地定制 `SENTENCE_SINGLE_CHAR_Z` 长句单字归一、log 定点权重、QJ 零拷贝词典、NWX1 搭配、整句粗口过滤） | **算法与工程均不落后**。本轮新增真实资产回归测试，锁定长句首选/替代读法、短输入不被整句挤占、粗口表内嵌后备与豁免写法 |
| ngram / octagram | bigram/trigram `NgramTable`；octagram `.gram` 只读 mmap（Rime Darts，`GramDb::query` 给搭配强度，未命中回退 `non_collocation_penalty`） | `msime-bigram.bin`、`msime-trigram.bin` 各 6,000,016 B；`qwen14b-zh-hans.gram` 11,935,788 B；另有 `msime-contextlm.bin` 字符 bigram 与 NWX1 表；`.gram` 只参与整句/搭配，不劫持句尾单字 | **三条链路齐备且资产真实可读**：回归测试实际 `GramDb::load` 并验证真实搭配 `今天/天气` 得分高于未命中惩罚；保持 v0.9.190 句尾单字保护 |
| 神经重排 | `chinese-ime-lm` `Reranker`：最多前 12 条词格路径，`static + λ(neural-static)`，λ=0.5，前文取最后 64 字；模型缺失只降级不掉会话 | `sentence-model.safetensors`（4,486,280 B）经 `SentenceReranker` 后台异步评分并缓存；另自研 `msime-rerank.bin`（36,944 B，int8 mmap、前缀 KV、置信差阈值）默认开启可关；v0.9.232 之前已做 mmap 加载与首键预热 | **已对齐并多一层候选尾重排**。回归测试锁定 safetensors 可加载、int8 权重文件存在；设置页开关仍保留，缺失自动回退 n-gram |

## 2. 水杉触控实现里值得注意、但本轮有意不做/暂缓的点

1. **双拼触点纠错（`TouchPointPolicy`）**：只服务 26 键双拼等方案，把按下点连同几何送给引擎。用户已拍板只做全拼，故不接入；未来开放双拼时应直接复用这套“按下点随键存、不随指针存”的设计，避免多指连按时取错点。
2. **长按/滑动方向与距离可调**：水杉 `SwipeHintPolicy` 支持上滑/下滑，距离 14–48dp 可调（步进 2dp）。本轮只做向上 14dp 以保持选项少、行为易预期；如后续有误触反馈再加方向/距离设置，不预先增加 UI。
3. **组字中长按也退化为普通点按**：水杉在候选栏可见（非联想）时同时关闭长按与滑动。米兰目前仍保留长按输出键顶字符（用户既有习惯），只关闭上滑（意外纵向漂移的主要来源）。若真机发现长按误触，再按水杉规则收紧。
4. **26 键底行样式（逗号句号 / 长空格 / 表情键）与手势底栏**：属于布局/底栏工程，和“键区最近键命中/按下反馈”不是同一层；本轮不做，避免在一个版本里同时动键位几何与手势。
5. **按键音/振动**：用户此前明确不要震动/音效，米兰只做视觉反馈（按压底色 + 涟漪），不引入 `HapticFeedback` 或 `SoundPool`。

## 3. 词格 / ngram / octagram / 神经重排核对结果

- **词格**：`rust/vendor/msime-engine/src/lattice/decode.rs` 为本地定制分支，保留比上游更积极的长句单字归一（≥5 音节 `SENTENCE_SINGLE_CHAR_Z=300`，短输入仍 `1e6`），并有粗口词不入整句/纠错整句/联想、整段输入命中例外等逻辑。新增回归测试用真实词库断言 `bangzhuwanchengyijianhaoshi` 首选“帮助完成一件好事”且存在替代读法，`pengyo` 前 5 仍有“朋友”。
- **ngram**：`NgramTable` 读取 `msime-bigram.bin` / `msime-trigram.bin`，整句解码与组合排序共用；另有 `msime-contextlm.bin` 纯 CLM1 字符 bigram（v0.9.222 已移除维基词频先验 WFQ1）。本轮未改格式与权重，避免破坏既有评测基线。
- **octagram**：`qwen14b-zh-hans.gram` 由 `GramDb::load` mmap 读取，`GramConfig::default()` 为 6/2/-14/-6/-100/-18；回归测试验证 `GramDb::load` 成功且 `query("今天","天气",false)` > `-6.0`、生僻搭配回退 `-6.0`。默认注入整句 `collocation_model`，缺失或 `MILANIME_NO_GRAM=1` 自动回退；`gram_tail_hijack_regression` 继续保证句尾单字不被 `.gram` 劫持。
- **神经重排**：整句侧 `sentence-model.safetensors` 可加载（回归测试断言），由后台单线程 `SentenceReranker` 前缀缓存评分，不阻塞按键线程；候选尾侧 `msime-rerank.bin`（MRERANK1，36,944 B）为 int8 mmap + 前缀 KV；设置页 `neural_rerank_enabled` 可关，关闭或缺失自动回退 n-gram。
- **粗口治理**：本地词库不含 `sentence_excluded` 表，因此引擎使用编译进 `msime-engine` 的后备词表；回归测试断言 `OffensiveWords::default().is_embedded()`、`is_offensive("傻逼")` 为真、豁免词“水乳交融”不误杀。不引入 `mild_slang` 的九键/14 键首屏规则（只做 26 键全拼，无该路径）。

## 4. 本轮改动清单（v0.9.233）

- 新增纯策略：`KeyPressAnimationPolicy.kt`、`SwipeSymbolPolicy.kt`、`CommaLongPressPolicy.kt` 及对应 JUnit（覆盖进度/缓动/颜色/阈值/密度换算/组字禁用/标点步进）。
- `KeyboardView.kt`：按下底色 + 140ms 涟漪脏区动画；字母上滑锁定原键并输出 `longSub`，预览气泡同步显示字符；逗号长按浮层、右滑选标点、松手上屏；补全 TalkBack 描述；`applyPrefs()` 同步新开关和系统动画缩放；清理按压状态时移除动画回调。
- `NativeInputView.kt`：`setState` 用 `preedit.isNotEmpty()` 同步组字态，供上滑符号抑制使用。
- `Prefs.kt` / `SettingsActivity.kt`：新增「按键按下动画（即时高亮 + 短涟漪）」「字母键上滑输入键顶符号/数字」两个默认开启开关及说明（说明折叠进「ⓘ 说明」体系）。
- 新增 Rust 回归 `rust/tests/keyboard_engine_modules_regression.rs`：真实词库/`.gram`/safetensors/粗口后备表一次锁定。
- 未改 `DICT_VERSION`（仍 2.4.33）、未改 `.so` 逻辑（本轮无 Rust 源码改动），未新增权限或依赖。