package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.9.126：锁定默认模糊音（含 f/h、r/l、un/ong，不含 k/g），防止注释/文档再次与代码漂移。
 * v0.9.228：取消 n/l 模糊音，默认规则调整为 11 组。
 * v0.9.229：取消 f/h 模糊音，默认规则调整为 10 组；文案与说明同步排除 n/l、f/h。
 */
class FuzzyDefaultRulesV0996Test {
    private fun source(path: String): String =
        listOf(File(path), File("../app/$path"), File("app/$path")).first { it.isFile }.readText()

    @Test fun defaultRulesIncludeTenWithoutNlFhAndDocsAgree() {
        val engine = listOf(File("../rust/src/engine.rs"), File("rust/src/engine.rs")).first { it.isFile }.readText()
        val policy = listOf(File("../rust/src/engine_policy.rs"), File("rust/src/engine_policy.rs")).first { it.isFile }.readText()
        val rules = policy.substringAfter("PRODUCTION_POLICY: CandidatePolicy = CandidatePolicy {").substringBefore("};")
        for (token in listOf("Z_ZH", "C_CH", "S_SH", "R_L", "AN_ANG", "EN_ENG", "IN_ING", "IAN_IANG", "UAN_UANG", "UN_ONG")) {
            assertTrue("FUZZY_RULES 缺少 $token", rules.contains("fuzzy_rule::$token"))
        }
        assertTrue("v0.9.228 起生产默认规则不得包含 N_L", !rules.contains("fuzzy_rule::N_L"))
        assertTrue("v0.9.229 起生产默认规则不得包含 F_H", !rules.contains("fuzzy_rule::F_H"))
        assertTrue(engine.contains("FUZZY_ENABLED: Cell<bool> = const { Cell::new(true) }"))
        val combined = engine + "\n" + policy
        assertTrue("注释必须明确默认 10 组开启且取消 n/l、f/h", combined.contains("默认 10 组开启") && combined.contains("取消 n/l") && combined.contains("取消 f/h") && combined.contains("un/ong"))
        assertTrue("Rust 不得再引用 K_G 规则", !combined.contains("fuzzy_rule::K_G"))
        assertTrue("不得再出现默认不开的矛盾注释", !combined.contains("f/h、r/l 误伤较多，默认不开"))
        val prefs = source("src/main/java/com/milanime/Prefs.kt")
        for (pair in listOf("zh/z", "ch/c", "sh/s", "r/l", "an/ang", "en/eng", "in/ing", "ian/iang", "uan/uang", "un/ong")) {
            assertTrue("Prefs 模糊音说明缺少 $pair", prefs.contains(pair))
        }
        assertTrue("Prefs 不得再把 n/l 列为开启的模糊音", !prefs.contains("、n/l") && !prefs.contains("n/l、"))
        assertTrue("Prefs 不得再把 f/h 列为开启的模糊音", !prefs.contains("、f/h") && !prefs.contains("f/h、"))
        val strings = source("src/main/res/values/strings.xml")
        assertTrue("设置页关于文案应列出 un/ong", strings.contains("un/ong"))
        assertTrue("文案不得再列 k/g", !prefs.contains("k/g") && !strings.contains("k/g"))
        assertTrue("设置页文案应说明不含 n/l、f/h", strings.contains("不含 n/l、f/h"))
    }
}
