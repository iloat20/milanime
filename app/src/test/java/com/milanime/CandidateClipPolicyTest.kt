package com.milanime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CandidateClipPolicyTest {
    @Test fun fitsWithinSlotSkipsClip() {
        assertFalse(CandidateClipPolicy.shouldClip(120f, 160f))
        assertFalse(CandidateClipPolicy.shouldClip(160f, 160f))
        // 亚像素浮点误差不触发裁剪
        assertFalse(CandidateClipPolicy.shouldClip(160.3f, 160f))
    }

    @Test fun overflowClipsToSlot() {
        assertTrue(CandidateClipPolicy.shouldClip(240f, 160f))
        assertTrue(CandidateClipPolicy.shouldClip(160.6f, 160f))
    }

    @Test fun invalidMetricsSafeFallback() {
        assertFalse(CandidateClipPolicy.shouldClip(Float.NaN, 100f))
        assertFalse(CandidateClipPolicy.shouldClip(100f, Float.NaN))
    }
}