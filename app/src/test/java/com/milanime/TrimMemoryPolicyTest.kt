package com.milanime

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrimMemoryPolicyTest {
    @Test fun uiHiddenIsRecognizedAsKeyboardHidden() {
        assertTrue(TrimMemoryPolicy.isHidden(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
    }

    @Test fun otherTrimLevelsAreNotHidden() {
        assertFalse(TrimMemoryPolicy.isHidden(0))
        assertFalse(TrimMemoryPolicy.isHidden(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertFalse(TrimMemoryPolicy.isHidden(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertFalse(TrimMemoryPolicy.isHidden(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test fun nativeCachesTrimOnMemoryPressureAndBackground() {
        assertFalse(TrimMemoryPolicy.shouldTrimNativeCaches(0))
        assertFalse(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertTrue(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertTrue(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertTrue(TrimMemoryPolicy.shouldTrimNativeCaches(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }
}
