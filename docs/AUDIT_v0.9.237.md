# v0.9.237 审计：拼音多音姓氏/地名读音与词库精确落位

## 目标

参考水杉输入法把「词典读音变体 + 命名实体」交给词库/引擎统一承载的思路，在不恢复个人词库、不引入联网与权限的前提下，先解决米兰拼音词库中最容易被高频同音字淹没的姓氏读音与易错地名读音。

## 改动

1. **新增 `tools/lexicon/surname_place_calibration_v1.tsv`**：项目原创审定表，登记多音姓氏单字读音（曾 zeng、单 shan、解 xie、区 ou、查 zha、仇 qiu、乐 yue、缪 miao/mou/miu、覃 qin/tan/yan、朴 piao/po、尉 yu、万 mo、俟 qi/si、仝 tong、缴 zhuo、笪 da 等）、姓氏称呼（曾先生/区先生/单先生/解先生/缪女士/覃女士/曾总等）、复姓（尉迟 yu'chi、万俟 mo'qi）与易错地名（单县、歙县、黟县、鄄城、浚县、蔚县、乐清、乐亭、番禺、大埔、犍为、尉氏、洪洞、解州、繁峙、会稽）。
2. **`build_clean_lexicon.py` 新增 `exact-*` 精确落位来源**：不进入 wordfreq/基础证据池求值，也不做「只抬不降」下限，避免罕见姓氏/地名被现代语料词频抬到数万而抢占常用词首选；在热词保护前写入最终权重。
3. **`polyphone_overrides.tsv` 增补词级审定读音**：确保 `pypinyin` 默认读音不同（如单县 shan'xian、歙县 she'xian、乐亭 lao'ting、洪洞 hong'tong、会稽 kuai'ji）时仍能通过构建期逐字读音校验。
4. **`DICT_VERSION` 2.4.33 → 2.4.34**：重建 full.db.gz / `.qj` / 壳库 / NWX1 / manifest / `DictManifestData.kt`；新增 32 条、移除 1 个错误旧键（解州 jie'zhou → xie'zhou），既有六安（liu'an/lu'an）、阿房宫多输入路径保留。
5. **新增 `tools/test_surname_place_lexicon.py`**：锁定单字姓氏读音权重区间、称呼/地名条目存在、既有地名多输入路径不丢失，以及同键常用字与姓氏读音的边界；`test_quality_gates.py` 将非一级表单字白名单收紧为审定姓氏集合 `{笪,缪,俟,覃,仝}`；由 `verify-all.sh` 的 Python 单测自动执行。

## 验证

- `bash scripts/rebuild-lexicon.sh`：`DICT_VERSION 2.4.34`，415,071 条（单字 3,745 / 多字 411,326）。
- `lexicon_diff_gate`：新增 32、删除 1、权重变化 31、同键 Top1 变更 9（占 346,582 键的 0.0026%）、高权重 Top1 改写 1（`zeng`：增 1269 → 曾 2500，为有意提升姓氏首选），PASS。
- `lexicon_regression_gate`：1000 例 Top1 95.0%、Top5/Top8 100%、noise@8 0、生僻字率 0.0304、热词 8/8、同音保护 8/8，PASS。
- 新增 `eval/zh_surname_place_v1.tsv`（23 例：15 姓氏/称呼/复姓、5 地名、3 未打完韵母），原始引擎 `display_snapshot` Top8 命中 23/23（100%），其中未打完韵母 3/3、地名 5/5、姓氏 15/15；Top5 16/23、Top1 10/23（评测集按召回设计，Top1 不作为硬门槛）。
- 冷启动探针：`panyu → 番禺`、`yuchi → 尉迟`、`zengzong → 曾总` 为首选；`miao → 缪`、`qin → 覃`、`shan → 单`、`xie → 解`、`yue → 乐`、`da → 笪`、`tong → 仝` 均在首屏 Top8 内。
- `python3 -m unittest discover -s tools -p 'test_surname_place_lexicon.py'` 通过。

## 约束

- 只做全拼；不新增双拼/九键/五笔等方案。
- 零业务权限、完全离线；无个人词库、无云同步、无统计。
- 未改 Rust/JNI；`libmilanime.so` 指纹不变。
