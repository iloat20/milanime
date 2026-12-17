import com.example.miniime.CandidateFilter;
import com.example.miniime.CandidateRanker;
import com.example.miniime.EnglishProofreaderModel;
import com.example.miniime.PreferenceRules;
import com.example.miniime.PhraseImport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 纯 JVM 逻辑回归自测：不依赖 Android 运行时与设备。 */
public class RankerSelfTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static List<String> list(String... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    private static int[] ids(int... items) {
        return items;
    }

    private static void checkRanked(
            String preedit, List<String> words, int[] engineIds, List<String> predicted,
            String[] expectedWords, int[] expectedIds) {
        CandidateRanker.Ranked r = CandidateRanker.INSTANCE.rerank(preedit, words, engineIds, predicted);
        check(r != null, preedit + " should rerank");
        check(r.getWords().equals(Arrays.asList(expectedWords)),
                preedit + " words=" + r.getWords() + " expected=" + Arrays.asList(expectedWords));
        check(Arrays.equals(r.getMap(), expectedIds),
                preedit + " map=" + Arrays.toString(r.getMap()) + " expected=" + Arrays.toString(expectedIds));
    }

    public static void main(String[] args) {
        // 偏好归一化：手选 6 必须保留，越界/损坏值回退默认 8
        check(PreferenceRules.INSTANCE.normalizeCandMax(4) == 4, "cand 4");
        check(PreferenceRules.INSTANCE.normalizeCandMax(6) == 6, "cand 6 must stay 6");
        check(PreferenceRules.INSTANCE.normalizeCandMax(8) == 8, "cand 8");
        check(PreferenceRules.INSTANCE.normalizeCandMax(5) == 5, "cand 5");
        check(PreferenceRules.INSTANCE.normalizeCandMax(3) == 8, "cand 3 -> 8");
        check(PreferenceRules.INSTANCE.normalizeCandMax(9) == 8, "cand 9 -> 8");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeHeightScale(0.9f) - 1.10f) < 1e-6f, "height migrate");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeHeightScale(1.18f) - 1.10f) < 1e-6f, "height old default 1.18 migrate to 1.10");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeHeightScale(1.3f) - 1.3f) < 1e-6f, "height keep");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeHeightScale(2.0f) - 1.4f) < 1e-6f, "height clamp");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeCandFontSp(17.5f) - 17.5f) < 1e-6f, "cand font default");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeCandFontSp(13.2f) - 13.0f) < 1e-6f, "cand font step 0.5");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeCandFontSp(20f) - 17.5f) < 1e-6f, "cand font clamp");
        check(Math.abs(PreferenceRules.INSTANCE.normalizeCandFontSp(Float.NaN) - 17.5f) < 1e-6f, "cand font nan");
        check(PreferenceRules.INSTANCE.candidateSlots(8, false) == 8, "single char slots 8");
        check(PreferenceRules.INSTANCE.candidateSlots(8, true) == 6, "word slots 6");
        check(PreferenceRules.INSTANCE.candidateSlots(6, true) == 6, "word slots 6 with max 6");
        check(PreferenceRules.INSTANCE.candidateSlots(4, true) == 4, "word slots cap by max 4");
        check(PreferenceRules.INSTANCE.isWordCandidate("偶遇"), "word candidate");
        check(!PreferenceRules.INSTANCE.isWordCandidate("看"), "single char candidate");
        check(!PreferenceRules.INSTANCE.isWordCandidate("\uD83D\uDC40"), "emoji is single code point");

        // 音节切分
        check(CandidateRanker.INSTANCE.segmentCount("nihao") == 2, "segment nihao");
        check(CandidateRanker.INSTANCE.segmentCount("zhongguo") == 2, "segment zhongguo");
        check(CandidateRanker.INSTANCE.segmentCount("zhuang") == 1, "segment zhuang max-6 syllable");
        check(CandidateRanker.INSTANCE.segmentCount("shuang") == 1, "segment shuang max-6 syllable");
        check(CandidateRanker.INSTANCE.segmentCount("lvse") == 2, "segment lvse");
        check(CandidateRanker.INSTANCE.segmentCount("") == 0, "segment empty");
        check(CandidateRanker.INSTANCE.segmentCount("xyz") == -1, "segment invalid");
        check(CandidateRanker.INSTANCE.segmentCount("woyaoqqq") == -1, "segment invalid tail");
        CandidateRanker.Plan mixedPlan = CandidateRanker.INSTANCE.plan("wo'yao'meeting");
        check(mixedPlan.getTail() != null && "meeting".equals(mixedPlan.getTail().getTail())
                && mixedPlan.getTail().getPrefixSyllables() == 2, "englishTail segmented");
        CandidateRanker.Plan rawMixed = CandidateRanker.INSTANCE.plan("woyaomeeting");
        check(rawMixed.getTail() != null && "meeting".equals(rawMixed.getTail().getTail())
                && rawMixed.getTail().getPrefixSyllables() == 2, "englishTail unseparated meeting");
        CandidateRanker.Plan rawShort = CandidateRanker.INSTANCE.plan("woyaohi");
        check(rawShort.getTail() != null && "hi".equals(rawShort.getTail().getTail()), "englishTail unseparated hi");
        CandidateRanker.Plan rawAbc = CandidateRanker.INSTANCE.plan("nihaoabc");
        check(rawAbc.getTail() != null && "abc".equals(rawAbc.getTail().getTail()), "englishTail unseparated abc");

        // 中英混输补全：wo'yao'meeting -> 我要meeting / 窝腰meeting
        checkRanked("wo'yao'meeting", list("我要", "窝腰"), ids(0, 1), Collections.emptyList(),
                new String[]{"我要meeting", "窝腰meeting", "我要", "窝腰"}, new int[]{-1, -1, 0, 1});

        // 纯英文精确匹配置顶
        checkRanked("meeting", list("meet", "meeting"), ids(0, 1), Collections.emptyList(),
                new String[]{"meeting", "meet"}, new int[]{1, 0});
        checkRanked("ai", list("爱", "AI"), ids(0, 1), Collections.emptyList(),
                new String[]{"AI", "爱"}, new int[]{1, 0});

        // 末尾重复字母：带分隔符与不带分隔符都应命中原汉字长度
        checkRanked("zhong'guoo", list("中规局", "中国"), ids(0, 1), Collections.emptyList(),
                new String[]{"中国", "中规局"}, new int[]{1, 0});
        checkRanked("zhongguoo", list("中规局", "中国"), ids(0, 1), Collections.emptyList(),
                new String[]{"中国", "中规局"}, new int[]{1, 0});
        checkRanked("shi'jiee", list("师姐们", "世界"), ids(0, 1), Collections.emptyList(),
                new String[]{"世界", "师姐们"}, new int[]{1, 0});
        // 中间重复字母笔误（nihaao -> nihao / nihaoo -> nihao）：自动纠错提升到首位
        checkRanked("nihaao", list("你哈奥", "你把奥", "你哈啊哦", "你好", "你还"), ids(0, 1, 2, 3, 4),
                Collections.emptyList(), new String[]{"你好", "你哈奥", "你把奥", "你哈啊哦", "你还"},
                new int[]{3, 0, 1, 2, 4});
        checkRanked("nihaoo", list("你好哦", "你哈哦哦", "你好", "拟好"), ids(0, 1, 2, 3),
                Collections.emptyList(), new String[]{"你好", "你好哦", "你哈哦哦", "拟好"},
                new int[]{2, 0, 1, 3});

        // 正常拼音保持引擎顺序
        CandidateRanker.Ranked cleanNiHao = CandidateRanker.INSTANCE.rerank("ni'hao",
                list("你好", "你好像", "你好好", "你好多", "拟好", "你哈哦"), ids(0, 1, 2, 3, 4, 5),
                Collections.emptyList());
        check(cleanNiHao != null && cleanNiHao.getWords().equals(list("你好", "拟好", "你好像", "你好多")),
                "ni'hao quality clean: " + cleanNiHao);
        CandidateRanker.Ranked cleanOoy = CandidateRanker.INSTANCE.rerank("o'o'y",
                list("哦哦呀", "哦哟", "哦哦有", "哦哦耶", "哦"), ids(0, 1, 2, 3, 4),
                Collections.emptyList());
        check(cleanOoy != null && cleanOoy.getWords().equals(list("哦哟", "哦")),
                "o'o'y quality clean: " + cleanOoy);
        check(CandidateRanker.INSTANCE.rerank("ni'hao", list("你好", "拟好"), ids(0, 1), Collections.emptyList()) == null,
                "ni'hao keeps engine order");

        // 重复候选去重
        CandidateRanker.Ranked dedup = CandidateRanker.INSTANCE.rerank(
                "ni'hao", list("你好", "你好", "拟好"), ids(0, 1, 2), Collections.emptyList());
        check(dedup != null && dedup.getWords().equals(list("你好", "拟好")),
                "duplicate candidates dedup");
        check(Arrays.equals(dedup.getMap(), ids(0, 2)), "duplicate ids keep first");

        // 伪英文尾拆分回归：合法拼音/分段末段不足 3 字母时不得合成「变小nxiao」「拿啊ssx」
        check(CandidateRanker.INSTANCE.englishTail("bian'xiao") == null, "bian'xiao has no english tail");
        check(CandidateRanker.INSTANCE.englishTail("na'a's's'x") == null, "na'a's's'x has no english tail");
        check(CandidateRanker.INSTANCE.englishTail("bianxiao") == null, "bianxiao is full pinyin");
        check(CandidateRanker.INSTANCE.englishTail("wo'yao'meeting") != null
                && "meeting".equals(CandidateRanker.INSTANCE.englishTail("wo'yao'meeting").getTail()),
                "wo'yao'meeting keeps english tail");
        check(CandidateRanker.INSTANCE.rerank("bian'xiao", list("变小", "边笑", "变小了"), ids(0, 1, 2),
                Collections.emptyList()) == null, "bian'xiao no synthetic mixed candidate");
        CandidateFilter.Result mixedJunk = CandidateFilter.INSTANCE.filter(
                list("变小", "变小nxiao", "边笑nxiao", "边笑"), Collections.emptySet(), "bian'xiao");
        check(mixedJunk.getWords().equals(list("变小", "边笑")), "mixed pinyin suffix candidates filtered");
        CandidateFilter.Result legitMixed = CandidateFilter.INSTANCE.filter(
                list("我要", "我要meeting", "我要m"), Collections.emptySet(), "wo'yao'meeting");
        check(legitMixed.getWords().equals(list("我要", "我要meeting")), "legit mixed english tail kept");

        // 候选过滤：只隐藏用户主动移除的词，不按音节数硬删合理长词
        java.util.List<String> rawCandidates = list("你好", "你好像", "你好好", "你好多", "拟好");
        CandidateFilter.Result all = CandidateFilter.INSTANCE.filter(rawCandidates, Collections.emptySet());
        check(all.getWords().equals(list("你好", "你好像", "你好好", "你好多", "拟好")), "filter keeps longer candidates");
        check(all.getBaseMap() == null, "filter empty hidden map null");
        check(all.getWords() == rawCandidates, "filter reuses original list reference when unchanged");
        CandidateFilter.Result hidden = CandidateFilter.INSTANCE.filter(
                list("你好", "你好像", "你好好", "你好多", "拟好"), Collections.singleton("你好像"));
        check(hidden.getWords().equals(list("你好", "你好好", "你好多", "拟好")), "filter hidden words");
        check(Arrays.equals(hidden.getBaseMap(), ids(0, 2, 3, 4)), "filter base map skips hidden");
        CandidateFilter.Result missing = CandidateFilter.INSTANCE.filter(
                list("你好", "拟好"), Collections.singleton("不存在"));
        check(missing.getWords().equals(list("你好", "拟好")) && missing.getBaseMap() == null,
                "filter nonmatching hidden leaves identity map null");
        // 组字态：混入的纯英文/拼音候选（如 night/Ning、nihao 原串）不再推荐
        CandidateFilter.Result enTail = CandidateFilter.INSTANCE.filter(
                list("你", "night", "泥", "拟", "Ning"), Collections.emptySet(), "ni");
        check(enTail.getWords().equals(list("你", "泥", "拟")),
                "complete pinyin drops weird ascii/pinyin candidates");
        check(Arrays.equals(enTail.getBaseMap(), ids(0, 2, 3)),
                "complete pinyin ascii drop map");
        // 无中文候选时只保留与原始输入完全一致的英文词，过滤其它英文补全
        CandidateFilter.Result mixed = CandidateFilter.INSTANCE.filter(
                list("meeting", "wifi", "me"), Collections.emptySet(), "meeting");
        check(mixed.getWords().equals(list("meeting")) && Arrays.equals(mixed.getBaseMap(), ids(0)),
                "non-pinyin input keeps only exact english word");
        // 隐藏词 + 英文过滤叠加：映射仍指向原始引擎下标
        CandidateFilter.Result both = CandidateFilter.INSTANCE.filter(
                list("你", "night", "泥", "拟"), Collections.singleton("泥"), "ni");
        check(both.getWords().equals(list("你", "拟")),
                "hidden plus weird ascii dropped");
        check(Arrays.equals(both.getBaseMap(), ids(0, 3)),
                "hidden plus ascii drop map");
        CandidateFilter.Result pinyinDropped = CandidateFilter.INSTANCE.filter(
                list("你好", "nihao", "nihilism", "拟好"), Collections.emptySet(), "ni'hao");
        check(pinyinDropped.getWords().equals(list("你好", "拟好")),
                "nihao drops raw pinyin and english suggestions");

        // 纯 Kotlin MLP 与原始 ONNX 模型参考输出 parity（容差 1e-5）
        float[][] vectors = {
                {0.5f, 1.0f, 1.0f, 0.0f, 0.0f, 0.9f, 0.8f, 0.8f, 0.6f, 1.0f},
                {0.3f, 0.0f, 0.0f, 0.2f, 0.2f, 0.7f, 0.4f, 0.3f, 0.4f, 0.8f},
                {0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f},
                {1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f},
                {0.25f, 0.0f, 1.0f, 0.25f, 0.5f, 0.75f, 0.5f, 0.25f, 0.125f, 0.6f},
        };
        float[] expected = {
                0.99718964f, 0.98964286f, 0.0015411079f, 0.99997240f, 0.99952579f,
        };
        for (int i = 0; i < vectors.length; i++) {
            float got = EnglishProofreaderModel.INSTANCE.score(vectors[i]);
            check(Math.abs(got - expected[i]) < 1e-5f,
                    "proofreader parity #" + i + " got=" + got + " expected=" + expected[i]);
        }

        // 个人词库文本导入：MiniIME 文本与 Rime .dict.yaml
        List<PhraseImport.Item> mini = PhraseImport.INSTANCE.parse(
                "\uFEFFwoshiceshi\t我是测试\nnihao 你好\n# comment\ninvalid\n");
        check(mini.size() == 2, "mini import count=" + mini.size());
        check(mini.get(0).getKey().equals("woshiceshi") && mini.get(0).getText().equals("我是测试"),
                "mini tab entry");
        check(mini.get(1).getKey().equals("nihao") && mini.get(1).getText().equals("你好"),
                "mini space entry");
        List<PhraseImport.Item> rime = PhraseImport.INSTANCE.parse(
                "---\nname: demo\n...\n你好\tni hao\t100\n测试  ce'shi 50\n绿  lü\nbad line only\n");
        check(rime.size() == 3, "rime import count=" + rime.size());
        check(rime.get(0).getKey().equals("nihao") && rime.get(0).getText().equals("你好"),
                "rime tab entry with spaced code");
        check(rime.get(1).getKey().equals("ceshi") && rime.get(1).getText().equals("测试"),
                "rime space entry with apostrophe");
        check(rime.get(2).getKey().equals("lv") && rime.get(2).getText().equals("绿"),
                "rime umlaut code");
        List<PhraseImport.Item> dedupImport = PhraseImport.INSTANCE.parse("nihao 旧\nnihao 新\n");
        check(dedupImport.size() == 1 && dedupImport.get(0).getText().equals("新"), "later entry wins");
        check(PhraseImport.INSTANCE.normalizeRimeCode("Lü4 hao3").equals("lvhao"),
                "rime code normalization");
        check(PhraseImport.INSTANCE.normalizeRimeCode("ni@hao").isEmpty(),
                "rime invalid code rejected");

        System.out.println("MiniIME logic selftest: " + passed + " checks passed.");
    }
}
