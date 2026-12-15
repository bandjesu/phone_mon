package com.phonemon.app.core

/**
 * Pure analyzer that detects picture-in-picture windows from AccessibilityWindowInfo snapshots.
 */
object PipWindowAnalyzer {
    // Matches AccessibilityWindowInfo.TYPE_APPLICATION.
    const val TYPE_APPLICATION = 1

    private const val MIN_PIP_AREA_RATIO = 0.03
    private const val MAX_PIP_AREA_RATIO = 0.45
    private const val MIN_UNDER_AREA_RATIO = 0.55
    private const val MIN_PIP_OVERLAP_RATIO = 0.80
    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

    data class WindowSnapshot(
        val packageName: String,
        val windowType: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val isInPictureInPictureMode: Boolean
    ) {
        fun area(): Long {
            val w = (right - left).coerceAtLeast(0).toLong()
            val h = (bottom - top).coerceAtLeast(0).toLong()
            return w * h
        }
    }

    data class PipState(
        val pipPackage: String,
        val underPackage: String
    )

    fun isValidPackageName(name: String): Boolean {
        return PACKAGE_NAME_REGEX.matches(name)
    }

    fun detect(
        screenWidthPx: Int,
        screenHeightPx: Int,
        windows: List<WindowSnapshot>,
        ignoredPackages: Set<String> = DEFAULT_IGNORED_PACKAGES
    ): PipState? {
        if (screenWidthPx <= 0 || screenHeightPx <= 0 || windows.isEmpty()) return null
        val screenArea = screenWidthPx.toLong() * screenHeightPx.toLong()
        if (screenArea <= 0L) return null

        val appWindows = windows.filter {
            it.windowType == TYPE_APPLICATION &&
                isValidPackageName(it.packageName) &&
                !ignoredPackages.contains(it.packageName) &&
                it.area() > 0L
        }
        if (appWindows.isEmpty()) return null

        // Primary signal: explicit Android PiP flag on AccessibilityWindowInfo.
        val explicitPip = appWindows.firstOrNull { it.isInPictureInPictureMode }
        if (explicitPip != null) {
            val under = appWindows
                .filter { it.packageName != explicitPip.packageName }
                .maxByOrNull { it.area() }
            return PipState(
                pipPackage = explicitPip.packageName,
                underPackage = under?.packageName ?: ""
            )
        }

        // Fallback signal: small floating window overlapping a large application window.
        val largest = appWindows.maxByOrNull { it.area() } ?: return null
        val largestRatio = largest.area().toDouble() / screenArea.toDouble()
        if (largestRatio < MIN_UNDER_AREA_RATIO) return null

        val floatingPip = appWindows
            .filter { it.packageName != largest.packageName }
            .firstOrNull { win ->
                val ratio = win.area().toDouble() / screenArea.toDouble()
                ratio in MIN_PIP_AREA_RATIO..MAX_PIP_AREA_RATIO &&
                    overlapRatio(win, largest) >= MIN_PIP_OVERLAP_RATIO
            } ?: return null

        return PipState(
            pipPackage = floatingPip.packageName,
            underPackage = largest.packageName
        )
    }

    private fun overlapRatio(floating: WindowSnapshot, under: WindowSnapshot): Double {
        val floatingArea = floating.area()
        if (floatingArea <= 0L) return 0.0
        val interLeft = maxOf(floating.left, under.left)
        val interTop = maxOf(floating.top, under.top)
        val interRight = minOf(floating.right, under.right)
        val interBottom = minOf(floating.bottom, under.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0).toLong()
        val interH = (interBottom - interTop).coerceAtLeast(0).toLong()
        return (interW * interH).toDouble() / floatingArea.toDouble()
    }

    val DEFAULT_IGNORED_PACKAGES = setOf(
        "com.android.systemui",
        "android",
        "com.google.android.permissioncontroller",
        "com.android.permissioncontroller"
    )
}

/**
 * Stateful tracker that converts PipWindowAnalyzer snapshots into completed PipSessionRecord intervals.
 */
class PipSessionTracker(
    private val labelResolver: (String) -> String = { it }
) {
    private var activeState: PipWindowAnalyzer.PipState? = null
    private var activeStartMs: Long = 0L

    fun onSnapshot(state: PipWindowAnalyzer.PipState?, nowMs: Long): List<PipSessionRecord> {
        if (state == activeState) {
            if (state != null && nowMs < activeStartMs) {
                activeStartMs = nowMs
            }
            return emptyList()
        }
        val completed = flush(nowMs)
        if (state != null) {
            activeState = state
            activeStartMs = nowMs
        }
        return completed
    }

    fun checkpoint(nowMs: Long): List<PipSessionRecord> {
        val current = activeState ?: return emptyList()
        val start = activeStartMs
        if (nowMs < start) {
            activeStartMs = nowMs
            return emptyList()
        }
        if (nowMs - start < MIN_DURATION_MS) return emptyList()
        val records = buildRecords(current, start, nowMs)
        activeStartMs = nowMs
        return records
    }

    fun flush(nowMs: Long): List<PipSessionRecord> {
        val current = activeState ?: return emptyList()
        val start = activeStartMs
        activeState = null
        activeStartMs = 0L
        return buildRecords(current, start, nowMs)
    }

    private fun buildRecords(
        state: PipWindowAnalyzer.PipState,
        startMs: Long,
        endMs: Long
    ): List<PipSessionRecord> {
        if (endMs <= startMs) return emptyList()
        val durationMs = endMs - startMs
        if (durationMs < MIN_DURATION_MS || durationMs > MAX_SPAN_MS) return emptyList()
        val pipLabel = labelResolver(state.pipPackage)
        val underLabel = if (state.underPackage.isBlank()) "" else labelResolver(state.underPackage)
        val out = mutableListOf<PipSessionRecord>()
        var chunkStart = startMs
        while (chunkStart < endMs) {
            val chunkEnd = minOf(chunkStart + MAX_SESSION_MS, endMs)
            if (chunkEnd - chunkStart >= MIN_DURATION_MS) {
                out.add(
                    PipSessionRecord(
                        id = UsageEventParser.deterministicId(
                            "pip|${state.pipPackage}|${state.underPackage}|$chunkStart|$chunkEnd"
                        ),
                        pipPackage = state.pipPackage,
                        pipAppLabel = pipLabel,
                        underPackage = state.underPackage,
                        underAppLabel = underLabel,
                        startMs = chunkStart,
                        endMs = chunkEnd,
                        source = "accessibility"
                    )
                )
            }
            chunkStart = chunkEnd
        }
        return out
    }

    companion object {
        const val MAX_SPAN_MS = UsageEventParser.MAX_SPAN_MS
        private const val MIN_DURATION_MS = 1_000L
        private const val MAX_SESSION_MS = 23 * 60 * 60 * 1000L
    }
}
