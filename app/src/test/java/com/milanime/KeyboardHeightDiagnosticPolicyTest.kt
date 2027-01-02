package com.milanime

import org.junit.Assert.assertEquals
import org.junit.Test

class KeyboardHeightDiagnosticPolicyTest {
    @Test fun transientZeroHeightIsHealthyOrWaitsNotReport() {
        val p = KeyboardHeightDiagnosticPolicy
        assertEquals(KeyboardHeightDiagnosticPolicy.Action.HEALTHY, p.decide(true, 1000, 600, 0))
        assertEquals(KeyboardHeightDiagnosticPolicy.Action.HEALTHY, p.decide(false, 1000, 0, 9))
        // 刚完成测量、面板高度已出但子键盘仍为 0：先等待若干探针，不立即误报
        for (probe in 0 until p.REQUIRED_STABLE_PROBES) {
            assertEquals(KeyboardHeightDiagnosticPolicy.Action.WAIT, p.decide(true, 1000, 0, probe))
        }
    }

    @Test fun stableZeroHeightReportsAfterRequiredProbes() {
        val p = KeyboardHeightDiagnosticPolicy
        assertEquals(KeyboardHeightDiagnosticPolicy.Action.REPORT, p.decide(true, 1000, 0, p.REQUIRED_STABLE_PROBES))
        assertEquals(KeyboardHeightDiagnosticPolicy.Action.REPORT, p.decide(true, 1000, 0, p.REQUIRED_STABLE_PROBES + 1))
    }

    @Test fun panelHeightZeroWaitsThenGivesUp() {
        val p = KeyboardHeightDiagnosticPolicy
        for (probe in 0 until p.MAX_WAITING_PROBES) {
            assertEquals(KeyboardHeightDiagnosticPolicy.Action.WAIT, p.decide(true, 0, 0, probe))
        }
        assertEquals(KeyboardHeightDiagnosticPolicy.Action.GIVE_UP, p.decide(true, 0, 0, p.MAX_WAITING_PROBES))
    }
}
