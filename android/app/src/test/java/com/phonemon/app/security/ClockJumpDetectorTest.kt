package com.phonemon.app.security

import org.junit.Assert.assertTrue
import org.junit.Test

class ClockJumpDetectorTest {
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
        assertTrue((forward as ClockJumpDetector.CheckResult.JumpDetected).reason.contains("forward"))

        val backward = ClockJumpDetector.evaluate(
            previous = base,
            wallNowMs = base.wallMs + 60_000L - 10 * 60 * 1000L,
            elapsedNowMs = base.elapsedMs + 60_000L,
            bootCount = 3
        )
        assertTrue(backward is ClockJumpDetector.CheckResult.JumpDetected)
        assertTrue((backward as ClockJumpDetector.CheckResult.JumpDetected).reason.contains("backward"))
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
}
