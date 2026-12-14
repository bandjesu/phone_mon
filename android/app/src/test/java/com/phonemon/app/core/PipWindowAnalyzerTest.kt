package com.phonemon.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PipWindowAnalyzerTest {
    private val screenW = 1080
    private val screenH = 2400
    private val hourMs = 60 * 60 * 1000L

    @Test
    fun detectsExplicitPipFlagOverWhatsapp() {
        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 2400,
                isInPictureInPictureMode = false
            ),
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.netflix.mediaclient",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 500, top = 1600, right = 1040, bottom = 1920,
                isInPictureInPictureMode = true
            )
        )

        val state = PipWindowAnalyzer.detect(screenW, screenH, windows)
        assertNotNull(state)
        assertEquals("com.netflix.mediaclient", state!!.pipPackage)
        assertEquals("com.whatsapp", state.underPackage)
    }

    @Test
    fun detectsFloatingPipByGeometryWhenOemOmitsFlag() {
        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 2300,
                isInPictureInPictureMode = false
            ),
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.google.android.youtube",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 520, top = 1500, right = 1040, bottom = 1800,
                isInPictureInPictureMode = false
            )
        )

        val state = PipWindowAnalyzer.detect(screenW, screenH, windows)
        assertNotNull(state)
        assertEquals("com.google.android.youtube", state!!.pipPackage)
        assertEquals("com.whatsapp", state.underPackage)
    }

    @Test
    fun rejectsSixtyFortySplitScreenWithoutOverlap() {
        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 1440,
                isInPictureInPictureMode = false
            ),
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.google.android.youtube",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 1440, right = 1080, bottom = 2400,
                isInPictureInPictureMode = false
            )
        )

        assertNull(PipWindowAnalyzer.detect(screenW, screenH, windows))
    }

    @Test
    fun rejectsFloatingWindowWithInsufficientOverlap() {
        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 1500,
                isInPictureInPictureMode = false
            ),
            // 50% overlaps com.whatsapp (1300..1500 out of 1300..1700), below the 80% threshold.
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.google.android.youtube",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 500, top = 1300, right = 1000, bottom = 1700,
                isInPictureInPictureMode = false
            )
        )

        assertNull(PipWindowAnalyzer.detect(screenW, screenH, windows))
    }

    @Test
    fun rejectsRawUiTitlesAndInvalidPackageNames() {
        assertFalse(PipWindowAnalyzer.isValidPackageName("YouTube"))
        assertFalse(PipWindowAnalyzer.isValidPackageName("Settings - Wi-Fi"))
        assertFalse(PipWindowAnalyzer.isValidPackageName("android"))
        assertFalse(PipWindowAnalyzer.isValidPackageName(""))
        assertTrue(PipWindowAnalyzer.isValidPackageName("com.google.android.youtube"))
        assertTrue(PipWindowAnalyzer.isValidPackageName("org.mozilla.firefox_beta"))

        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 2400,
                isInPictureInPictureMode = false
            ),
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "YouTube",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 500, top = 1600, right = 1040, bottom = 1920,
                isInPictureInPictureMode = true
            )
        )
        assertNull(PipWindowAnalyzer.detect(screenW, screenH, windows))
    }

    @Test
    fun ignoresPermissionControllerDialogs() {
        for (pkg in listOf("com.google.android.permissioncontroller", "com.android.permissioncontroller")) {
            val windows = listOf(
                PipWindowAnalyzer.WindowSnapshot(
                    packageName = "com.whatsapp",
                    windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                    left = 0, top = 0, right = 1080, bottom = 2400,
                    isInPictureInPictureMode = false
                ),
                PipWindowAnalyzer.WindowSnapshot(
                    packageName = pkg,
                    windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                    left = 100, top = 800, right = 980, bottom = 1400,
                    isInPictureInPictureMode = false
                )
            )
            assertNull(PipWindowAnalyzer.detect(screenW, screenH, windows))
        }
    }

    @Test
    fun returnsNullForSingleFullScreenApp() {
        val windows = listOf(
            PipWindowAnalyzer.WindowSnapshot(
                packageName = "com.whatsapp",
                windowType = PipWindowAnalyzer.TYPE_APPLICATION,
                left = 0, top = 0, right = 1080, bottom = 2400,
                isInPictureInPictureMode = false
            )
        )
        assertNull(PipWindowAnalyzer.detect(screenW, screenH, windows))
    }

    @Test
    fun trackerEmitsCompletedPipIntervals() {
        val tracker = PipSessionTracker { pkg ->
            if (pkg == "com.netflix.mediaclient") "Netflix" else "WhatsApp"
        }
        val t0 = 1_700_000_000_000L
        val pipState = PipWindowAnalyzer.PipState("com.netflix.mediaclient", "com.whatsapp")

        assertTrue(tracker.onSnapshot(pipState, t0).isEmpty())
        // Repeated identical state does not emit prematurely.
        assertTrue(tracker.onSnapshot(pipState, t0 + 30_000).isEmpty())

        val completed = tracker.onSnapshot(null, t0 + 180_000)
        assertEquals(1, completed.size)
        assertEquals("Netflix", completed[0].pipAppLabel)
        assertEquals("WhatsApp", completed[0].underAppLabel)
        assertEquals(180_000L, completed[0].endMs - completed[0].startMs)
        assertEquals("accessibility", completed[0].source)
    }

    @Test
    fun trackerCheckpointSplitsWithoutLossOrDoubleCount() {
        val tracker = PipSessionTracker()
        val t0 = 1_700_000_000_000L
        val pipState = PipWindowAnalyzer.PipState("com.google.android.youtube", "com.whatsapp")

        tracker.onSnapshot(pipState, t0)

        // Sub-second checkpoint emits nothing and keeps original startMs.
        assertTrue(tracker.checkpoint(t0 + 500L).isEmpty())

        val cp1 = tracker.checkpoint(t0 + 60_000L)
        assertEquals(1, cp1.size)
        assertEquals(t0, cp1[0].startMs)
        assertEquals(t0 + 60_000L, cp1[0].endMs)

        val cp2 = tracker.checkpoint(t0 + 150_000L)
        assertEquals(1, cp2.size)
        assertEquals(t0 + 60_000L, cp2[0].startMs)
        assertEquals(t0 + 150_000L, cp2[0].endMs)

        val finalFlush = tracker.flush(t0 + 200_000L)
        assertEquals(1, finalFlush.size)
        assertEquals(t0 + 150_000L, finalFlush[0].startMs)
        assertEquals(t0 + 200_000L, finalFlush[0].endMs)

        val total = (cp1 + cp2 + finalFlush).sumOf { it.endMs - it.startMs }
        assertEquals(200_000L, total)
    }

    @Test
    fun trackerSplitsSessionsExceeding23Hours() {
        val tracker = PipSessionTracker()
        val t0 = 1_700_000_000_000L
        val pipState = PipWindowAnalyzer.PipState("com.google.android.youtube", "com.whatsapp")

        tracker.onSnapshot(pipState, t0)
        val chunks = tracker.flush(t0 + 26 * hourMs)
        assertEquals(2, chunks.size)
        assertEquals(23 * hourMs, chunks[0].endMs - chunks[0].startMs)
        assertEquals(3 * hourMs, chunks[1].endMs - chunks[1].startMs)
        assertEquals(chunks[0].endMs, chunks[1].startMs)
        assertNotEquals(chunks[0].id, chunks[1].id)
    }
}
