package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.258 拆分契约：外观/毛玻璃/底部避让收敛到 ImeAppearanceController。 */
class ImeAppearanceDelegationSourceTest {
    private val ime = File("src/main/java/com/milanime/ImeService.kt").readText()
    private val appearance = File("src/main/java/com/milanime/ImeAppearanceController.kt").readText()

    @Test fun imeServiceNoLongerOwnsAppearanceState() {
        assertFalse(ime.contains("private var containerRef"))
        assertFalse(ime.contains("private var glassEnabled"))
        assertFalse(ime.contains("private var darkTheme ="))
        assertFalse(ime.contains("private var glassBlurWindow"))
        assertFalse(ime.contains("private var insetsGate"))
        assertFalse(ime.contains("private val syncGlassRunnable"))
        assertFalse(ime.contains("private fun applyAppearance("))
        assertFalse(ime.contains("private fun syncGlassBlur() {"))
        assertTrue(ime.contains("private val appearanceController: ImeAppearanceController by lazy"))
        assertTrue(ime.contains("private val darkTheme: Boolean get() = appearanceController.darkTheme"))
        assertTrue(ime.contains("private fun syncGlassBlur() = appearanceController.syncGlassBlur()"))
        assertTrue(ime.contains("appearanceController.dispose()"))
    }

    @Test fun controllerOwnsThemeBlurAndInsetsCleanup() {
        assertTrue(appearance.contains("fun applyAppearance()"))
        assertTrue(appearance.contains("GlassSettingsPolicy.panelStyle("))
        assertTrue(appearance.contains("GlassBlurWindow(ctx) { host.imeWindow?.decorView }"))
        assertTrue(appearance.contains("ImeInsetsAnimationCompat.install("))
        assertTrue(appearance.contains("bottomPaddingPx(overlap, navInset, sysNav, navRes, lift)"))
        assertTrue(appearance.contains("Context.RECEIVER_NOT_EXPORTED"))
        assertTrue(appearance.contains("unregisterReceiver(glassPrefsReceiver)"))
        assertTrue(appearance.contains("glassBlurWindow?.dispose()"))
        assertTrue(appearance.contains("if (!host.destroyed && gate === insetsGate && containerRef === input && input.isAttachedToWindow)"))
    }

    @Test fun windowCallbacksStayOnServiceAndDelegate() {
        val shown = ime.substringAfter("override fun onWindowShown()").substringBefore("override fun onWindowHidden()")
        assertTrue(shown.contains("appearanceController.applyAppearance()"))
        assertTrue(shown.contains("appearanceController.scheduleGlassSync(60L)"))
        val hidden = ime.substringAfter("override fun onWindowHidden()").substringBefore("super.onWindowHidden()")
        assertTrue(hidden.contains("appearanceController.cancelGlassSync()"))
        assertTrue(hidden.contains("appearanceController.onWindowHidden()"))
        assertTrue(ime.contains("if (appearanceController.onConfigurationChanged(newConfig)) inputView?.invalidate()"))
    }
}
