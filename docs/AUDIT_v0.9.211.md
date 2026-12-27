# v0.9.211 审查与发布记录

范围：整合本轮水杉主仓 `crates/engine` 迁移、宿主补偿收敛、纠错掩码统一、数字小键盘动作键修复，并对全仓库执行可自动化的门禁复检。

## 一、审查发现并修复

1. **`AutocorrectToggleV09161Test` 契约断言过期（单测失败）**
   - 纠错掩码统一后，`engine.rs` 不再在 `probe_auto_correction` 内重复写 `if !AUTOCORRECT_ENABLED...`，而是统一经 `configured_autocorrect_mask()` 生成掩码。
   - 更新的契约断言改为校验 `AUTOCORRECT_ENABLED` 默认真值、`request_autocorrect_mask_with_missing_extra(true, true, true, true)` 与 `rules_from_engine_mask(engine_mask)` 的存在，避免测试锁死旧代码排版。

2. **数字小键盘底行叠画「发送」动作键**
   - 根因：玻璃模式 `KeyboardView.onDraw()` 在静态玻璃层之外无条件补画全局 `actionKeys`，而数字页/符号页没有动作键槽位，动作键旧矩形残留并叠在退格键上。
   - 修复：新增 `KeyboardPagePolicy.showsActionKey(page)`，仅字母页绘制/刷新动作键；数字页与符号页不绘制也不局部刷新残留矩形；`KeyboardView.PAGE_*` 与策略常量共用，避免页面编号漂移；新增 `KeyboardPagePolicyTest`。

3. **宿主补偿与上游重叠收敛**
   - 删除 `is_full_dictionary_hit()` 对模糊词库整词的宿主额外前置判定。上游已由 `yield_stand_in_sentence_to_fuzzy_rows` / `lead_whole_fuzzy_before_completion` 覆盖整词优先。
   - 基于回归集逐项验证后，保留仍有明确回归保护的宿主补偿：长整句精确读法优先、重复尾字母字面句降动态层、混输模糊词库整词权重门控、纠错探针非模糊稳定优先。

4. **纠错规则位与引擎纠错掩码统一**
   - `RULE_TRANSPOSITION/NEIGHBOR/DELETION/INSERTION` 复用 `msime_engine::autocorrect_type` 位定义；删/插按语义反向映射并集中到 `rules_from_engine_mask()`。
   - 引擎选项与宿主纠错变体生成器共用 `configured_autocorrect_mask()` / `configured_fuzzy_rules()`；关闭模糊音后宿主也不再扩写模糊纠错变体。

5. **Rust 编译警告清理**
   - 删除 `rust/examples/mem_probe.rs` 中 `return;` 后的不可达语句，删除 `candidate_usage_frequency_regression.rs` 未使用的辅助函数，修正长整句阈值注释（≥5 字）。

## 二、验证结果

- Android JVM 单测：**286 项全部通过**。
- `./gradlew :app:lintRelease`：**No issues found**（0 error / 0 warning）。
- `bash scripts/verify-all.sh`：全部通过（零网络/零业务权限/JNI 对齐/SDK 37.2 API/内联建议/hintLocales/Seq2Seq/词典清单/依赖来源/原生库源码指纹/Rust 测试/JVM 自测 41 项）。
- Rust 测试：29 个测试目标共 **156 项**全部通过。
- Python 工具单测：49 项通过。
- 隐私体检：9 项通过（APK 零权限，原生库仅 arm64-v8a）。
- Release 签名：APK Signature Scheme v2 + v3 通过，证书 SHA-256 `bf1c8050bab3c76f13049ccd591efe1745fe901182dc8d79899956cacc5dd9d9`。

## 三、产物

- `libmilanime.so`：8,539,184 B，SHA-256 `b2d45b95fd227f461a6c374bdb57c4eacd59482b3fe36365980fa31d746b9f16`。
- Release APK（`com.milanime` 0.9.211 / versionCode 252）：42,200,717 B，SHA-256 `02a0e92ae11e83e5abd9bc8db4cbd4bb9b2f2143b71f21b804d108c9d3c91c20`。

## 四、未改动的已知事项

- 数字键盘小数点键仍按既有产品决定不新增（不重排 3 列底行几何）。
- vendor 引擎内部仍有上游保留的未使用函数编译警告，不修改供应商源码以避免增加后续合并冲突面。
