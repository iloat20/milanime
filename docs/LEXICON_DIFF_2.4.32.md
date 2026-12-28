# 词库 diff 评测报告

- 旧库：`old-full.db.gz`（414,873 条）
- 新库：`msime-pinyin.full.db.gz`（415,040 条）
- 净变化：+167 条；新增 167，删除 0，权重变化 0
- 同键 Top1 变更：5 / 346,568 keys（0.0014%）
- 高权重 Top1 被更重候选改写（旧 Top1 权重 ≥200）：1
- 降权 >50% 词条（已排除白霜热词重标定）：0
- 门禁结果：**PASS**

## 高权重 Top1 变更（旧 Top1 权重 ≥200）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| wa'sai | 哇噻 (624) | 哇塞 (25160) |

## 新增词条（按权重前 40）

| 键 | 词 | 权重 |
|---|---|---:|
| fei'chang'dui | 非常对 | 55742 |
| xian'zai'guo'qu | 现在过去 | 52821 |
| ni'ke'yi'de | 你可以的 | 43202 |
| zhen'shi'zhe'yang | 真是这样 | 42904 |
| da'shi'pin | 打视频 | 42516 |
| deng'deng'wo | 等等我 | 37872 |
| bie'fang'qi | 别放弃 | 35829 |
| shi'bu'shi'ya | 是不是呀 | 35335 |
| xiang'wo'ma | 想我吗 | 35092 |
| dao'gong'si'le | 到公司了 | 35091 |
| zao'ya | 早呀 | 33898 |
| chu'qu'yi'xia | 出去一下 | 33896 |
| xiang'wo'mei | 想我没 | 31626 |
| xiang'yao'sha | 想要啥 | 30975 |
| na'jiu'zhe'yang | 那就这样 | 30549 |
| zhuan'wen'zi | 转文字 | 30272 |
| guan'kan'li'shi | 观看历史 | 29039 |
| ni'kan'ne | 你看呢 | 28834 |
| jia'ting'fang | 家庭房 | 28639 |
| na'er'ne | 哪儿呢 | 27959 |
| bang'mang'kan'kan | 帮忙看看 | 27916 |
| na'er'mai | 哪儿买 | 27787 |
| zhe'jiu'guo'qu | 这就过去 | 27153 |
| shou'yi'fu | 收衣服 | 27094 |
| yi'hui'er'hui'lai | 一会儿回来 | 26047 |
| xian'shang'wen'ti | 线上问题 | 25811 |
| guai'la | 乖啦 | 25160 |
| wa'sai | 哇塞 | 25160 |
| za'jiu | 咋就 | 25160 |
| za'mei | 咋没 | 25160 |
| yu'ji'dao'da | 预计到达 | 24419 |
| mei'shi'ha | 没事哈 | 23638 |
| bao'qian'la | 抱歉啦 | 23313 |
| zai'jian'ha | 再见哈 | 23152 |
| yi'qi'chi'ba | 一起吃吧 | 22992 |
| zhen'duan'zheng'ming | 诊断证明 | 22315 |
| qu'na'ne | 去哪呢 | 22055 |
| ming'tian'liao | 明天聊 | 21903 |
| hang'ban'qu'xiao | 航班取消 | 21856 |
| zai'na'mai | 在哪买 | 21752 |

## 删除词条（按旧权重前 40）

无

## 权重变化（绝对变化前 40）

无

## 同键 Top1 变更（前 40）

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| liao'bu'liao | 聊不了 (13) | 聊不聊 (10652) |
| na'er'mai | 那尔迈 (54) | 哪儿买 (27787) |
| qu'bing | 龋病 (80) | 去冰 (21258) |
| shuo'de'ye'shi | 说的也是 (151) | 说得也是 (17184) |
| wa'sai | 哇噻 (624) | 哇塞 (25160) |
