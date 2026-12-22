package xyz.mdhv.asom.desktop.win

import kotlin.test.Test
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.governor.BlindGpuCounterIsBounded
import xyz.mdhv.asom.desktop.governor.SettlesBeforeServing

/** The hosted-Windows ARMED-forever case: Windows (and only the hosts that say so) bounds a present-but-unreadable GPU counter; the mechanics are proven in node-core `WaitingForTest`. */
class BlindGpuBoundTest {
    @Test
    fun `the Windows host declares the bounded blind GPU counter and the strict start`() {
        val p = WinPlatform()
        assertTrue(p is BlindGpuCounterIsBounded, "WinPlatform must declare BlindGpuCounterIsBounded")
        assertTrue(p is SettlesBeforeServing)
    }
}
