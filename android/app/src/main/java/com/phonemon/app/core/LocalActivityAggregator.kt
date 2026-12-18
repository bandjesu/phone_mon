package com.phonemon.app.core

/**
 * Aggregates local 7-day telemetry into hardcoded 15-minute buckets and per-day totals
 * for the local Activity UI. Excludes tamper, check-in, and media title/artist details.
 */
object LocalActivityAggregator {
    const val BUCKET_MINUTES = 15
    const val BUCKET_MS = BUCKET_MINUTES * 60L * 1000L
    const val BUCKETS_PER_DAY = 24 * 60 / BUCKET_MINUTES // 96

    data class QuarterHourBucket(
        val startMs: Long,
        val endMs: Long,
        val screenMs: Long,
        val pipMs: Long,
        val lockedMediaMs: Long
    )

    data class AppTotal(
        val packageName: String,
        val appLabel: String,
        val durationMs: Long
    )

    data class DayActivitySummary(
        val dayStartMs: Long,
        val dayEndMs: Long,
        val totalScreenMs: Long,
        val totalForegroundMs: Long,
        val totalPipMs: Long,
        val totalLockedMediaMs: Long,
        val buckets: List<QuarterHourBucket>,
        val appTotals: List<AppTotal>
    )

    private data class Interval(val start: Long, val end: Long)

    fun summarizeDay(
        dayStartMs: Long,
        dayEndMs: Long,
        appSessions: List<AppSessionRecord>,
        pipSessions: List<PipSessionRecord>,
        lockedMediaSessions: List<MediaSessionRecord>
    ): DayActivitySummary {
        if (dayEndMs <= dayStartMs) {
            return DayActivitySummary(
                dayStartMs = dayStartMs,
                dayEndMs = dayEndMs,
                totalScreenMs = 0L,
                totalForegroundMs = 0L,
                totalPipMs = 0L,
                totalLockedMediaMs = 0L,
                buckets = emptyList(),
                appTotals = emptyList()
            )
        }

        val screenRaw = mutableListOf<Interval>()
        val fgRaw = mutableListOf<Interval>()
        val perPkgRaw = mutableMapOf<String, MutableList<Interval>>()
        val pkgLabels = mutableMapOf<String, String>()

        for (s in appSessions) {
            val iv = clip(s.startMs, s.endMs, dayStartMs, dayEndMs) ?: continue
            if (s.category == "foreground") {
                fgRaw.add(iv)
                screenRaw.add(iv)
                if (s.packageName.isNotBlank()) {
                    perPkgRaw.getOrPut(s.packageName) { mutableListOf() }.add(iv)
                    if (s.appLabel.isNotBlank()) {
                        pkgLabels[s.packageName] = s.appLabel
                    }
                }
            } else if (s.category == "screen_on") {
                screenRaw.add(iv)
            }
        }

        val pipRaw = pipSessions.mapNotNull { clip(it.startMs, it.endMs, dayStartMs, dayEndMs) }
        val lockedRaw = lockedMediaSessions
            .filter { it.screenState == "locked" }
            .mapNotNull { clip(it.startMs, it.endMs, dayStartMs, dayEndMs) }

        val screenUnion = mergeIntervals(screenRaw)
        val fgUnion = mergeIntervals(fgRaw)
        val pipUnion = mergeIntervals(pipRaw)
        val lockedUnion = mergeIntervals(lockedRaw)

        val buckets = mutableListOf<QuarterHourBucket>()
        var cursor = dayStartMs
        while (cursor < dayEndMs) {
            val next = minOf(cursor + BUCKET_MS, dayEndMs)
            buckets.add(
                QuarterHourBucket(
                    startMs = cursor,
                    endMs = next,
                    screenMs = overlapTotal(screenUnion, cursor, next),
                    pipMs = overlapTotal(pipUnion, cursor, next),
                    lockedMediaMs = overlapTotal(lockedUnion, cursor, next)
                )
            )
            cursor = next
        }

        val appTotals = perPkgRaw.map { (pkg, rawList) ->
            val dur = totalDuration(mergeIntervals(rawList))
            AppTotal(
                packageName = pkg,
                appLabel = pkgLabels[pkg]?.takeIf { it.isNotBlank() } ?: pkg,
                durationMs = dur
            )
        }
            .filter { it.durationMs > 0L }
            .sortedWith(compareByDescending<AppTotal> { it.durationMs }.thenBy { it.appLabel.lowercase() })

        return DayActivitySummary(
            dayStartMs = dayStartMs,
            dayEndMs = dayEndMs,
            totalScreenMs = totalDuration(screenUnion),
            totalForegroundMs = totalDuration(fgUnion),
            totalPipMs = totalDuration(pipUnion),
            totalLockedMediaMs = totalDuration(lockedUnion),
            buckets = buckets,
            appTotals = appTotals
        )
    }

    fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return "0m"
        val totalMin = (durationMs + 30_000L) / 60_000L
        if (totalMin == 0L) return "<1m"
        if (totalMin <= 59L) return "${totalMin}m"
        val days = totalMin / 1440L
        val hours = (totalMin % 1440L) / 60L
        val mins = totalMin % 60L
        val parts = mutableListOf<String>()
        if (days > 0L) parts.add("${days}d")
        if (hours > 0L) parts.add("${hours}h")
        if (mins > 0L) parts.add("${mins}m")
        return parts.joinToString(" ")
    }

    private fun clip(startMs: Long, endMs: Long, winStart: Long, winEnd: Long): Interval? {
        val s = maxOf(startMs, winStart)
        val e = minOf(endMs, winEnd)
        return if (e > s) Interval(s, e) else null
    }

    private fun mergeIntervals(raw: List<Interval>): List<Interval> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedWith(compareBy<Interval> { it.start }.thenBy { it.end })
        val merged = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val cur = sorted[i]
            val last = merged[merged.size - 1]
            if (cur.start <= last.end) {
                if (cur.end > last.end) {
                    merged[merged.size - 1] = Interval(last.start, cur.end)
                }
            } else {
                merged.add(cur)
            }
        }
        return merged
    }

    private fun totalDuration(merged: List<Interval>): Long {
        var sum = 0L
        for (iv in merged) {
            sum += (iv.end - iv.start)
        }
        return sum
    }

    private fun overlapTotal(merged: List<Interval>, winStart: Long, winEnd: Long): Long {
        var sum = 0L
        for (iv in merged) {
            if (iv.end <= winStart) continue
            if (iv.start >= winEnd) break
            val s = maxOf(iv.start, winStart)
            val e = minOf(iv.end, winEnd)
            if (e > s) sum += (e - s)
        }
        return sum
    }
}
