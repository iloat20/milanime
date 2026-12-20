# 工程审查逐项响应（v0.9.123）

对照用户提供的审查清单，以当前仓库与 GitHub 跟踪状态核实后的结论：

| 审查项 | 核实结论 | 本轮处理 |
|---|---|---|
| P0-1 release 用 debug 签名 | 属实：证书为每机可变的 debug 证书，且无独立配置 | 已改为独立 `release` signingConfig；密钥沿用既有证书避免覆盖安装失败；keystore 备份在仓库外 `signing/`，仓库只保留读取逻辑与 `check-release-signing.sh` |
| P0-2 原生层不可复现/源码缺失 | 部分属实：Rust 引擎源码完整存在（`rust/src`）且有 `scripts/build-rust.sh`；`libmilanime_llm.so` 的 C++ 源码在 v0.9.102 按历史要求删除，且 `.gitignore` 忽略了 jniLibs，导致 GitHub 源码树缺 `.so` | 已把两个预编译 `.so` 纳入 Git 跟踪，GitHub checkout 可直接组装 APK；`PREBUILT.md` 补齐入库 SHA-256、构建链与“LLM 源码不可重建”限制，不虚构上游 commit |
| P0-3 上帝类/发送键时序无测试 | 部分不属实：`ActionKeyCommitPolicy.Sink` 与 `ActionSendTimingTest` 已覆盖“先 commit 原文、延迟后 editorAction、最后 reset”；KeyboardView 旧死代码已清 | 已完成 `composeInput → inputView` 机械重命名；暂不冒险在无真机下拆 136 KB `ImeService`，后续以 CI 兜底再分批抽协调器 |
| P0-4 无 CI | 属实 | 新增 `.github/workflows/ci.yml`，push/PR 跑单测、**仅 release APK**、隐私检查、80 MB 体积门禁；不构建 debug APK |
| P1-5 idx 未 mmap / aapt 压缩 | 部分不属实：引擎对已安装到 `filesDir/dict` 的 `.idx` 做只读 mmap；asset 压缩只影响首次安装拷贝与 APK 大小，不影响每次冷启动 | 本轮不改 `noCompress`（避免 APK 从约 36 MB 膨胀到约 75 MB）；继续保留安装期一次性原子拷贝与幂等标记 |
| P1-6 TFLite 2.16.1 → LiteRT | 属实（依赖已停止演进） | 已知项；需联网拉新坐标并做真机推理回归，本轮离线构建不冒险更换，留作后续单独任务 |
| P1-7 useLegacyPackaging | 属实（体积与安装解压权衡） | 保留现状：离线零权限输入法优先下载体积，且无真机无法实测首载提升；后续有真机数据再评估 |
| P1-8 仅 arm64 | 属实 | 与项目单 ABI 约束一致；不引入 debug x86_64（用户偏好仅 release） |
| P1-9 版本矩阵 / NO_PERSONALIZED_LEARNING | 后者已实现：`ImeService.isSensitiveInput` 已覆盖密码类 variation 与 `IME_FLAG_NO_PERSONALIZED_LEARNING`，所有学习/上下文/联想路径受 `privateInput` 守卫 | 抽取纯 Kotlin `SensitiveInputPolicy` + `SensitiveInputPolicyTest` 2 项作为回归契约；`docs/DEVICE_MATRIX.md` 列出待真机逐项验收的 API 26/30/33/35/37 清单 |
| P2-10 缺 LICENSE / GPL 词典 | 属实 | 新增根目录 GPL-3.0 `LICENSE`、`THIRD_PARTY_NOTICES/README.md`；若未来闭源上架，必须先替换 GPL/CC-BY-SA 数据 |
| P2-11/12 测试版本命名 / 大测试文件 | 属实但低风险 | 存量测试保留避免大面积改类名破坏基线；后续新增测试采用行为命名，不再带版本号 |
| P2-13 根目录文档搬家 | 属实但会打断大量 cross-reference | 暂不搬；新增响应与验收文档统一放 `docs/` |
| P3 Baseline Profile / Perfetto / Trace | 有价值 | `scripts/perf-baseline.sh` 已采集 Perfetto；Baseline Profile 需引入 androidx 依赖，待单独评估；真机数据仍 BLOCKED |

## 验证口径

- 每次提交/GitHub PR 由 CI 自动执行单测与 release APK 组装；本地发布仍坚持只构建 release APK。
- 真机冒烟矩阵见 `docs/DEVICE_MATRIX.md`，没有设备时如实标记未执行，不伪造数据。
