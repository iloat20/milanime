package com.milaniem

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.96：锁定默认模糊音为全部 11 组（含 f/h、r/l），防止注释/文档再次与代码漂移。 */
class FuzzyDefaultRulesV0996Test {
    private fun source(path: String): String =
        listOf(File(path), File("../app/$path"), File("app/$path")).first { it.isFile }.readText()

    @Test fun defaultRulesIncludeAllElevenAndDocsAgree() {
        val engine = listOf(File("../rust/src/engine.rs"), File("rust/src/engine.rs")).first { it.isFile }.readText()
        val rules = engine.substringAfter("const FUZZY_RULES").substringBefore(";")
        for (token in listOf("Z_ZH", "C_CH", "S_SH", "N_L", "F_H", "R_L", "AN_ANG", "EN_ENG", "IN_ING", "IAN_IANG", "UAN_UANG")) {
            assertTrue("FUZZY_RULES 缺少 $token", rules.contains("fuzzy_rule::$token"))
        }
        assertTrue(engine.contains("FUZZY_ENABLED: Cell<bool> = const { Cell::new(true) }"))
        assertTrue("注释必须明确全部 11 组默认开启（含 f/h、r/l）", engine.contains("默认 11 组全开") && engine.contains("f/h、r/l"))
        assertTrue("不得再出现默认不开的矛盾注释", !engine.contains("f/h、r/l 误伤较多，默认不开"))
        val prefs = source("src/main/java/com/milaniem/Prefs.kt")
        for (pair in listOf("zh/z", "ch/c", "sh/s", "n/l", "f/h", "r/l", "an/ang", "en/eng", "in/ing", "ian/iang", "uan/uang")) {
            assertTrue("Prefs 模糊音说明缺少 $pair", prefs.contains(pair))
        }
        val strings = source("src/main/res/values/strings.xml")
        assertTrue("设置页关于文案应列出 f/h、r/l", strings.contains("f/h、r/l"))
    }
}
