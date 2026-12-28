# 词库 diff 评测报告

- 旧库：`old-full.db.gz`（414,749 条）
- 新库：`msime-pinyin.full.db.gz`（414,870 条）
- 净变化：+121 条；新增 121，删除 0，权重变化 0
- 同键 Top1 变更：6 / 346,403 keys（0.0017%）
- 高权重 Top1 被更重候选改写（旧 Top1 权重 ≥200）：3
- 降权 >50% 词条（已排除白霜热词重标定）：0
- 门禁结果：**PASS**

## 高权重 Top1 变更（旧 Top1 权重 ≥200）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| ke'yi'da | 可以打 (1051) | 可以哒 (15704) |
| za'di | 咋的 (447) | 咋地 (25160) |
| chong'ya | 冲压 (267) | 冲鸭 (25160) |

## 新增词条（按权重前 40）

| 键 | 词 | 权重 |
|---|---|---:|
| zai'de | 在的 | 93899 |
| zai'ma | 在吗 | 93899 |
| ying'gai'de | 应该的 | 67895 |
| hai'you'ma | 还有吗 | 61519 |
| hai'you'jiu'shi | 还有就是 | 57801 |
| na'bi'xu | 那必须 | 57227 |
| kan'kan'zhe'ge | 看看这个 | 44417 |
| ming'tian'shuo | 明天说 | 40031 |
| ke'yi'ya | 可以呀 | 39755 |
| hao'hao'hao | 好好好 | 35829 |
| xie'xie'xie'xie | 谢谢谢谢 | 34849 |
| gan'xie'gan'xie | 感谢感谢 | 32515 |
| wo'zai'ne | 我在呢 | 31626 |
| ke'neng'shi'ba | 可能是吧 | 30761 |
| shou'dao'shou'dao | 收到收到 | 29713 |
| ni'ji'xu'shuo | 你继续说 | 28306 |
| wo'guo'qu'le | 我过去了 | 27916 |
| yao'bu'yao'qu | 要不要去 | 27554 |
| yi'hui'er'shuo | 一会儿说 | 27554 |
| ma'shang'ma'shang | 马上马上 | 27342 |
| yi'hui'er'jian | 一会儿见 | 26779 |
| ni'na'li'ren | 你哪里人 | 25867 |
| mei'shi'ya | 没事呀 | 25511 |
| chong'ya | 冲鸭 | 25160 |
| hui'liao | 回聊 | 25160 |
| xing'lei | 行嘞 | 25160 |
| za'di | 咋地 | 25160 |
| wan'an'ya | 晚安呀 | 24813 |
| wen'ge'shi | 问个事 | 24642 |
| deng'yi'xia'xia | 等一下下 | 23968 |
| zhou'mo'gan'ma | 周末干嘛 | 23803 |
| yi'qi'qu'wan | 一起去玩 | 22363 |
| ke'qi'sha | 客气啥 | 22055 |
| kan'dao'hui'wo | 看到回我 | 21903 |
| wen'yi'xia'a | 问一下啊 | 21452 |
| hao'xiang'shi'de | 好像是的 | 21304 |
| qu'na'li'wan | 去哪里玩 | 21304 |
| jia'you'ya | 加油鸭 | 20016 |
| ni'guo'lai'ba | 你过来吧 | 19334 |
| hui'ni'xiao'xi | 回你消息 | 19200 |

## 删除词条（按旧权重前 40）

无

## 权重变化（绝对变化前 40）

无

## 同键 Top1 变更（前 40）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| chong'ya | 冲压 (267) | 冲鸭 (25160) |
| gai'tian'shuo | 盖天说 (24) | 改天说 (10876) |
| jia'you'ya | 加油呀 (182) | 加油鸭 (20016) |
| ke'yi'da | 可以打 (1051) | 可以哒 (15704) |
| za'di | 咋的 (447) | 咋地 (25160) |
| zai'de | 再得 (93) | 在的 (93899) |
