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
}
