import com.milanime.PinyinSegmenter;
import com.milanime.PreferenceRules;

/** 纯 JVM 逻辑回归自测：只覆盖仍在生产路径使用的纯 Kotlin 规则，不依赖 Android 运行时与设备。 */
public class RankerSelfTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkNear(float actual, float expected, String msg) {
        check(Math.abs(actual - expected) < 1e-6f, msg + " actual=" + actual + " expected=" + expected);
    }

    public static void main(String[] args) {
        // 候选个数：4~8 原样保留，越界/损坏回退默认 8
        check(PreferenceRules.INSTANCE.normalizeCandMax(4) == 4, "cand 4");
        check(PreferenceRules.INSTANCE.normalizeCandMax(6) == 6, "cand 6 must stay 6");
        check(PreferenceRules.INSTANCE.normalizeCandMax(8) == 8, "cand 8");
        check(PreferenceRules.INSTANCE.normalizeCandMax(5) == 5, "cand 5");
        check(PreferenceRules.INSTANCE.normalizeCandMax(3) == 8, "cand 3 -> 8");
        check(PreferenceRules.INSTANCE.normalizeCandMax(9) == 8, "cand 9 -> 8");

        // 键盘高度：旧默认/旧档位统一迁移到 v0.9.120+ 默认 1.00，新档位 0.92 保留
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(0.9f), 1.0f, "height 0.9 -> 1.0");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(1.08f), 1.0f, "height 1.08 -> 1.0");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(1.10f), 1.0f, "height 1.10 -> 1.0");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(1.18f), 1.0f, "height 1.18 -> 1.0");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(0.92f), 0.92f, "height 0.92 keep");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(1.3f), 1.3f, "height 1.3 keep");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(2.0f), 1.4f, "height clamp");
        checkNear(PreferenceRules.INSTANCE.normalizeHeightScale(Float.NaN), 1.0f, "height NaN");

        // 候选字号产品决策：固定 19.0sp（设置页不再提供滑杆）
        checkNear(PreferenceRules.INSTANCE.normalizeCandFontSp(12f), 19f, "fixed font 12 -> 19");
        checkNear(PreferenceRules.INSTANCE.normalizeCandFontSp(17.5f), 19f, "fixed font 17.5 -> 19");
        checkNear(PreferenceRules.INSTANCE.normalizeCandFontSp(19f), 19f, "fixed font 19");
        checkNear(PreferenceRules.INSTANCE.normalizeCandFontSp(20f), 19f, "fixed font 20 -> 19");
        checkNear(PreferenceRules.INSTANCE.normalizeCandFontSp(Float.NaN), 19f, "fixed font NaN -> 19");

        // 候选槽位：单字最多 8、词语 6、三/四字固定 5（同时受用户上限约束）
        check(PreferenceRules.INSTANCE.candidateSlots(8, false) == 8, "single char slots 8");
        check(PreferenceRules.INSTANCE.candidateSlots(8, true) == 6, "word slots 6");
        check(PreferenceRules.INSTANCE.candidateSlots(6, true) == 6, "word slots 6 with max 6");
        check(PreferenceRules.INSTANCE.candidateSlots(4, true) == 4, "word slots cap by max 4");
        check(PreferenceRules.INSTANCE.candidateSlotLimit(8, "你好吗") == 5, "3-char slots 5");
        check(PreferenceRules.INSTANCE.candidateSlotLimit(8, "四个汉字") == 5, "4-char slots 5");
        check(PreferenceRules.INSTANCE.candidateSlotLimit(8, "你好") == 6, "2-char slots 6");
        check(PreferenceRules.INSTANCE.candidateSlotLimit(8, "看") == 8, "single char slots 8");
        check(PreferenceRules.INSTANCE.candidateSlotLimit(4, "你好吗") == 4, "3-char respects max 4");
        check(PreferenceRules.INSTANCE.prefersFiveSlots("你好吗") && PreferenceRules.INSTANCE.prefersFiveSlots("四个汉字"),
                "3/4-char prefers five slots");
        check(!PreferenceRules.INSTANCE.prefersFiveSlots("你好") && !PreferenceRules.INSTANCE.prefersFiveSlots("看"),
                "other lengths do not force five slots");
        check(PreferenceRules.INSTANCE.isWordCandidate("偶遇"), "word candidate");
        check(!PreferenceRules.INSTANCE.isWordCandidate("看"), "single char candidate");
        check(!PreferenceRules.INSTANCE.isWordCandidate("\uD83D\uDC40"), "emoji is single code point");

        // 音节切分：唯一仍被生产路径（PinyinSeq2SeqCorrector）使用的 Kotlin 重排实现
        check(PinyinSegmenter.INSTANCE.segmentCount("nihao") == 2, "segment nihao");
        check(PinyinSegmenter.INSTANCE.segmentCount("zhongguo") == 2, "segment zhongguo");
        check(PinyinSegmenter.INSTANCE.segmentCount("zhuang") == 1, "segment zhuang max-6 syllable");
        check(PinyinSegmenter.INSTANCE.segmentCount("shuang") == 1, "segment shuang max-6 syllable");
        check(PinyinSegmenter.INSTANCE.segmentCount("lvse") == 2, "segment lvse");
        check(PinyinSegmenter.INSTANCE.segmentCount("") == 0, "segment empty");
        check(PinyinSegmenter.INSTANCE.segmentCount("xyz") == -1, "segment invalid");
        check(PinyinSegmenter.INSTANCE.segmentCount("woyaoqqq") == -1, "segment invalid tail");

        System.out.println("milanime logic selftest: " + passed + " checks passed.");
    }
}