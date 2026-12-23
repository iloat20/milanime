package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** 学习重置线程/路由的纯 JVM 回归：没有存活服务时不得在主线程触碰 native，而是交给设置页独立后台线程。 */
class LearningResetRoutingTest {
    @Test fun requestWithoutActiveServiceReturnsNoServiceAndDoesNotInvokeNative() {
        var callbackInvoked = false
        val dispatch = ImeService.requestLearningReset {
            callbackInvoked = true
        }
        assertEquals(ImeService.LearningResetDispatch.NO_SERVICE, dispatch)
        assertFalse(callbackInvoked)
    }

    @Test fun notifyWithoutActiveServiceIsNoOp() {
        ImeService.notifyLearningReset()
    }
}
