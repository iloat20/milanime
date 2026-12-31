# v0.9.266：APK 体积 / ImeService 拆分 / APK 资产映射加固 / 仓库瘦身

## 1. APK 体积（76 MB → ≤70 MB）
- `app/build.gradle.kts` 的 `noCompress` 不再按扩展名匹配，改为精确文件：
  `qj / safetensors / msime-bigram.bin / msime-trigram.bin / msime-rerank.bin`。
- `msime-nextword.bin`（11.4 MB→4.5 MB）、`msime-contextlm.bin`（0.9 MB→0.37 MB）与
  `qwen14b-zh-hans.gram`（11.9 MB→9.84 MB）改为首次安装落盘、Rust 通过文件 mmap 读取；
  仍保留 5 个直连 APK 资产。gram 回到文件落盘同时恢复了 `gram_path.is_file()` 的 octagram 模型加载。
- `DictInstaller.APK_BACKED_NAMES` 由 8 项降为 5 项；`FILE_BACKED_FINGERPRINTS` 自动包含 nextword/contextlm/gram 并随 `msime-pinyin.db` 落盘。
- APK 78,774,638 B（76 MB）→ 69,219,330 B（69.2 MB / 66.0 MiB）；磁盘占用增加约 24 MB，仍远低于旧版 60 MB 解压布局。

## 2. ImeService 拆分（1731 → 1198 行）
- 新增 `ImePrefsController`：学习/联想/模糊音/自动纠错/神经重排开关同步、引擎首次初始快照与旧会话回包丢弃。
- 新增 `ImeInputSessionController`：`onStartInput/onFinishInput/onStartInputView`、选区回声与组字取消、自动大写、
  发送键可用态 16ms 合并、输入框类型切换、光标方向键。
- 新增 `ImeInputViewController`：`onCreateInputView`、首帧 700ms 尺寸守门/安全键盘兜底、窗口底部 WRAP_CONTENT 纠正、内联填充建议。
- 新增 `ImeLifecycleController`：`onTrimMemory`、学习重置串行队列、隐藏键盘/打开设置/剪贴板上屏、FrameMetrics 采集、`onDestroy` 收尾。
- 服务端保留同名薄委托与现有 Host 接线；更新 6 个源码契约测试。

## 3. APK 资产直连 mmap 加固（P1-3）
- Rust `paths.rs`：`APK_ASSETS` 从 `OnceLock` 改为 `RwLock<Option<HashMap<...>>>`，支持重复登记替换（目录/代次/测试切换）；
  清单限制 64 KiB、要求严格 4 字段、APK 为绝对路径且为普通文件、`offset + len` 不溢出且不越界；映射时读锁下克隆再释放。
- Kotlin `DictInstaller.verifyApkMap`：清单拒绝符号链接，检查 APK 存在/可读及长度覆盖 `offset+length`。
- 测试：`rust/tests/apk_asset_map.rs` 两个用例覆盖切片映射、本地文件优先、重复登记替换、缺失清单清空与坏条目拒绝；
  `DictApkMmapContractTest` 更新为 6 项直连资产断言与精确 `noCompress` 断言。

## 4. 仓库瘦身（.git 97 MB → 8.6 MB）
- 66 个大文件（约 146 MiB：词典/模型、三 ABI 预编译 `.so`+stamp、`tools/lexicon` 大源数据/基准）从全部 Git 历史移除，
  工作区保留并由 `.gitignore` 忽略；许可证与 `dict_manifest.json` 仍入库。
- 资产包 `milanime-repo-assets-v0.9.266.tar.gz`（89 MB，SHA-256 `4c3340...51cf`）上传到 Release；
  新克隆执行 `./scripts/fetch-repo-assets.sh`（支持 `MILANIME_REPO_ASSETS_ARCHIVE` 离线包）校验后解压恢复。
- 历史经 `git filter-branch --index-filter` 重写并 `reflog expire`/`gc --prune=now --aggressive` 压缩；
  pack 96.65 MiB → 8.26 MiB（.git 8.6 MB，8589 objects，332 commits），`git fsck --full` 通过，tag 与 main 同步重写。
