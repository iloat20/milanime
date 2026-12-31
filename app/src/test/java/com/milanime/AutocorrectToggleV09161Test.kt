package com.milanime

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.161：自动纠错可关闭开关（Prefs → Settings → ImeService → JNI → Rust 门控）契约回归。 */
class AutocorrectToggleV09161Test {
    private fun appSource(path: String): String =
        listOf(File(path), File("../app/$path"), File("app/$path")).first { it.isFile }.readText()

    private fun rustSource(path: String): String =
        listOf(File(path), File("../rust/$path"), File("rust/$path")).first { it.isFile }.readText()

    @Test fun autocorrectToggleIsWiredEndToEndAndDefaultsOn() {
        val prefs = appSource("src/main/java/com/milanime/Prefs.kt")
        assertTrue(prefs.contains("KEY_AUTOCORRECT = \"autocorrect_enabled\""))
        assertTrue(prefs.contains("getBoolean(KEY_AUTOCORRECT, true)"))
        assertTrue(prefs.contains("setAutocorrectEnabled"))
        val settings = appSource("src/main/java/com/milanime/SettingsActivity.kt")
        assertTrue(settings.contains("autocorrectSw"))
        assertTrue(settings.contains("Prefs.setAutocorrectEnabled"))
        val bridge = appSource("src/main/java/com/milanime/NativeBridge.kt")
        assertTrue(bridge.contains("external fun setAutocorrectEnabled(enabled: Boolean): Boolean"))
        val ime = appSource("src/main/java/com/milanime/ImeService.kt")
        assertTrue(ime.contains("applyAutocorrectMode()"))
        val engineCtl = appSource("src/main/java/com/milanime/ImeEngineController.kt")
        assertTrue(engineCtl.contains("NativeBridge.setAutocorrectEnabled(prefs.autocorrect)"))
        val correction = appSource("src/main/java/com/milanime/ImeCorrectionController.kt")
        assertTrue(correction.contains("!host.cachedAutocorrect"))
        val engine = rustSource("src/engine.rs")
        assertTrue(engine.contains("AUTOCORRECT_ENABLED: Cell<bool> = const { Cell::new(true) }"))
        assertTrue(engine.contains("pub fn set_autocorrect_enabled"))
        assertTrue(engine.contains("if AUTOCORRECT_ENABLED.with(|c| c.get())"))
        assertTrue(engine.contains("request_autocorrect_mask_with_missing_extra(true, true, true, true)"))
        assertTrue(engine.contains("rules_from_engine_mask(engine_mask)"))
        val lib = rustSource("src/lib.rs")
        assertTrue(lib.contains("Java_com_milanime_NativeBridge_setAutocorrectEnabled"))
    }
}
