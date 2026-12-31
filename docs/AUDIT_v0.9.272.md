# v0.9.272：混合前导声母输入（s'chen）常用模糊整词被低频简拼词压后

## 现象
输入 `s'chen`（声母 s + 完整音节 chen）展开候选：前 15 个是简拼词 深沉/时辰/沙尘/使臣/生辰/侍臣/时臣/死沉/水陈/寿辰/三辰/邵辰/司晨/升沉/神尘，
常用整词 生成/俗称/声称/上层/商城/三层/深层/速成/说成/射程… 排在 16 位之后。用户反馈「常用字在后面」。

## 根因
1. `s'chen` 是「前导声母 + 完整音节」混合输入，`InputShape.complete = false`；简拼读法（shen'chen 等）无模糊标记归 `CAND_SOURCE_JIANPIN`，
   模糊读法（生成 sheng'cheng、速成 su'cheng、上层 shang'ceng…）归 `CAND_SOURCE_FUZZY`。
2. `should_defer_fuzzy_weighted` 在输入未完整且已有简拼候选（`has_jianpin_leader`）时把全部模糊候选降为 `FUZZY_DEFERRED`，
   `enforce_snapshot_layers` 再把两者分到不同层（简拼层 0 / 后置模糊层 3），导致 15 个低频简拼词整体排在模糊整词之前。
3. 上游候选池本身也是「非模糊简拼按权重降序」在前、「模糊词按权重降序」在后，仅取消后置仍不会按词频交错。

## 修改（`rust/src/engine.rs`）
- 新增 `mixed_leading_initial_full_tail(preedit)`：首段为单字母声母（不含 a/e/o）或 zh/ch/sh，其余各段都是完整音节（或 zh/ch/sh），如 `s'chen`、`z'guo`、`sh'cheng`。
- 新增 `merge_jianpin_fuzzy_by_weight(snap, weights)`：仅对 `JIANPIN`/`FUZZY` 两类候选按快照词典权重（`lookup_snapshot_weight`）降序重排，同权保持上游顺序。
- `snapshot_of_into`：在满足上述输入形态且快照中没有 `EXACT/COMPLETION/CORRECTION/PREDICTION/MIXED` 候选时，不执行模糊后置（`defer_fuzzy_weighted = false`），并调用上述按权重合并排序；其余输入路径不变。
- 完整全拼 `shen'chen` 不走该分支，仍为深沉首选、模糊整词 `FUZZY_DEFERRED`。

## 验证
- `s'chen` 首选变为「生成」，前 11 位均为 生成/速成/上层/三层/深层/声称/商城/俗称/说成/射程/双层，深沉第 12，邵辰/水陈/神尘/寿辰等低频词回到 30 位之后。
- 新增回归 `typing_quality_regression::mixed_leading_initial_common_fuzzy_words_rank_before_rare_jianpin_words`；全套 `scripts/verify-all.sh` 通过。

## 版本
- versionCode `312` → `313`，versionName `0.9.271` → `0.9.272`。
