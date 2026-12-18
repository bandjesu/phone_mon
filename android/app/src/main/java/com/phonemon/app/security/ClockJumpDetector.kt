package com.phonemon.app.security

import kotlin.math.abs

/**
 * Pure detector for manual wall-clock jumps using monotonic elapsedRealtime as a reference.
 */
object ClockJumpDetector {
    const val MAX_ALLOWED_DRIFT_MS = 5L * 60L * 1000L

    data class Baseline(
        val wallMs: Long,
        val elapsedMs: Long,
        val bootCount: Int
    )

    sealed class CheckResult {
        data class Ok(val nextBaseline: Baseline) : CheckResult()
        data class JumpDetected(
            val driftMs: Long,
            val reason: String,
            val nextBaseline: Baseline
        ) : CheckResult()
    }

    fun evaluate(
        previous: Baseline?,
        wallNowMs: Long,
        elapsedNowMs: Long,
        bootCount: Int,
        maxDriftMs: Long = MAX_ALLOWED_DRIFT_MS
    ): CheckResult {
        val next = Baseline(wallMs = wallNowMs, elapsedMs = elapsedNowMs, bootCount = bootCount)
        if (previous == null || previous.wallMs <= 0L || previous.elapsedMs < 0L) {
            return CheckResult.Ok(next)
        }
        // Reset baseline across device reboots where elapsedRealtime restarts, but still detect backward wall-clock jumps.
        val rebooted = (bootCount >= 0 && previous.bootCount >= 0 && bootCount != previous.bootCount) ||
            elapsedNowMs < previous.elapsedMs
        if (rebooted) {
            if (wallNowMs < previous.wallMs - maxDriftMs) {
                val driftMs = wallNowMs - previous.wallMs
                val absSec = abs(driftMs) / 1000L
                return CheckResult.JumpDetected(
                    driftMs = driftMs,
                    reason = "PhoneMon detected a wall-clock jump (backward by ${absSec}s).",
                    nextBaseline = next
                )
            }
            return CheckResult.Ok(next)
        }

        val elapsedDelta = elapsedNowMs - previous.elapsedMs
        val expectedWallMs = previous.wallMs + elapsedDelta
        val driftMs = wallNowMs - expectedWallMs
        if (abs(driftMs) > maxDriftMs) {
            val direction = if (driftMs > 0L) "forward" else "backward"
            val absSec = abs(driftMs) / 1000L
            return CheckResult.JumpDetected(
                driftMs = driftMs,
                reason = "PhoneMon detected a wall-clock jump ($direction by ${absSec}s).",
                nextBaseline = next
            )
        }
        return CheckResult.Ok(next)
    }
}
