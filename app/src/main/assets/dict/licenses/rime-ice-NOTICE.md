# 雾凇拼音（iDvel/rime-ice）词库补充说明

- 上游：https://github.com/iDvel/rime-ice
- 固定提交：`a324536f15d62f0f46315c4ee93f58d01d294342`（2026-12-14）
- 使用文件：`cn_dicts/base.dict.yaml`（基础词库）
- 上游许可：GNU General Public License v3.0（全文见同目录 `GPL-3.0.txt`）

米兰键盘（milanime） 的 `msime-pinyin.db` 在原有 `msime-dictionary dict-v2.0.41` 裁剪库（530,973 条）基础上，
由 `scripts/merge-rime-ice.py` 合并了雾凇拼音基础词库中当前库缺失的条目：

- 2 音节：全部缺失条目（422 条以内，实际受合法拼音过滤）
- 3~5 音节：词频 weight ≥ 100 的缺失条目
- 仅补充新的 `(全拼编码, 词语)`，不改动原有词条与权重；新条目保留上游相对词频并封顶 1,000,000
- 合计新增 50,386 条，合并后共 581,359 条

改动仅做数据格式转换（带调拼音去声调、转为 `key`/`jp`/`value`/`weight` 四列并分表），未修改词语内容。

## v0.9.146 词库升级说明

- 上游基线由 `msime-dictionary dict-v2.0.41/2.0.55` 升级至 `dict-v2.1.21`；此前经 `scripts/merge-rime-ice.py` 合并的雾凇拼音基础词库条目（含提交 `a324536` 的滑蛋、卤料等新增词）继续完整保留在 `base-2.1.21.db.gz` 与运行时词库中，原有词条与权重未下调。
