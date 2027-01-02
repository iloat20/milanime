# v0.9.284 审计：接入 P2 备选架构 PhonoP2C + phono-core（arm64-v8a 可选）

## 1. 范围与结论

- 将此前建议表中的 **P2 备选架构：PhonoP2C + phono-core** 作为**纯增量、可关闭**的端侧整句候选接入：连续中文全拼（3–32 个合法音节）在停键 180ms 后由单线程后台队列调用 PhonoP2C，结果作为本地专属候选插在现有引擎前 8 个候选之后。
- **不替换**现有 Rust 引擎 / TFLite Seq2Seq 纠错 / 整句重排；不改变 JNI 快照协议、不改变引擎 Top1/Top5/Top8 排序口径。
- 仅在 `arm64-v8a` 主 ABI 实际加载；`armeabi-v7a`、`x86_64` 或资产/库缺失时静默回退。默认开启，设置「联想与学习」提供 `PhonoP2C 整句候选（实验，仅 arm64）` 开关。
- 许可边界已披露：PhonoP2C 模型权重为 **CC BY-NC 4.0（仅限非商业使用）**，phono-core 代码 Apache-2.0；项目 GPLv3 与 NC 权重的分发兼容性由发布者自行确认，本版保留完整许可/notice 文本并在设置/README/关于许可中说明。官方 144 MB GPL-3.0-only 基础词典**未下载、未随包**（模型可无词典推理，仅缺基础词条召回）。

## 2. 产物与哈希

| 路径（不入 Git，随 repo-assets 分发） | 字节 | SHA-256 |
|---|---:|---|
| `app/src/main/assets/phono/`（beta01-rvq96-r3，18 个文件） | 49,534,625 | manifest `ed9ae818...0b` |
| `app/src/main/jniLibs/arm64-v8a/libphono_core.so`（phono-core 0.2.0 SDK） | 5,132,360 | `cf1f6eb685d498fa33c2105729b249ece621153b9784cd78fa016856a89c0454` |
| `app/src/main/jniLibs/arm64-v8a/libmilanime_phono.so`（本仓 C JNI 桥，NDK r30c 静态最小库） | 16,192 | `3b1e9c6a445f14fa0ea029d9fdbe9ac356facf67b989fd5f95b48d173970447d` |
| `app/src/main/jniLibs/arm64-v8a/libc++_shared.so`（NDK r30 平台库，`libphono_core.so` 的 NEEDED） | 9,485,032 | `7466ed097631a564ed6bff0b47768caa76bf03270d2047b5a65c03f497b824df` |

- 模型包 SHA-256（zip）：`112f638ff12c67ba345247c7762ac53ea2551c7a5a2f0f4694c4a39a0328baa6`；解包后逐文件校验 manifest SHA-256 通过；模型包 `manifest.json` format 3.0 / id `beta01-rvq96` / revision 3 / license `CC-BY-NC-4.0`。
- `libphono_core.so` Android ELF API note = 26，与本项目 `minSdk=26` 一致；仅 AArch64。
- 许可文件：`app/src/main/assets/licenses/PhonoP2C-CC-BY-NC-4.0.txt`、`PhonoP2C-NOTICE.md`；`THIRD_PARTY_NOTICES/phono-core/`（phono-core LICENSE 及 ExecuTorch/XNNPACK/Eigen 等随 SDK 许可文本）。
- 仓库资产包：`milanime-repo-assets-v0.9.284.tar.gz`（142,385,928 B，SHA-256 `127f921f0036614d7eb785b8e1cb2bbbafa959adea333ac4f2263fa8099184d0`），上传在 v0.9.283 Release；`scripts/fetch-repo-assets.sh`、`bootstrap-assets.sh`、Gradle `ensureRepoAssets` 已同步检查/恢复 Phono 模型与 3 个 arm64 库。`.apk-size-limit-mb` 80→132。

## 3. 接入设计

- `PhonoBridge.kt`（`object`）：懒加载 `libmilanime_phono.so`（仅 arm64 且首次后台调用时；`UnsatisfiedLinkError`/初始化失败记录一次错误并停用），传入与 phono-core 0.2.0 默认一致的 `engine_config` / `context_manager` JSON；绑定 `nativeInit/nativeGenerate/nativeInfo/nativeLastError/nativeDestroy`。
- `PhonoInstaller.kt`：首次使用时将 `assets/phono` 递归解包到 `filesDir/phono/beta01-rvq96-r3/`（phono-core 需要真实文件路径），校验 `manifest.json`、`pre_model.pte`、`post_model.pte`、`term_encoder.pte` 存在后写 `.installed` 标记；失败回退并清理半成品。
- `app/src/main/cpp/phono_jni.c`（+ `phono_api.h` 随源码跟踪）：全局 pthread mutex 串行化 engine/context manager/session；`nativeGenerate` 完成 JSON 转义 → `phono_engine_segment_pinyin` → 解析 `pinyin_ids` → `phono_tokenizer_encode_context` → `phono_context_manager_get_auto` → `phono_session_generate` → 返回最多 3 条 UTF-8 `decoded` 候选并正确释放结果/上下文数组；`nativeDestroy` 释放资源。
- `PhonoAssistController.kt`：主线程仅做校验、缓存命中与展示；输入停键 180ms 防抖后在 `EngineExecutor.newModelExecutor("milanime-phono")`（单线程、有界队列 16）推理；`requested` 单槽只保留最新请求，`inFlightKey` 防重复提交，LRU 16 缓存按「拼音 + 最近 48 字上文」；回来校验 `destroyed`、`inputSessionToken`、当前预编辑后才写缓存并 `refreshCandidateBar()`；服务销毁时在主线程不阻塞地排队 `PhonoBridge.destroy()`。
- **启用门控**：中文模式 + 非敏感输入框 + 设置开启 + arm64 + 连续全拼可完整切分为 **3–32 个合法音节**（复用 `PinyinSegmenter.segmentCount`）。含笔误（如 `zhonngguo`）、简拼（如 `bj`/`nh`）、超长串直接跳过，交回 Rust/TFLite 纠错，避免 PhonoP2C 无词典时的伪整句干扰生产候选。
- **合并策略**：`PhonoCandidateMerger.merge(engine, phono, maxPhono=3, maxWordChars=48, insertAfter=8)`——过滤空串/超长/与引擎重复，作为 `map=-1` + `localWordsByDisplay` 本地候选插入引擎前 8 个候选之后（引擎不足 8 个则追加在末尾）；引擎候选保持原顺序与原下标，**Top1/Top5/Top8 与评测口径不变**；点选走 `ImeActionController.selectCandidate` 现有本地候选路径直接上屏整句。
- 展示摘要把 Phono 缓存列表哈希并入 `extra`，结果异步返回后 `refreshCandidateBar()` 能触发候选栏重绘，同时复用既有 `SnapshotDigest` 去重。

## 4. 实测与评测（Linux x86_64 phono-core 0.2.0 SDK + 本仓 `phono_jni.c` 原样编译）

通过 Ubuntu 24.04 glibc/libstdc++ 运行资产（不改系统库）加载真实模型与 JNI 桥，成功跑通 `nativeInit` → `nativeGenerate` → `nativeDestroy`：

- 典型整句：`jintiantianqihenhao` → `今天天气很好`（6ms）；`woxiangqubeijing` → `我想去北京`（5ms）；`jintianwanshangwomenyiqiquchifanba` → `今天晚上我们一起去吃饭吧`（11ms）；`nihaoma` + 上文「你好」→ `你好吗`（4ms）；无基础词典，次选常为同音干扰（如 `泥嚎`、`中过`）。
- 错误/边界：`zhonngguo` → `真好哦你嗯过`（模型不纠错，故已加合法音节门控）；销毁后再调用返回空数组并记录 `engine not initialized`。
- 模型单独在 zh_eval 62 条上 top1 = 35/62 = 56.5%（top3 41/62 = 66.1%，平均 3.9ms/次），低于当前引擎基线 top1 = 42/62 = 67.7%；因此**不抢占引擎首位**，仅追加到前 8 候选之后。reviewed 62 条 top1 37/62，holdout 40 条 top1 21/40。
- 说明：以上为 Linux x86_64 宿主实测，**尚未在 Android arm64 真机/模拟器实机验证**；Android 侧耗时、首次解包耗时与内存需真机确认。JNI 桥与模型推理逻辑已在同一 C 代码上验证。

## 5. 构建与门禁

- `scripts/build-phono.sh`：使用项目 `ndkVersion` 的 clang 编译 arm64 `libmilanime_phono.so`，并自动补 `libc++_shared.so`；`scripts/verify-all.sh` 新增 Phono JNI 声明↔C 导出对齐与许可文件存在检查。
- `PhonoCandidateMergerTest`：覆盖「插在引擎前 8 个之后且映射/本地词正确」「引擎不足 8 个时追加末尾」「空/全重复返回 null」「最多 3 条与 48 字上限」。
- `app/build.gradle.kts`：versionCode 325 / versionName 0.9.284；未新增任何 Gradle/网络依赖；`.apk-size-limit-mb` 132；APK 预计约 111–120 MB（Phono 模型与库压缩进入 APK）。
- CI 自举：Phono 模型与库随 `milanime-repo-assets-v0.9.284.tar.gz` 在既有 v0.9.283 Release 下载，避免新 tag CI 时资产尚未上传的鸡生蛋问题。
