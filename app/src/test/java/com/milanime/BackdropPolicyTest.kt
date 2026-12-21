package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

class BackdropPolicyTest {
    @Test
    fun collapsedCandidateBarNeverCallsNativeClearWhenNoBackdropApplied() {
        // 支持液态玻璃且处于折叠候选态：逐键刷新不应触发 clear。
        assertEquals(
            BackdropAction.NONE,
            BackdropPolicy.action(
                supported = true,
                glassMode = true,
                expanded = false,
                hasCandidates = true,
                radiusPx = 28f,
                backdropApplied = false
            )
        )
    }

    @Test
    fun expandedBarAppliesAndCollapseClearsOnce() {
        assertEquals(
            BackdropAction.APPLY,
            BackdropPolicy.action(true, true, true, true, 28f, false)
        )
        assertEquals(
            BackdropAction.CLEAR,
            BackdropPolicy.action(true, true, false, true, 28f, true)
        )
        assertEquals(
            BackdropAction.NONE,
            BackdropPolicy.action(true, true, false, true, 28f, false)
        )
    }

    @Test
    fun unsupportedOrDisabledGlassNeverTouchesNativeBackdrop() {
        assertEquals(BackdropAction.NONE, BackdropPolicy.action(false, true, true, true, 28f, false))
        assertEquals(BackdropAction.NONE, BackdropPolicy.action(true, false, true, true, 28f, false))
    }
}
