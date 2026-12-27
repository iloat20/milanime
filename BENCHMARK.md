# 米兰键盘（milanime）端侧性能测试记录（2026-12-17）

> **历史归档说明（v0.9.218 标注）**：本文记录的是当时版本（2026-12-17 / 约 v0.9.37 之前）的实测与设计状态，其中提到的 ONNX Runtime、英文校对/英文滑行、`pushSequenceSnapshot`、个人短语表等均已在后续版本移除或替换；当前性能门禁请以 `scripts/bench-host.sh`、`scripts/perf-regression.sh`、`scripts/verify-all.sh` 与最新 `README.md` 为准。

环境：Linux x86_64 云主机，Rust release 构建（`opt-level="z"`, LTO），Python ONNX Runtime CPU；用于验证算法与资源量级，真机 arm64 仍需抽样复测。

## 1. 整句拼音逐键延迟与常驻内存

复现命令：`./scripts/bench-host.sh`（输入 `jintiantianqizhenhaowomenyiqichukuaiba`，200 轮共 7600 键，已加载新打包的 bigram/trigram 与合并词库）。

| 指标 | 实测值 |
|---|---|
| 单键平均延迟 | 215.3 µs |
| 单键 P50 | 214 µs |
| 单键 P95 | 273 µs |
| 单键最大 | 760 µs |
| 200 轮总耗时 | 1.67 s |
| 进程峰值常驻内存（RSS） | 11.8 MB |

说明：远低于 10 ms 级视觉流畅阈值；内存为 mmap/按需加载词典后的 host 进程 RSS，Android 上还需计入数据库页缓存与 ONNX Runtime 常驻体积（APK 内 `libonnxruntime.so` 约 17.6 MB）。

## 2. 端侧 ONNX 神经校对推理延迟

模型：`assets/models/english_proofreader.onnx`（1,051 字节，10→16→1 MLP，opset 17，单线程 CPU）。
2000 次推理实测：平均 **0.026 ms**、P50 **0.022 ms**、P95 **0.033 ms**。

## 3. 效果抽查

- 词库 SQLite `integrity_check = ok`，拼音词条 581,359 条。
- ONNX 校对排序（本地词表候选 + 模型打分）：
  - `teh` → `the`（0.976）
  - `recieve` → `receive`（0.998）
  - `helo` → `hello`（0.994）
  - `wrold` → `world`（0.997）
  - `speling` → `spelling`（0.998）
- 训练脚本 `scripts/train_proofreader_onnx.py` 在本地合成错拼集上 40 轮训练准确率 95.54%，样本全部来自项目自带词频表与合成键盘错键规则，不依赖任何联网语料。

## v0.9.32 输入体验优化补充
- `CandidateRanker.rerank`（编译后 Kotlin 类，host JVM）：2 万次平均 **3.39 µs/次**（含中英混输补全、上下文重排）。
- 候选重排验证：`wo'yao'meeting→我要meeting`、`meeting→meeting`、`ai→AI`、`zhong'guo'o→中国`、`ni'hao` 保持原序，全部通过。
- 实色键盘 `KeyboardView` 增加静态底图 `baseLayer`：按键帧从逐键重绘全部键帽降为 1 次底图 blit + 当前按下键 + 预览；尺寸/页/Shift/Caps/动作键/配色变化时重烘焙。

## v0.9.33 丝滑打字优化补充
- 候选栏每键文本测量从最多 30 个降为最多 8 个（仅可见槽位）。
- 折叠态候选槽位在不改变槽位数/宽度/箭头状态时复用，逐键输入不再每键分配一组 Slot/RectF。
- 中文滑行输入由「每个轨迹字母渲染一次候选」改为「整串喂引擎，抬手只渲染一次最终候选」。
- 按键预览增加 80ms 三次缓出浮现动画；连删间隔由固定 55ms 改为 52→26ms 渐进加速。

## v0.9.34 持续丝滑补充
- 本地词对持久化改为 1.2s 防抖合并写入，并在输入结束/窗口隐藏/销毁/切换输入框重载前强制 flush，避免每词重建 600 条集合造成主线程 GC 抖动。
- `LocalPredictor.predict()` 增加按上下文词+limit 的缓存；`CandidateRanker` 支持复用已计算的 `Plan`，避免每键重复规划。
- 候选栏在空闲↔候选、组字↔联想等状态切换时增加 120ms、4dp 三次缓出归位动效；逐键输入不触发。

## v0.9.35 继续优化补充
- 液态玻璃键盘由「普通键烘焙 + 每帧重画 Shift/动作/中英动态键」升级为「全部键按状态签名整层烘焙」：按键帧仅为 1 次底图拷贝 + 1 次按下键半透明反馈绘制。
- 候选栏垂直居中偏移按字号缓存，首选高亮块复用已测量宽度，减少每帧 `Paint.descent/ascent/measureText` 调用。


## v0.9.36 工程打磨补充
- host 整句基准复跑（同一 `jintiantianqizhenhaowomenyiqichukuaiba` 200 轮 / 7600 键）：avg **207.5 µs**、P50 204 µs、P95 **267 µs**、max 2239 µs、总耗时 1.585 s；进程峰值 RSS 41.3 MB（本次进程初始词典映射更大，延迟量级稳定在 0.2 ms 级）。
- `NeuralProofreader.suggest()`：编辑距离改为复用 2×20 IntArray 的有界 DP（长度剪枝 + 行最小值提前退出），候选特征复用已算 dist，避免每个词 2 次 IntArray 分配与重复 DP；单元测试验证特征语义不变。
- `SwipeDecoder.decode()`：按真实 QWERTY 三行布局计算邻键；LCS 复用行缓冲；Top-8 有序数组替代全量排序；词表加载时小写去重。
- `ImeService`：引擎 init 完成后在 `initWorker` 后台预热 `NeuralProofreader`（SQLite 词表 + ONNX 会话）与 `SwipeDecoder`（12000 词表），消除首次英文空格/滑行主线程卡顿。
- `CandidateRanker`：`zhong'guoo` 等带分隔符重复尾字母按去重后的音节数匹配汉字长度（修复 `totalForTypo - 1` 导致永远匹配不到 2 字词）；JVM 自测 32 项断言全部通过。
- `PreferenceRules.normalizeCandMax`：修复手选 6 被强制成 8、5 被改成 6 的档位错误；默认 8，4~8 原样保留，越界回退 8。
- 隐私体检 9/9；Rust `cargo test` 3/3；release 构建无 Kotlin 编译告警（文件选择回调迁移至 Activity Result API）。


## v0.9.37 去 ONNX Runtime 与后台准备补充
- APK：68,003,808 → 49,544,568 字节（-18,459,240，约 -27.1%）；解压后原生库仅 `libmilanime.so`（历史版本库名；7,457,576 字节）与 `libandroidx.graphics.path.so`（10,096 字节），`libonnxruntime*.so` 已消失。
- 校对推理：10→16→1 MLP 改为纯 Kotlin Float/Double 计算，无 JNI/原生 session 初始化开销；5 组参考输入与 ONNX Runtime 输出误差 < 1e-5。
- 主线程冷路径：词典安装/校验与 `NativeBridge.prepare`（代次复制、日志回放、索引）全部移至后台线程；主线程只做 Session 创建。滑行输入一次 JNI `pushSequenceSnapshot` + 一次快照渲染。
- 候选召回：取消音节数硬过滤，仅按用户隐藏词过滤并保留 display→engine 映射；`nihao` 恢复「你好像/你好好/你好多」等长候选。


## v0.9.38 W2 体验与无障碍补充
- host 整句输入（7600 键 / 200 轮）复测：avg 241.2 µs / P50 238 µs / P95 300 µs / max 493 µs，峰值 RSS 51.2 MB；仍远低于 10 ms 视觉流畅阈值。
- 候选质量：完整拼音输入时纯英文混输候选稳定移至末尾；英文混输最小前缀 3 字母（`meeting` / `wifi` / `PDF` 保留，`ni` / `shi` / `de` 不再被英文词挤占第 2 位）。
- 无障碍：`KeyboardView` 与 `CandidateBar` 暴露 `AccessibilityNodeProvider` 虚拟节点，支持 TalkBack 逐键朗读与点击/长按。


## v0.9.39 原生 Backdrop 补充
- 编译 SDK 升级至 Android 17 QPR2（SDK 37.2）；展开候选栏网格使用 `View.setBackdropRenderEffect`（模糊 + 饱和度链）实时处理同窗下方键盘内容，折叠/收起即清除 effect。
- APK 体积保持 49,544,568 字节（无新增依赖、纯平台 API），隐私体检 9/9；host 输入引擎指标不受影响（沿用 v0.9.38：avg 241.2 µs / P95 300 µs）。
- 注意：Backdrop 渲染为 GPU 合成操作，仅在展开候选网格时启用；折叠态不挂 effect，不增加日常打字开销。


## v0.9.40 W3 逐键热路径零分配补充
- `CandidateFilter` / `CandidateRanker` 增加无分配快速返回：普通中文逐键刷新不再每键分配候选列表、映射数组、ArrayList/HashSet（仅在隐藏词命中、英文后移、尾词/纠错/搭配/去重重排时才分配）。
- JVM 自测 48 项通过（新增 filter 原列表引用复用断言；自测同时覆盖去重回归）。
- APK 49,544,568 字节，隐私体检 9/9；展开候选的 Backdrop effect 仍只在展开态挂载。


## v0.9.48 本地神经整句重排补充
- 接入 chinese-ime-lm **pinyin-ime-reranker-4M**（4,486,280 字节 int8 safetensors，Apache-2.0，模型内嵌语料署名）：仅在引擎组出多条整句读法时按上文重排，模型缺失/开关关闭自动回退 n-gram。
- host 整句基准（`jintiantianqizhenhaowomenyiqichukuaiba` 200 轮 / 7600 键，启用模型）：avg **239.6 µs** / P50 236 µs / P95 **294 µs** / max 532 µs，峰值 RSS 58.1 MB；同机无模型对照 avg 247.3 µs / P95 349 µs / RSS 51.1 MB（延迟在测量噪声内，模型常驻约 7 MB）。
- 神经重排开关切换（重建会话）约 11 ms；开关关闭后仍保留个人短语表。
- APK：53,557,743 字节（含 4.5 MB 模型与许可证）；隐私体检 9/9。
