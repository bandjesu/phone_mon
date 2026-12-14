package com.phonemon.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionTrackerTest {
    private val t0 = 1_700_000_000_000L
    private val hourMs = 60 * 60 * 1000L

    @Test
    fun splitsPlaybackAcrossScreenLockAndEarphoneRouting() {
        val tracker = MediaSessionTracker { pkg ->
            if (pkg == "com.spotify.music") "Spotify" else pkg
        }

        // Start Spotify with screen unlocked on speaker.
        tracker.onScreenStateChanged(isLocked = false, nowMs = t0)
        tracker.onAudioOutputChanged("speaker", nowMs = t0)
        assertTrue(tracker.onActivePlayingPackagesChanged(setOf("com.spotify.music"), t0).isEmpty())

        // Connect Bluetooth earphones after 60s.
        val afterBt = tracker.onAudioOutputChanged("earphones_bt", t0 + 60_000)
        assertEquals(1, afterBt.size)
        assertEquals("screen_on", afterBt[0].screenState)
        assertEquals("speaker", afterBt[0].audioOutput)
        assertEquals(60_000L, afterBt[0].endMs - afterBt[0].startMs)

        // Lock phone after another 30s.
        val afterLock = tracker.onScreenStateChanged(isLocked = true, t0 + 90_000)
        assertEquals(1, afterLock.size)
        assertEquals("screen_on", afterLock[0].screenState)
        assertEquals("earphones_bt", afterLock[0].audioOutput)
        assertEquals(30_000L, afterLock[0].endMs - afterLock[0].startMs)

        // Stop playback after 15 minutes of locked listening.
        val afterStop = tracker.onActivePlayingPackagesChanged(emptySet(), t0 + 990_000)
        assertEquals(1, afterStop.size)
        assertEquals("locked", afterStop[0].screenState)
        assertEquals("earphones_bt", afterStop[0].audioOutput)
        assertEquals("Spotify", afterStop[0].appLabel)
        assertEquals(900_000L, afterStop[0].endMs - afterStop[0].startMs)
    }

    @Test
    fun flushOpenSessionsAdvancesStartWithoutLossOrDoubleCount() {
        val tracker = MediaSessionTracker()
        tracker.onScreenStateChanged(isLocked = true, nowMs = t0)
        tracker.onAudioOutputChanged("earphones_wired", nowMs = t0)
        tracker.onActivePlayingPackagesChanged(setOf("com.spotify.music"), t0)

        // Sub-second flush emits nothing and retains original startMs.
        assertTrue(tracker.flushOpenSessions(t0 + 400L).isEmpty())

        val flush1 = tracker.flushOpenSessions(t0 + 30_000L)
        assertEquals(1, flush1.size)
        assertEquals(t0, flush1[0].startMs)
        assertEquals(t0 + 30_000L, flush1[0].endMs)

        val flush2 = tracker.flushOpenSessions(t0 + 90_000L)
        assertEquals(1, flush2.size)
        assertEquals(t0 + 30_000L, flush2[0].startMs)
        assertEquals(t0 + 90_000L, flush2[0].endMs)

        val stopped = tracker.stopAll(t0 + 120_000L)
        assertEquals(1, stopped.size)
        assertEquals(t0 + 90_000L, stopped[0].startMs)
        assertEquals(t0 + 120_000L, stopped[0].endMs)

        // Subsequent stopAll emits nothing because active sessions were cleared.
        assertTrue(tracker.stopAll(t0 + 180_000L).isEmpty())
    }

    @Test
    fun splitsLongMediaSessionsExceeding23Hours() {
        val tracker = MediaSessionTracker()
        tracker.onActivePlayingPackagesChanged(setOf("com.podcast.app"), t0)

        val chunks = tracker.flushOpenSessions(t0 + 25 * hourMs)
        assertEquals(2, chunks.size)
        assertEquals(23 * hourMs, chunks[0].endMs - chunks[0].startMs)
        assertEquals(2 * hourMs, chunks[1].endMs - chunks[1].startMs)
        assertEquals(chunks[0].endMs, chunks[1].startMs)
        assertNotEquals(chunks[0].id, chunks[1].id)

        val stopped = tracker.stopAll(t0 + 26 * hourMs)
        assertEquals(1, stopped.size)
        assertEquals(t0 + 25 * hourMs, stopped[0].startMs)
        assertEquals(t0 + 26 * hourMs, stopped[0].endMs)
    }

    @Test
    fun normalizesAudioOutputValues() {
        val cases = mapOf(
            "earphones_bt" to "earphones_bt",
            "earphones_wired" to "earphones_wired",
            "speaker" to "speaker",
            "other" to "other",
            "hdmi" to "other",
            "" to "other"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, MediaSessionTracker.normalizeAudioOutput(input))
        }
    }
}
