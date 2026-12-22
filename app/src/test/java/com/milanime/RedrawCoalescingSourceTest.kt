package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** v0.9.131 单键重绘合并与去动画的静态约束，防止后续改动把逐键额外帧加回来。 */
class RedrawCoalescingSourceTest {
    private val keyboard = File("src/main/java/com/milanime/KeyboardView.kt").readText()
    private val native = File("src/main/java/com/milanime/NativeInputView.kt").readText()
    private val bar = File("src/main/java/com/milanime/CandidateBar.kt").readText()

    @Test fun releaseClearIsCoalescedWithCandidateState() {
        assertTrue("抬起时走合并策略", keyboard.contains("KeyReleaseRedrawPolicy.shouldCoalesceWithCandidateUpdate(toDispatch.value)"))
        assertTrue("抬起只登记待清理区域", keyboard.contains("schedulePendingReleaseClear(releasedKey, oldPrimary)"))
        assertTrue("候选状态落地后清高亮", native.contains("keyboard.onCandidateStateUpdated()"))
        assertTrue("待清理区域最多延迟一帧兜底", keyboard.contains("postOnAnimation(pendingReleaseRunnable)"))
        assertTrue("取消按压时清理兜底回调", keyboard.contains("cancelPendingReleaseClear()"))
    }

    @Test fun functionKeysDoNotHighlightActiveState() {
        assertFalse("功能键激活态不再加亮", keyboard.contains("KeyHighlightPolicy.isActive("))
        assertTrue("激活态高亮开关关闭", keyboard.contains("val softActive = false"))
        assertTrue("大写生效时 Shift 箭头改实心", keyboard.contains("filled = effectiveShift || capsLocked"))
        assertTrue("实心箭头走填充绘制", keyboard.contains("canvas.drawPath(iconPath, iconFillPaint)"))
    }

    @Test fun nonEssentialTypingAnimationsStayRemoved() {
        assertFalse("候选行不再有逐帧归位动效", bar.contains("settleRunnable") || bar.contains("startSettle"))
        assertFalse("按键预览不再有逐帧弹出动画", keyboard.contains("previewPopRunnable") || keyboard.contains("startPreviewPop"))
    }

    @Test fun actionKeyNoLongerForcesWholeGlassLayerRebake() {
        assertFalse("动作键可用态不参与玻璃层签名", keyboard.contains("glassSigAction"))
        assertFalse("动作键文字不参与玻璃层签名", keyboard.contains("glassSigLabel"))
        assertTrue("动作键按脏区动态补画", keyboard.contains("if (key.style != KeyStyle.ACTION) drawKey(c, key, staticBake = true)"))
    }

    @Test fun numericKeypadPressDoesNotDrawOrReservePreviewBubble() {
        assertTrue("气泡显示条件统一走 KeyPreviewPolicy", keyboard.contains("KeyPreviewPolicy.shouldShow("))
        assertFalse("数字页不再走旧的字母样式直判气泡", keyboard.contains("pk.style != KeyStyle.LETTER"))
        assertFalse("脏区不再为数字页预留气泡上方区域", keyboard.contains("key.style != KeyStyle.LETTER || key.label.isEmpty() || page == PAGE_EMOJI"))
    }
}