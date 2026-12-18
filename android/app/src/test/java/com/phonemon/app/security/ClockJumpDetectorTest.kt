package com.phonemon.app.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockJumpDetectorTest {
    @Test
    fun establishesBaselineOnFirstRun() {
        val res = ClockJumpDetector.evaluate(
            previous = null,
            wallNowMs = 1_700_000_000_000L,
            elapsedNowMs = 50_000L,
            bootCount = 2
        )
        assertTrue(res is ClockJumpDetector.CheckResult.Ok)
        val ok = res as ClockJumpDetector.CheckResult.Ok
        assertEquals(ClockJumpDetector.Baseline(1_700_000_000_000L, 50_000L, 2), ok.nextBaseline)
    }

    @Test
    fun allowsNormalClockProgressionWithinFiveMinutes() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 100_000L,
            bootCount = 3
        )
        // 15 minutes later with 20s NTP adjustment.
        val res = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 15 * 60 * 1000L + 20_000L,
            elapsedNowMs = base.elapsedMs + 15 * 60 * 1000L,
            bootCount = 3
        )
        assertTrue(res is ClockJumpDetector.CheckResult.Ok)
    }

    @Test
    fun respectsExactFiveMinuteDriftBoundary() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 100_000L,
            bootCount = 3
        )
        val elapsedDelta = 60_000L
        val expectedWall = base.wallMs + elapsedDelta

        val exactForward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = expectedWall + 300_000L,
            elapsedNowMs = base.elapsedMs + elapsedDelta,
            bootCount = 3
        )
        assertTrue(exactForward is ClockJumpDetector.CheckResult.Ok)

        val overForward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = expectedWall + 300_001L,
            elapsedNowMs = base.elapsedMs + elapsedDelta,
            bootCount = 3
        )
        assertTrue(overForward is ClockJumpDetector.CheckResult.JumpDetected)
        assertEquals(300_001L, (overForward as ClockJumpDetector.CheckResult.JumpDetected).driftMs)
        assertEquals("PhoneMon detected a wall-clock jump (forward by 300s).", overForward.reason)

        val exactBackward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = expectedWall - 300_000L,
            elapsedNowMs = base.elapsedMs + elapsedDelta,
            bootCount = 3
        )
        assertTrue(exactBackward is ClockJumpDetector.CheckResult.Ok)

        val overBackward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = expectedWall - 300_001L,
            elapsedNowMs = base.elapsedMs + elapsedDelta,
            bootCount = 3
        )
        assertTrue(overBackward is ClockJumpDetector.CheckResult.JumpDetected)
        assertEquals(-300_001L, (overBackward as ClockJumpDetector.CheckResult.JumpDetected).driftMs)
        assertEquals("PhoneMon detected a wall-clock jump (backward by 300s).", overBackward.reason)
    }

    @Test
    fun detectsForwardAndBackwardWallClockJumpsExceedingFiveMinutes() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 100_000L,
            bootCount = 3
        )

        val forward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 60_000L + 6 * 60 * 1000L,
            elapsedNowMs = base.elapsedMs + 60_000L,
            bootCount = 3
        )
        assertTrue(forward is ClockJumpDetector.CheckResult.JumpDetected)
        assertEquals(
            "PhoneMon detected a wall-clock jump (forward by 360s).",
            (forward as ClockJumpDetector.CheckResult.JumpDetected).reason
        )

        val backward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 60_000L - 10 * 60 * 1000L,
            elapsedNowMs = base.elapsedMs + 60_000L,
            bootCount = 3
        )
        assertTrue(backward is ClockJumpDetector.CheckResult.JumpDetected)
        assertEquals(
            "PhoneMon detected a wall-clock jump (backward by 600s).",
            (backward as ClockJumpDetector.CheckResult.JumpDetected).reason
        )
    }

    @Test
    fun supportsBootCountUnavailableFallback() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 200_000L,
            bootCount = -1
        )
        val ok = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 60_000L,
            elapsedNowMs = base.elapsedMs + 60_000L,
            bootCount = -1
        )
        assertTrue(ok is ClockJumpDetector.CheckResult.Ok)

        val jump = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 60_000L + 400_000L,
            elapsedNowMs = base.elapsedMs + 60_000L,
            bootCount = -1
        )
        assertTrue(jump is ClockJumpDetector.CheckResult.JumpDetected)
    }

    @Test
    fun detectsRebootViaElapsedTimeResetWhenBootCountUnavailable() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 5_000_000L,
            bootCount = -1
        )
        val afterReboot = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 2 * 60 * 60 * 1000L,
            elapsedNowMs = 30_000L,
            bootCount = -1
        )
        assertTrue(afterReboot is ClockJumpDetector.CheckResult.Ok)
    }

    @Test
    fun resetsBaselineWithoutFalseAlertAcrossReboots() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 5_000_000L,
            bootCount = 3
        )
        val afterReboot = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 2 * 60 * 60 * 1000L,
            elapsedNowMs = 30_000L,
            bootCount = 4
        )
        assertTrue(afterReboot is ClockJumpDetector.CheckResult.Ok)
    }

    @Test
    fun detectsBackwardWallClockJumpAcrossReboot() {
        val base = ClockJumpDetector.Baseline(
            wallMs = 1_700_000_000_000L,
            elapsedMs = 5_000_000L,
            bootCount = 3
        )
        // Exact 5-minute backward boundary across reboot is allowed.
        val atBoundary = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs - 300_000L,
            elapsedNowMs = 30_000L,
            bootCount = 4
        )
        assertTrue(atBoundary is ClockJumpDetector.CheckResult.Ok)

        // Exceeding 5 minutes backward across reboot triggers a jump alert.
        val backwardAcrossReboot = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs - 300_001L,
            elapsedNowMs = 30_000L,
            bootCount = 4
        )
        assertTrue(backwardAcrossReboot is ClockJumpDetector.CheckResult.JumpDetected)
        val detected = backwardAcrossReboot as ClockJumpDetector.CheckResult.JumpDetected
        assertEquals(-300_001L, detected.driftMs)
        assertEquals("PhoneMon detected a wall-clock jump (backward by 300s).", detected.reason)
        assertEquals(ClockJumpDetector.Baseline(base.wallMs - 300_001L, 30_000L, 4), detected.nextBaseline)
    }
}
