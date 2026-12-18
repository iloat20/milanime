package com.example.miniime

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrimMemoryPolicyTest {
    @Test fun uiHiddenKeepsWarmModel() {
        val level = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        assertTrue(TrimMemoryPolicy.isHidden(level))
        assertFalse(TrimMemoryPolicy.shouldReleaseLlm(level))
    }

    @Test fun realMemoryPressureReleasesModel() {
        assertTrue(TrimMemoryPolicy.shouldReleaseLlm(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertTrue(TrimMemoryPolicy.shouldReleaseLlm(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(TrimMemoryPolicy.shouldReleaseLlm(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(TrimMemoryPolicy.shouldReleaseLlm(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(TrimMemoryPolicy.shouldReleaseLlm(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test fun unknownLowLevelsIgnored() {
        assertFalse(TrimMemoryPolicy.shouldReleaseLlm(0))
        assertFalse(TrimMemoryPolicy.shouldReleaseLlm(4))
    }
}
