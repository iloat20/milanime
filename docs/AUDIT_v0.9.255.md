# v0.9.255 结构化评估遗留项：ImeService 拆分与多 ABI

## 1. 拆分 ImeService：剪贴板子系统（P2-3）

- 新增 `ImeClipboardController.kt`，把原 `ImeService` 中的剪贴板字段与 10 个方法（历史加载、采集、存储同步、面板懒创建/开关/刷新、系统剪贴板监听注册/注销、上屏）整体移出；`ImeService` 3262 → 3108 行，只保留 `captureClipboard/syncClipboardFromStore/toggleClipboard/closeClipboard/syncClipboardListener/unregisterClipboardListener` 等薄委托与 `commitClipboardText` 上屏衔接。
- 通过 `ImeClipboardController.Host` 接口回连服务（输入视图、可见态、敏感框态、深色态、销毁态、辅助态清理、空闲助手刷新、毛玻璃刷新、剪贴板上屏、日志），控制器不反向持有 `ImeService` 具体类型，面板/历史状态收敛在一处。
- 行为与隐私边界保持不变：默认关闭；仅 `ClipboardCapturePolicy.shouldCapture` 允许时采集；验证码/密钥内容过滤；历史已加载前不采集；离开输入框/窗口隐藏/销毁立即注销 `OnPrimaryClipChangedListener`；`onCreateInputView` 重建视图时仅重置面板引用与打开态。
- `LifecycleCleanupSourceTest` 更新为检查控制器内的注册/注销配对与 `removePrimaryClipChangedListener`，继续锁定销毁清理约束。

## 2. 多 ABI（P3-1）

- `app/build.gradle.kts` 的 `abiFilters` 由仅 `arm64-v8a` 扩为 `arm64-v8a` / `armeabi-v7a` / `x86_64`；`build-rust.sh` 逐 ABI 调用 `cargo ndk -P minSdk(26)` 并写各自 `.rust-stamp`。
- 预编译库与指纹：
  - `arm64-v8a/libmilanime.so`：8,614,064 B（SHA-256 `e1c5f95c…`，与 v0.9.254 相同）
  - `armeabi-v7a/libmilanime.so`：6,297,564 B（SHA-256 `82bf3fa2…`）
  - `x86_64/libmilanime.so`：9,711,856 B（SHA-256 `e52706c8…`）
- `verify-rust-lib.sh` / `verify-rust-lib.py` 校验全部三个 ABI 的源码指纹、二进制哈希与大小；`tools/check_dependency_provenance.py` 对三份 ELF 校验 Android API note == minSdk 26；`check-privacy.sh` 改为白名单校验（只允许上述三个 ABI 且必须包含 `arm64-v8a`）。
- 未改 Rust/vendor 源码，JNI 协议不变。

## 未做项

- P1-1 Robolectric/插桩真机矩阵、P1-3 词典直接 mmap APK 资产、P2-3 其余 `ImeService` 子系统与 vendor 裁剪、P2-5 仓库历史瘦身。

## 验证与交付

- Rust：`cargo test --offline` 全量通过；`scripts/build-rust.sh` 生成三 ABI `libmilanime.so` 并通过源码指纹校验；`tools/check_dependency_provenance.py` 三份 ELF API note 均为 26。
- Android：`./gradlew testDebugUnitTest assembleRelease` 通过（新增 `MultiAbiPackagingContractTest`、`ImeClipboardDelegationSourceTest`，更新 `LifecycleCleanupSourceTest`）；`scripts/verify-all.sh` 全部 OK；`check-release-signing.sh`、`check-privacy.sh` 9 项（白名单 ABI 且包含 arm64-v8a）、aapt2 badging（`com.milanime` versionCode 296 / versionName 0.9.255）通过。
- APK：52,781,242 B，包含 `arm64-v8a` / `armeabi-v7a` / `x86_64` 三套 `libmilanime.so` 与对应 `libtensorflowlite_jni.so`。
