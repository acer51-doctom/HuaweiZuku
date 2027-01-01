package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessRetryGateTest {

    private var now = 1_000L
    private val gate = WirelessRetryGate { now }

    private fun waitAfterFailure(refused: Boolean): Long {
        gate.onFailure(refused)
        val start = now
        while (!gate.canTry()) now += 1_000L
        return now - start
    }

    @Test
    fun refusalsBackOffAtOnceUpToTheLimit() {
        assertEquals(listOf(30L, 60L, 120L, 240L, 480L, 600L, 600L), List(7) { waitAfterFailure(true) / 1_000 })
        repeat(100) { gate.onFailure(true) }
        now += WirelessRetryGate.MAX_DELAY_MS
        assertTrue(gate.canTry())
    }

    @Test
    fun otherFailuresGetQuickRetriesFirst() {
        assertEquals(listOf(0L, 0L, 0L, 30L, 60L), List(5) { waitAfterFailure(false) / 1_000 })
    }

    @Test
    fun resetAllowsAnAttemptAtOnce() {
        gate.onFailure(true)
        assertFalse(gate.canTry())
        gate.reset()
        assertTrue(gate.canTry())
        assertFalse(gate.refused)
    }
}
