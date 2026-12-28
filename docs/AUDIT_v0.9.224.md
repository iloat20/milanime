# v0.9.224 修复记录：扩充常用口语词库（121 条）

范围：用户反馈「原词库缺少常用口语」，且示例「ni'r'n 打不出你人呢」只是冰山一角。本轮不修单条，改为系统性补齐高频聊天短句。`versionCode 265` / `versionName 0.9.224`，`DICT_VERSION` 2.4.29 → **2.4.30**，沿用最早 debug 证书（SHA-256 `e99ca02487cfd3437d404d6b91ba2cda21b4b0a7b6b8645ad62ef250a1cc3ba7`）。

## 一、根因与范围判断

- 原词库以书面词、新闻词、专名为主，聊天口语短句覆盖不足：`在吗 / 你咋啦 / 没事呀 / 好好好 / 谢谢谢谢 / 晚点见 / 我在呢` 等在候选首屏常被同音书面词压下去。
- 用 `wordfreq top-30000` 审计仅发现 `关系人` 等极少缺口，说明网络新闻语料统计无法识别聊天口语短句，不能只靠自动缺失审计，需要人工整理聊天场景高频短句。
- 首轮整理约 125 条候选，去重后把词库尚未存在的 **124** 条写入，其中 **3 条「嗯」系短句**（`嗯嗯 / 嗯呢 / 嗯呐`）被 `pypinyin` 读音校验拒绝：`嗯` 的 pypinyin 读音只有 `n/ng`，而 413 音节表只有 `en`、无 `n/ng`。为不留无效词条，这 3 条已从 TSV 移除，最终净写入 **121 条**。
- 其余 121 条均通过拼音校验并进入词库。

## 二、修复

1. `tools/lexicon/daily_common_v3.tsv` 新增「日常口语扩展（v0.9.224：高频聊天短句）」段，写入 **121 条**高频聊天口语，例如：
   - 应答/收尾：`在吗 / 在的 / 我在呢 / 应该的 / 没事呀 / 收到收到 / 好好好 / 谢谢谢谢 / 感谢感谢 / 回聊 / 晚安呀`；
   - 问候/邀约：`还有吗 / 还有就是 / 那必须 / 可以呀 / 周末有空吗 / 周末干嘛 / 周末去哪儿 / 要不要去 / 一起去玩 / 改天见`；
   - 等待/回复：`马上马上 / 等一下下 / 晚点见 / 一会儿见 / 待会儿见 / 晚点回复你 / 回你消息 / 看到回我 / 有空回我`；
   - 语气/网络口语：`你咋啦 / 咋地 / 咋整的 / 行嘞 / 冲鸭 / 加油鸭 / 可以哒 / 好吧呀 / 好滴呀 / 真的绝了`。
2. 重建词库 `DICT_VERSION` 2.4.29 → **2.4.30**（414,749 → **414,870** 条）：新增 **121**、删除 **0**、既有词条权重变化 **0**；`.qj` / 壳库 / nextword 索引 / `dict_manifest.json` / `DictManifestData.kt` 自动刷新；diff / regression 门禁 PASS（报告见 `docs/LEXICON_DIFF_2.4.30.md`、`docs/LEXICON_REGRESSION_2.4.30.md`）。
3. 新增回归测试 `rust/tests/lexicon_lookup_regression.rs::common_spoken_phrases_are_direct_top1_candidates`：全拼 `zai'ma`→在吗、`ying'gai'de`→应该的、`mei'shi'ya`→没事呀、`hao'hao'hao`→好好好、`xie'xie'xie'xie`→谢谢谢谢、`wan'dian'jian`→晚点见、`wo'zai'ne`→我在呢。

## 三、需要留意的 Top1 变更（6 处，其中高权重 3 处）

同键 Top1 变化 6 / 346,403 keys（0.0017%），均有网络聊天语境支撑；如后续认为技术/通用词优先，可单独降权或移除对应口语词条：

| 键 | 旧 Top1 | 新 Top1 |
|---|---|---|
| ke'yi'da | 可以打 (1051) | 可以哒 (15704) |
| za'di | 咋的 (447) | 咋地 (25160) |
| chong'ya | 冲压 (267) | 冲鸭 (25160) |
| gai'tian'shuo | 盖天说 | 改天说 |
| jia'you'ya | 加油呀 | 加油鸭 |
| zai'de | 再得 | 在的 |

## 四、验证

- 行为复核：`zai'ma` 首选「在吗」、`ying'gai'de` 首选「应该的」、`mei'shi'ya` 首选「没事呀」、`hao'hao'hao` 首选「好好好」、`xie'xie'xie'xie` 首选「谢谢谢谢」、`wan'dian'jian` 首选「晚点见」、`wo'zai'ne` 首选「我在呢」。
- 离线评测：`eval_baseline` 42/47/47；`eval_engine` rerank on/off 均 62 例 `51/53/53`，与 v0.9.223 持平。
- Rust：`cargo test --offline` **163 项**通过；Android：`:app:testDebugUnitTest` **280 项**通过；`:app:assembleRelease` 成功；JVM 自测 41 项、Python 70 项通过。
- `scripts/verify-all.sh` 全部门禁 OK；`check-release-signing.sh` 通过；`check-privacy.sh` 9 项 OK；APK 仅 arm64-v8a、零业务权限。

## 五、资产与产物

- `libmilanime.so`：本次不改 Rust 引擎逻辑（仅新增测试触发源码指纹重建），二进制与 v0.9.223 相同：**8,530,864 B** / SHA-256 `18193c06550d4f48457f5633cc3ad900721c9521050f7174dbcb5f863703845b`。
- `msime-pinyin.qj`：**19,221,088 B** / SHA-256 `b79f51d8e52f7a0671b85bdbf177fbc2c99b875a52193462845240d1efc9173c`（META version 2.4.30）。
- `msime-contextlm.bin`：**921,440 B** / SHA-256 `8e80bf80a6d50667481be869f199e3d78c1ef258d068adf6ae0425e286795f8c`（纯 CLM1，无 WFQ1，与 v0.9.223 相同）。
- Release APK：**41,332,680 B** / SHA-256 `f9b481e095ddc8ab04a426268c44122fc47ab0442c829a14642a29347aeb1206`（`versionCode 265` / `versionName 0.9.224`）。
