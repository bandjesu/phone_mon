package com.phonemon.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotspotTrackerTest {
    private val t0 = 1_700_000_000_000L

    @Test
    fun tracksHotspotLifecycleAndCheckpoints() {
        val tracker = HotspotTracker()

        assertTrue(tracker.onStateChanged(true, "broadcast", t0).isEmpty())

        // Duplicate enabled events do not split the active session.
        assertTrue(tracker.onStateChanged(true, "notification", t0 + 10_000L).isEmpty())

        // Checkpoint after 5 minutes emits an interval without closing the session.
        val checkpointed = tracker.checkpoint(t0 + 300_000L)
        assertEquals(1, checkpointed.size)
        assertEquals("broadcast", checkpointed[0].source)
        assertEquals(300_000L, checkpointed[0].endMs - checkpointed[0].startMs)

        // Hotspot turns off 2 minutes later.
        val closed = tracker.onStateChanged(false, "broadcast", t0 + 420_000L)
        assertEquals(1, closed.size)
        assertEquals(120_000L, closed[0].endMs - closed[0].startMs)
    }

    @Test
    fun chunksSessionsExceeding23Hours() {
        val tracker = HotspotTracker()
        val twentyFiveHoursMs = 25L * 60L * 60L * 1000L

        assertTrue(tracker.onStateChanged(true, "interface", t0).isEmpty())
        val out = tracker.stop(t0 + twentyFiveHoursMs)
        assertEquals(2, out.size)
        assertEquals(23L * 60L * 60L * 1000L, out[0].endMs - out[0].startMs)
        assertEquals(2L * 60L * 60L * 1000L, out[1].endMs - out[1].startMs)
    }

    @Test
    fun matchesHotspotInterfaces() {
        for (iface in listOf("ap0", "wlan1", "swlan0", "softap0", "ap_br_wlan2")) {
            assertTrue("Expected hotspot interface: $iface", HotspotTracker.isHotspotInterfaceName(iface))
        }
        for (iface in listOf("wlan0", "lo", "rmnet0", "eth0", "")) {
            assertFalse("Did not expect hotspot interface: $iface", HotspotTracker.isHotspotInterfaceName(iface))
        }
    }

    @Test
    fun discardsForwardJumpExceedingMaxSpan() {
        val tracker = HotspotTracker()
        assertTrue(tracker.onStateChanged(true, "broadcast", t0).isEmpty())

        val jumpedMs = t0 + UsageEventParser.MAX_SPAN_MS + 60_000L
        assertTrue(tracker.checkpoint(jumpedMs).isEmpty())

        // Subsequent checkpoint emits from the advanced timestamp.
        val next = tracker.stop(jumpedMs + 45_000L)
        assertEquals(1, next.size)
        assertEquals(jumpedMs, next[0].startMs)
        assertEquals(jumpedMs + 45_000L, next[0].endMs)
    }

    @Test
    fun resetsStartOnBackwardWallClockJump() {
        val tracker = HotspotTracker()
        assertTrue(tracker.onStateChanged(true, "interface", t0).isEmpty())

        val earlierMs = t0 - 3_600_000L
        assertTrue(tracker.checkpoint(earlierMs).isEmpty())

        val afterCheckpoint = tracker.checkpoint(earlierMs + 30_000L)
        assertEquals(1, afterCheckpoint.size)
        assertEquals(earlierMs, afterCheckpoint[0].startMs)
        assertEquals(earlierMs + 30_000L, afterCheckpoint[0].endMs)

        // Backward jump on repeated enabled event also resets startMs.
        val evenEarlierMs = earlierMs - 60_000L
        assertTrue(tracker.onStateChanged(true, "interface", evenEarlierMs).isEmpty())
        val closed = tracker.stop(evenEarlierMs + 20_000L)
        assertEquals(1, closed.size)
        assertEquals(evenEarlierMs, closed[0].startMs)
        assertEquals(evenEarlierMs + 20_000L, closed[0].endMs)
    }

    @Test
    fun filtersSubSecondIntervalsAndNormalizesUnknownSource() {
        val tracker = HotspotTracker()
        assertTrue(tracker.onStateChanged(true, "unknown_source", t0).isEmpty())
        assertTrue(tracker.checkpoint(t0 + 500L).isEmpty())

        val closedShort = tracker.onStateChanged(false, "unknown_source", t0 + 999L)
        assertTrue(closedShort.isEmpty())

        assertTrue(tracker.onStateChanged(true, "custom_driver", t0 + 2_000L).isEmpty())
        val closedValid = tracker.stop(t0 + 12_000L)
        assertEquals(1, closedValid.size)
        assertEquals("broadcast", closedValid[0].source)
        assertEquals(10_000L, closedValid[0].endMs - closedValid[0].startMs)
    }
}
