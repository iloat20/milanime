# v0.9.233 变更记录：触控、无障碍与词格/重排模块深挖落地

范围：接续 `docs/RESEARCH_MSIME_TOUCH_ENGINE_2026-12-29.md`，按「只做全拼 26 键」边界落实水杉 Android 0.11.0 触控/无障碍/引擎模块对比结论。`versionCode 274` / `versionName 0.9.233`，`DICT_VERSION` 保持 **2.4.33**；词库/整句/上下文/重排/神经权重资产未变；仍为 arm64-v8a 单 ABI、零业务权限、完全离线；release 签名证书沿用 `e99ca024…cc3ba7`。

## 本版落地（全部离线、零新增权限）

1. **所有键按下即时高亮 + 短涟漪动画**（`KeyPressAnimationPolicy.kt`、`KeyboardView.kt`、`Prefs.kt`、`SettingsActivity.kt`）
   - 修复 v0.9.130 之后静态玻璃/实色键帽按下没有通用视觉反馈（功能键、数字九宫格键此前几乎无按下态）的问题。
   - `ACTION_DOWN` 即叠圆角按压底色：浅色液态玻璃键轻压暗 `#26000000`，深色实色键轻提亮 `#2EFFFFFF`；多指各自按槽位独立高亮。
   - 按住前 140ms 从键心扩散短涟漪（先快后慢缓动，`rippleColor` 随进度淡出）；每帧仅失效被按下按键脏区（`invalidatePressedRippleAreas`），不整键盘重绘。
   - 遵循系统 `Settings.Global.ANIMATOR_DURATION_SCALE`：为 0 时自动只保留静态按压底色；设置页新增默认开启开关「按键按下动画（即时高亮 + 短涟漪）」，关闭同样退化为静态高亮。仍无声音、无震动。

2. **字母键上滑输入键顶符号/数字**（`SwipeSymbolPolicy.kt`、`KeyboardView.kt`、`NativeInputView.kt`、`Prefs.kt`）
   - 对齐水杉 `SwipeHintPolicy` 思路：26 键字母按住向上滑过 **14dp** 后锁定原键，抬手输出键顶提示字符（`q`→`1`、`a`→`-`、`z`→`@` 等）；预览气泡同步显示将输入的提示字符。
   - `NativeInputView.setState` 用 `preedit.isNotEmpty()` 同步组字态；组字中（候选栏可见）自动禁用上滑，避免选词时纵向漂移误触。长按字母仍按原逻辑输出提示字符。
   - 设置页新增默认开启开关「字母键上滑输入键顶符号/数字」；不滑出阈值时与普通点按完全一致。

3. **逗号长按常用标点浮层**（`CommaLongPressPolicy.kt`、`KeyboardView.kt`）
   - 长按中文逗号 450ms 后在逗号键上方弹出 6 项常用标点条：`。 ！ ？ 、 ； ：`，默认选中 `。`。
   - 按住手指向右每 **18dp** 切换一项，松手上屏当前选中项；不滑动直接松手仍输出 `。`，兼容原有长按逗号习惯；滑出/取消不误上屏其他键。
   - 浮层几何并入 `unionKeyArea`，滑动切换仅重绘逗号键与浮层区域。

4. **无障碍描述补齐**（`KeyboardView.kt`）
   - TalkBack 虚拟按键描述新增：空格（左右滑动移动光标 / 长按打开设置）、退格（按住连删 / 向左滑删除 / 上滑快速删除）、逗号（长按选择常用标点）、字母键（长按或上滑输入键顶字符）。
   - `ACTION_CLICK` / `ACTION_LONG_CLICK` / 焦点事件保持原样；长按无障碍仍直达默认项（字母提示字符、逗号 `。`、空格设置）。

5. **触摸/多指已有能力确认**
   - 最近键命中：`findKey()` 精确命中键帽，否则在 16dp `tapSlop` 内找最近矩形边；抬手仍在容差内时按初始按下键生效，键缝不死区。
   - 多指独立：10 槽位独立跟踪按下/移动/抬起、连删与快删定时器；本轮按压高亮与涟漪按槽位独立计算。
   - 既有空格左右滑移光标、退格按住连删 + 左滑删 + 上滑 8dp 快删（v0.9.232）保持不变。

6. **词格 / ngram / octagram / 神经重排核对与回归**（`rust/tests/keyboard_engine_modules_regression.rs`）
   - 新增真实资产回归测试（不新增运行时代码）：
     - 词格：`bangzhuwanchengyijianhaoshi` Top8 含「帮助完成一件好事」且保留替代读法；短输入 `pengyo` Top5 仍有「朋友」。
     - octagram：`GramDb::load(qwen14b-zh-hans.gram)` 成功，`query("今天","天气",false)` 高于 `non_collocation_penalty`（-6.0），生僻组合回退 -6.0。
     - 神经重排：`shared_sentence_model(sentence-model.safetensors)` 可加载；`msime-rerank.bin` 非空。
     - 粗口治理：`OffensiveWords::default()` 为内嵌后备表（词库无 `sentence_excluded` 表时生效），`is_offensive("傻逼")` 为真、豁免“水乳交融”不误杀。
   - 未改 vendor / `rust/src` 运行时代码；`libmilanime.so` 二进制与 SHA-256 未变（按源码指纹门禁重建 stamp 后仍为 8,533,168 B，`ea73672c…77cc`）。

## 测试与门禁

- `./gradlew :app:testDebugUnitTest`：**342 tests，0 failures，0 errors**（v0.9.232 为 331，新增 11：`KeyPressAnimationPolicyTest` 4、`SwipeSymbolPolicyTest` 4、`CommaLongPressPolicyTest` 3）
- Rust `cargo test --offline`：全部通过（含新增 `keyboard_engine_modules_regression` 1 项）
- `bash scripts/verify-all.sh`：退出码 0，全部 `[ OK ]`（零网络/零业务权限/无 ONNX/JNI 对齐/Backdrop/Insets/内联建议/hintLocales/Seq2Seq/词典清单/依赖来源/Qwen 管线/词库回归门禁/原生库指纹/Rust 单测/JVM 自测 41/Python 70）
- `bash scripts/check-release-signing.sh`：通过（证书 SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）
- `bash scripts/verify-rust-lib.sh`：`libmilanime.so` 8,533,168 B，SHA-256 `ea73672c256d8e10fab074c550ffef7a6a7e69e5c3b5eed03fa352abd5c577cc`
- `bash scripts/check-privacy.sh app/build/outputs/apk/release/app-release.apk`：9 项全部 OK（APK 未声明任何权限、原生库仅 arm64-v8a、无震动/音效/网络残留）
- `aapt2 dump badging`：`versionCode 274` / `versionName 0.9.233`

## Release APK

- 文件：`milanime-v0.9.233.apk`（交付目录 `../milanime-v0.9.233.apk`）
- 大小：**41,361,936 B**
- SHA-256：`18c113aeee540c26adb1dffe36ce252c004f3276b0b75e2466f0353b9850f587`（同目录 `.sha256`）
- 随 GitHub Release `v0.9.233` 上传 APK、`.sha256` 与本审计。

## 本轮未做 / 留待后续

- 水杉 26 键底行样式（逗号句号 / 长空格 / 表情键）、手势导航底栏（40dp）与 26 键双拼触点纠错：分别属于布局/底栏工程与非全拼方案，本轮有意不做，避免同时改键位几何与触摸状态机。
- 字母键按下 0.94 缩放回弹：Canvas 静态烘焙层无法单键改 View scale；为守住 120Hz 延迟改用只重绘按键脏区的按压底色 + 140ms 涟漪，不恢复 v0.9.130 已移除的逐帧气泡动画。
- 真机冒烟（当前环境无 Android 设备）、剪贴板条目文本编辑 UI、单手模式/顶部数字行、底部手势栏、标点锁、本地备份仍留待后续。