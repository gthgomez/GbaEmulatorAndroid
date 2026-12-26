package com.gba.emulator.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RewindHistoryTest {
    @Test fun nativePointsClearOnTimeoutFailureAndDisableButSurviveRejectedRestore() {
        var now = 0L
        var clears = 0
        val history = RewindHistory({ clears++ }, { now })
        fun capture(count: Int, elapsed: Long = 1) {
            repeat(120) { history.stepNative { now += elapsed; count } }
        }
        history.configure(true)
        capture(1)
        capture(2)
        assertThrows(IOException::class.java) { history.restoreNative(2) { throw IOException() } }
        assertEquals(2, history.count)
        history.restoreNative(1) {}
        assertEquals(1, history.count)
        capture(2, 20_000_001L)
        assertFalse(history.enabled)
        assertEquals(0, history.count)
        assertEquals(1, clears)
        history.configure(true)
        capture(1)
        capture(0)
        assertFalse(history.enabled)
        assertEquals(2, clears)
        history.configure(true)
        capture(1)
        history.configure(false)
        assertEquals(3, clears)
    }

    @Test fun cadenceRestartsOnBranchButNotOnRejectedRestore() {
        val history = RewindHistory { 0L }
        fun noCapture(frames: Int) = repeat(frames) {
            history.step { error("unexpected capture") }
            assertNull(history.warning)
        }
        noCapture(240)
        history.configure(true)
        history.record(byteArrayOf(1), 0)
        history.record(byteArrayOf(2), 0)
        noCapture(119)
        assertThrows(IOException::class.java) {
            history.restore(2) { throw IOException("restore failed") }
        }
        for (steps in listOf(-1, 0, 3)) {
            assertThrows(IllegalArgumentException::class.java) {
                history.restore(steps) { error("invalid restore reached the loader") }
            }
        }
        assertEquals(2, history.count)
        history.step { byteArrayOf(3) }
        assertEquals(3, history.count)
        noCapture(119)
        history.restore(2) { assertEquals(2, it.single().toInt()) }
        noCapture(119)
        history.step { byteArrayOf(4) }
        assertEquals(2, history.count)
        history.restore(1) { assertEquals(4, it.single().toInt()) }
        history.restore(1) { assertEquals(1, it.single().toInt()) }
        assertEquals(0, history.count)
    }

    @Test fun byteLimitEvictsOldestAndReclaimsDiscardedBranch() {
        val history = RewindHistory()
        history.configure(true)
        val mib = 1024 * 1024
        fun record(id: Int, size: Int) = history.record(ByteArray(size).also { it[0] = id.toByte() }, 0)
        record(1, mib)
        record(2, 2 * mib)
        record(3, 5 * mib)
        assertEquals(3, history.count)
        record(4, mib + 1)
        assertEquals(2, history.count)
        history.restore(1) { assertEquals(4, it[0].toInt()) }
        record(5, 3 * mib)
        assertEquals(2, history.count)
        history.restore(2) { assertEquals(3, it[0].toInt()) }
        record(6, 8 * mib)
        assertEquals(1, history.count)
        record(7, 8 * mib + 1)
        assertFalse(history.enabled)
        assertEquals(0, history.count)
        assertNotNull(history.warning)
    }

    @Test fun stalledOrFailedCaptureClearsOnlyItsOwnSessionAndRequiresOptInAgain() {
        val other = RewindHistory().apply {
            configure(true)
            record(byteArrayOf(42), 1)
        }
        var now = 0L
        val history = RewindHistory { now }
        history.configure(true)
        repeat(120) { history.step { now += 20_000_000; byteArrayOf(1) } }
        assertEquals(1, history.count)
        repeat(120) { history.step { now += 20_000_001; byteArrayOf(2) } }
        assertFalse(history.enabled)
        assertNotNull(history.warning)
        assertEquals(0, history.count)
        history.configure(true)
        assertNull(history.warning)
        history.record(byteArrayOf(3), 1)
        repeat(119) { history.step { error("early capture") } }
        history.step { throw IOException("capture unavailable") }
        assertFalse(history.enabled)
        assertEquals(0, history.count)
        val warning = history.warning
        assertNotNull(warning)
        var captures = 0
        repeat(240) { history.step { captures++; byteArrayOf(4) } }
        assertEquals(0, captures)
        assertEquals(warning, history.warning)
        assertTrue(other.enabled)
        other.restore(1) { assertEquals(42, it.single().toInt()) }
    }
}
