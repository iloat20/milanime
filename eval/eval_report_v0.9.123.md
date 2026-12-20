# v0.9.123 工程审查响应与发布验证

## 本轮落地

- release 独立签名配置（环境变量或本地 `keystore.properties`；当前证书 SHA-256 `e99ca024...`，与 v0.9.122 一致可覆盖安装；keystore 已备份出 Git）。
- CI workflow：`testDebugUnitTest + assembleRelease`、隐私 9 项、80 MB 体积门禁；不执行 `assembleDebug`。
- 补齐 GPL-3.0 `LICENSE`、第三方许可索引、审查逐项响应与真机验收矩阵。
- 两个原生 `.so` 纳入 Git，GitHub 源码 checkout 可直接组装 release APK；`llama.cpp-PREBUILT.md` 写明可重建/不可重建边界。
- `SensitiveInputPolicy` + 2 项隐私回归测试；`composeInput` 更名 `inputView`；新增发布契约测试 3 项。

## 验证

- JUnit：**322 tests / 0 failures / 0 errors / 0 skipped**。
- `assembleRelease` 成功；versionCode 164 / versionName 0.9.123；APK 37,521,538 B；SHA-256 `8f8436e473fb314b71dba330db47f9c5a522ea4ba07a5465fd7cee8d7cb9be2f`。
- `zipalign -c 4`、v2/v3 签名验证通过；证书仍为既有 `e99ca024...`。
- `check-privacy.sh` 9 项全部 OK；仅 arm64-v8a；零权限。
- 真机 / CI 远端执行：真机仍无 adb 设备（BLOCKED）；GitHub Actions 将在下一次 push 实际运行。
