# milanime v0.9.104 硬分层性能复核与精简报告

- 版本：v0.9.104（versionCode 145），包名 `com.milanime`
- 日期：2026-12-20
- 目标：逐项核对 v0.9.103 硬分层的性能疑点，做可验证的精简；保持硬分层纪律与评测行为不变。

## 1. 分层规则与复杂度确认

固定 4 桶，顺序不可变：

1. 精确 / 简拼 / 行内上下文建议（来源 0/1/8）
2. 模糊音 / 补全（来源 2/7）
3. 纠错（来源 3）
4. 辅助：混输/联想/动态/前缀（来源 4/5/6/9）

`enforce_snapshot_layers` 不是比较排序，而是 **O(n) 稳定计数分桶**：

- 两遍计数/回填固定 4 桶下标数组 `[usize; 4]` + `order/dest: [usize; 96]`，全部在栈上，无堆分配、无 `sort_by`；
- 仅当顺序确实变化时，才对候选与 sources 各自做一次原地置换（`String` 只交换句柄缓冲）；
- 微基准（release，单线程）：40 候选平均 **143.9 ns/次**，96 候选平均 **305.5 ns/次**；即使一帧内调用 4 次也小于 1µs，远不足以解释几百微秒的 p99。

## 2. 三个性能疑点的核对结果

### 2.1 四阶段各分层一次 → 实际调用少于 4 次，且已删冗余收尾

代码逐处核对后的真实调用：

| 阶段 | 是否调用分层 | 条件 |
|---|---|---|
| `snapshot_of_into`（候选收集 96 → 分层 → 截 40） | 1 次；单字母展开后再刷新会再 1 次 | 每次按键快照必走 |
| `rerank_snapshot_buf` | 最多 1 次 | 仅神经重排签名变化且实际执行 rerank 时 |
| `sentence_keyboard_rerank_buf` | 仅前移发生时 1 次 | 句模型把候选前移后恢复桶序；无前移不调用 |
| `apply_usage_order` 之后 | 原实现固定再 1 次，**已删除** | 该函数比较器先按桶号排序；返回后桶序已单调，收尾那次完全冗余 |

同时优化 `apply_usage_order`：原先比较器里对两个候选反复做字符串哈希查找 `counts.get`，现在进入排序前先按 40 个候选各查一次并存入 `[u32; 40]`，比较器只读数组。

### 2.2 96 收集上限与早期终止

- vendor 查询本身已有上限 `HOT_RESULT_LIMIT = 96`；宿主 `snapshot_of_into` 循环最多接收 96 个去重后候选，再硬分层截到 40；
- 原循环没有基于“已收集足够高优先级候选”的早停。本次在两条快照路径加入安全早停：`layer0_count >= 40` 立即停止扫描。理由：最高桶已有 40 个候选时，后续任何候选无论属于哪个桶，稳定分层后都只能排在第 41 位及以后，必然被 40 上限截掉，结果严格等价；
- 单字母展开仍是 `expand_initial_candidates_limited(80)`（40 展示 + 去重/过滤余量），但候选收集循环在最高桶满 40 后立即结束，不再把后续 40 行继续 classify/去重；
- 没有盲目把池上限降到 48/32：来源探测显示 `nihao`/长句/部分纠错输入的高优先级桶候选需要跨过前面大量前缀/辅助行；`a`、`s`、`hll` 等单字母/简拼输出 40 个中最高桶占满 40，而长句输出中 27–39 个为第 4 桶前缀候选，若将总池砍到 32/48 可能让后面的精确/纠错候选取不到，破坏无回归前提。

复测单字母 `a` 与 `s`（固定 CPU 0、500 轮、交替多轮）：

- `snapshot` 阶段 p50 均为 3–4µs（优化前 6–7µs），p99 8–10µs；
- 最终三轮中位数：`a` p50 160µs / p99 237µs；`s` p50 144µs / p99 180µs；
- 同一输入在不同轮次里 `engine_char` p50 可从约 106µs 波动到 185–334µs（2 核虚拟机调度/频率噪声），当前主机未稳定复现“s 比 a 慢 2 倍”；snapshot 侧无固定字母差异，单字母展开与 vendor 字符查询是主要成本，分层不在其中。

### 2.3 40 个候选跨 JNI

- 当前不是 JSON：JNI 直接新建 `Array<String>` 扁平数组，长度为 `4 + 候选数` = 44；
  - 4 个元数据：composing、preedit、prediction、sources 数字串（每个候选 1 位 `'0'..'9'`）；
  - 后 40 个为干净词面 `JString`，Kotlin 不再对每个候选做 `substring(2)`；
- 40 个全部每键传递。产品展开候选网格是 5 列 × 8 行，需要一次拿满 40 个；改成 16 个 + 翻页会改变 JNI 协议与 UI 数据流，且当前无真机可测 JNI 往返收益，本次不做未经真机验证的协议改造；
- `host_bench` 不含 JNI 与 Kotlin 解析，因此 JNI 成本只能等真机 Perfetto/FrameTimeline 验证；目前已把可测的 Rust 快照阶段压到长句 p99 约 41µs。

## 3. 优化前后基准（固定 CPU 0，三轮中位数）

| 输入 | 总 p50 | 总 p99 | engine_char p50 | snapshot p50 / p99 | rerank p50 |
|---|---:|---:|---:|---:|---:|
| `a` | 160µs | 237µs | 130µs | 3 / 10µs | 25µs |
| `s` | 144µs | 180µs | 114µs | 4 / 8µs | 25µs |
| `nihao` | 196µs | 363µs | 127µs | 15 / 24µs | 54µs |
| `qingniyihuierdaoanzhuoshangzhaodao`（34 字符长句） | 281µs | 460µs | 206µs | 16 / 41µs | 62µs |

- 长句总 p99 在不同轮次约 397–716µs，同输入 max 常见 11–14ms 单点（2 核共享主机调度尖峰）；snapshot p50 稳定 16µs、p99 中位 41µs，不是长句尾延迟主因；
- 单字母 snapshot p50 从优化前 6–7µs 降到 3–4µs，主要来自最高桶满 40 后的安全早停；
- 移除冗余收尾分层与预算累计次数是确定性 CPU 节省，但相对 engine_char 的波动很小，因此如实报告：**总 p99 没有出现可稳定复现的大幅下降，瓶颈在 vendor 组字/查询阶段与主机调度噪声，而非硬分层**。

## 4. 回归验证

| 项目 | 结果 |
|---|---|
| Rust 全量测试 | 23 passed，0 failed |
| Kotlin 全量单测 | 53 个测试类、311 tests，0 failed / 0 errors / 0 skipped |
| 三套评测快照重生成对比 | 仅 `sj` 行时钟类行内候选随时间变化（12:25→13:42），其余全部逐字节一致；硬分层行为无回归 |
| 干净输入误改率门禁 | 145 条，`mis_corrections=0`，`mis_rate=0.0000%` ≤ 0.1%，PASS |
| 隐私体检 | 9 项全 OK，零权限、仅 arm64-v8a、无网络/音视频残留 |
| APK 对齐与签名 | `zipalign -c 4` OK；debug 证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7` |
| 真机 Perfetto/FrameTimeline | **BLOCKED**：当前无 Android 真机/模拟器，JNI 与 Kotlin 端到端 16ms 预算未伪造数据 |

## 5. 改动文件

- `rust/src/engine.rs`：
  - 删除 `refresh_snapshot` 与 `push_key_snapshot_with` 末尾冗余的 `enforce_snapshot_layers`；
  - `apply_usage_order` 预取 `[u32; 40]` 累计次数，避免比较器内字符串哈希查找；
  - 两条 `snapshot_of_into` 路径在最高桶已收集 40 个候选时安全早停；
- `rust/examples/host_bench.rs`：增加 snapshot p95/p99 输出；
- `app/build.gradle.kts`：versionCode 145 / versionName 0.9.104；
- `README.md`：补充 v0.9.104 性能复核记录。

## 6. v0.9.104 产物

- Release APK：`Milanime-v0.9.104.apk`，77,747,662 B，SHA-256 `7d57c73a6550589a355d3120de1dbe4db0c2ea4734cb5c1a0256f62cb498427b`
- Debug APK：`Milanime-v0.9.104-debug.apk`，81,253,092 B，SHA-256 `d49434429cc3d3e4518151228a5480e5016cc5d50f20ddd20a904931e9e54958`
- `libmilanime.so`（jniLibs）：SHA-256 `2b66a0807bef1f148fd698a3c45ef56ff2f98bb53cf6bafc9725eaa7313b900d`；APK 内 strip 后 7,732,928 B，SHA-256 `9692bc8cf62078ac792210213f2a1f3d1ec25cb56d95546778358838a330cc3f`
- `libmilanime_llm.so`：SHA-256 `228253e5352acf07332117ec71088359b06de1ef6d5b7b096537b4f4c6499a09`（与历史一致）
- `libtensorflowlite_jni.so`：SHA-256 `ac03d4398fef782eb004438bdf56f3e2cc240d99f00c17e0f6d6910f01e4ab63`（与历史一致）

## 7. 建议的下一步

1. 真机用 `scripts/perf-baseline.sh` 采 FrameTimeline，同时包一层 JNI 往返日志，确认 40 个 `JString` 的实际成本；若确为瓶颈，再设计“首屏 16 + 按需取下一页”的原生接口与 Kotlin 缓存，而不是先改协议。
2. 长句瓶颈已在 `engine_char`（vendor 查询/组字）；下一步应在 vendor 内部继续拆 `refresh/dict/mixed/quick` 的 p99 长句分布，而不是继续微调分层。
3. `s`/`a` 差异需在真机固定大核/性能模式复测；主机共享 2 核噪声过大，不宜据此改词典路径。