package com.milanime

import android.content.Context
import android.view.inputmethod.BaseInputConnection
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P1-1 平台矩阵：在 Robolectric 的 Android 26（minSdk）与 Android 34 上验证 SharedPreferences 偏好、
 * 文本上下文提交、已上屏记忆与本地联想持久化的真实 Android 运行时行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class PlatformMatrixRobolectricTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Test fun prefsDefaultsAndBoundsRoundTrip() {
        assertTrue(Prefs.learningEnabled(ctx))
        assertEquals(8, Prefs.candMax(ctx))
        Prefs.setCandMax(ctx, 99)
        assertEquals(8, Prefs.candMax(ctx))
        Prefs.setCandMax(ctx, 6)
        assertEquals(6, Prefs.candMax(ctx))
        Prefs.setHeightScale(ctx, 9f)
        assertTrue(Prefs.heightScale(ctx) in PreferenceRules.HEIGHT_MIN..PreferenceRules.HEIGHT_MAX)
        Prefs.setFuzzyPinyinEnabled(ctx, true)
        assertTrue(Prefs.fuzzyPinyinEnabled(ctx))
        Prefs.setFuzzyPinyinEnabled(ctx, false)
        assertFalse(Prefs.fuzzyPinyinEnabled(ctx))
        Prefs.setBgOpacity(ctx, 150)
        assertEquals(100, Prefs.bgOpacity(ctx))
        Prefs.setBlurPx(ctx, 9999)
        assertEquals(GlassSettingsPolicy.MAX_BLUR_PX, Prefs.blurPx(ctx))
    }

    @Test fun typedHistoryAndLocalPredictorPersistAcrossInstances() {
        val history = TypedHistoryStore(ctx)
        history.remember("nihao", "你好")
        assertEquals("你好", history.lookup("nihao"))
        history.flush()
        val reloaded = TypedHistoryStore(ctx)
        assertEquals("你好", reloaded.lookup("nihao"))

        val predictor = LocalPredictor(ctx)
        predictor.learn("你好", "世界")
        predictor.learn("你好", "世界")
        predictor.learn("你好", "大家")
        assertEquals("世界", predictor.predict("你好", 2).first())
        predictor.flush()
        val reloadedPredictor = LocalPredictor(ctx)
        assertEquals("世界", reloadedPredictor.predict("你好", 2).first())
        assertEquals("大家", reloadedPredictor.predict("你好", 2)[1])
    }

    @Test fun textControllerCommitsAndTracksContextOnRealEditingConnection() {
        val view = TextView(ctx).apply { text = "ab" }
        val connection = RecordingConnection(view)
        var echoCursor = -1
        var echoLength = -1
        val host = object : ImeTextController.Host {
            override val context: Context = ctx
            override val destroyed = false
            override val privateInput = false
            override val cachedLearning = true
            override val chineseMode = true
            override val engineReady = false
            override val inputSessionToken = 7L
            override val actionNeedsText = false
            override val inputConnection = connection
            override var lastSelStart = 2
            override var composingNow = false
            override var currentPreedit = ""
            override fun predictionAllowed() = true
            override fun expectCursorAfterCommit(cursor: Int, committedLength: Int) {
                echoCursor = cursor
                echoLength = committedLength
            }
            override fun scheduleActionState() {}
            override fun scheduleIdleAssistRefresh() {}
            override fun clearAuxState() {}
            override fun resetSchemeState() {}
            override fun restoreIdleCandidateBar() {}
            override fun invalidateEngineSnapshots() {}
            override fun schemeExternalCommit() {}
            override fun sendDeleteKeyEvent() {}
            override fun enginePost(block: () -> Unit) { block() }
            override fun logv(msg: () -> String) { msg() }
        }
        val controller = ImeTextController(host)
        controller.commitText("你好")
        assertEquals(2, echoCursor)
        assertEquals(2, echoLength)
        assertEquals(listOf("你好"), connection.committed)
        assertEquals("你好", controller.lastCommittedToken)
        assertEquals("你好", controller.contextHistory.toString())
        // 成对闭合：会话一致时写入后半个，会话过期则忽略
        controller.appendPairedClosing("」", 7L)
        assertEquals(listOf("你好", "」"), connection.committed)
        controller.appendPairedClosing("」", 8L)
        assertEquals(listOf("你好", "」"), connection.committed)
    }

    private class RecordingConnection(view: TextView) : BaseInputConnection(view, true) {
        val committed = ArrayList<String>()
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            committed.add(text.toString())
            return super.commitText(text, newCursorPosition)
        }
    }
}
