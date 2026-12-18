package com.phonemon.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalActivityAggregatorTest {
    private val dayStart = 1_700_000_000_000L
    private val minMs = 60_000L
    private val dayEnd = dayStart + 24 * 60 * minMs

    @Test
    fun aggregatesQuarterHourBucketsAndPerDayTotalsWithoutDoubleCounting() {
        val apps = listOf(
            // Overlapping foreground chunks for WhatsApp (0..10m and 5..15m -> union 15m).
            AppSessionRecord("a1", "com.whatsapp", "WhatsApp", dayStart, dayStart + 10 * minMs, "foreground"),
            AppSessionRecord("a2", "com.whatsapp", "WhatsApp", dayStart + 5 * minMs, dayStart + 15 * minMs, "foreground"),
            // YouTube from 15..35m (20m across bucket 1 and bucket 2).
            AppSessionRecord("a3", "com.google.android.youtube", "YouTube", dayStart + 15 * minMs, dayStart + 35 * minMs, "foreground"),
            // Screen on with no foreground app from 35..40m (+5m screen only).
            AppSessionRecord("s1", "android", "Screen", dayStart + 35 * minMs, dayStart + 40 * minMs, "screen_on")
        )
        val pips = listOf(
            PipSessionRecord("p1", "com.netflix.mediaclient", "Netflix", "com.whatsapp", "WhatsApp", dayStart + 2 * minMs, dayStart + 12 * minMs, "accessibility")
        )
        val media = listOf(
            // Locked media (counted).
            MediaSessionRecord("m1", "com.spotify.music", "Spotify", dayStart + 60 * minMs, dayStart + 70 * minMs, "locked", "earphones_bt", "Secret Title", "Secret Artist"),
            // Unlocked media (ignored for locked media total).
            MediaSessionRecord("m2", "com.spotify.music", "Spotify", dayStart + 70 * minMs, dayStart + 80 * minMs, "screen_on", "speaker")
        )

        val summary = LocalActivityAggregator.summarizeDay(dayStart, dayEnd, apps, pips, media)

        assertEquals(96, summary.buckets.size)
        assertEquals(40 * minMs, summary.totalScreenMs)
        assertEquals(35 * minMs, summary.totalForegroundMs)
        assertEquals(10 * minMs, summary.totalPipMs)
        assertEquals(10 * minMs, summary.totalLockedMediaMs)

        // Bucket 0 (0..15m): 15m screen, 10m PiP
        assertEquals(15 * minMs, summary.buckets[0].screenMs)
        assertEquals(10 * minMs, summary.buckets[0].pipMs)
        // Bucket 1 (15..30m): 15m screen
        assertEquals(15 * minMs, summary.buckets[1].screenMs)
        // Bucket 2 (30..45m): 10m screen (5m YouTube + 5m screen_on)
        assertEquals(10 * minMs, summary.buckets[2].screenMs)
        // Bucket 4 (60..75m): 10m locked media
        assertEquals(10 * minMs, summary.buckets[4].lockedMediaMs)

        // Individual app totals sorted descending: YouTube (20m), WhatsApp (15m).
        assertEquals(2, summary.appTotals.size)
        assertEquals("YouTube", summary.appTotals[0].appLabel)
        assertEquals(20 * minMs, summary.appTotals[0].durationMs)
        assertEquals("WhatsApp", summary.appTotals[1].appLabel)
        assertEquals(15 * minMs, summary.appTotals[1].durationMs)
    }

    @Test
    fun formatsDurationsConcisely() {
        assertEquals("0m", LocalActivityAggregator.formatDuration(0L))
        assertEquals("<1m", LocalActivityAggregator.formatDuration(10_000L))
        assertEquals("15m", LocalActivityAggregator.formatDuration(15 * minMs))
        assertEquals("2h", LocalActivityAggregator.formatDuration(120 * minMs))
        assertEquals("1h 25m", LocalActivityAggregator.formatDuration(85 * minMs))
        assertEquals("6h 19m", LocalActivityAggregator.formatDuration(379 * minMs))
        assertEquals("1d", LocalActivityAggregator.formatDuration(1440 * minMs))
        assertEquals("1d 5m", LocalActivityAggregator.formatDuration(1445 * minMs))
        assertEquals("1d 1h 5m", LocalActivityAggregator.formatDuration(1505 * minMs))
    }

    @Test
    fun returnsEmptySummaryWhenDayEndIsNotAfterDayStart() {
        val apps = listOf(
            AppSessionRecord("a1", "com.whatsapp", "WhatsApp", dayStart, dayStart + 10 * minMs, "foreground")
        )
        for (invalidEnd in listOf(dayStart, dayStart - minMs)) {
            val summary = LocalActivityAggregator.summarizeDay(dayStart, invalidEnd, apps, emptyList(), emptyList())
            assertEquals(0L, summary.totalScreenMs)
            assertEquals(0L, summary.totalForegroundMs)
            assertEquals(0L, summary.totalPipMs)
            assertEquals(0L, summary.totalLockedMediaMs)
            assertEquals(0, summary.buckets.size)
            assertEquals(0, summary.appTotals.size)
        }
    }

    @Test
    fun clipsCrossMidnightSessionsToDayBounds() {
        val apps = listOf(
            // Starts 10m before midnight and ends 20m after midnight -> 20m inside day.
            AppSessionRecord("a1", "com.whatsapp", "WhatsApp", dayStart - 10 * minMs, dayStart + 20 * minMs, "foreground"),
            // Starts 15m before next midnight and ends 30m after -> 15m inside day.
            AppSessionRecord("a2", "com.google.android.youtube", "YouTube", dayEnd - 15 * minMs, dayEnd + 30 * minMs, "foreground")
        )
        val pips = listOf(
            PipSessionRecord("p1", "com.netflix.mediaclient", "Netflix", "com.whatsapp", "WhatsApp", dayStart - 5 * minMs, dayStart + 5 * minMs, "accessibility")
        )
        val media = listOf(
            MediaSessionRecord("m1", "com.spotify.music", "Spotify", dayEnd - 10 * minMs, dayEnd + 10 * minMs, "locked", "earphones_bt")
        )

        val summary = LocalActivityAggregator.summarizeDay(dayStart, dayEnd, apps, pips, media)
        assertEquals(96, summary.buckets.size)
        assertEquals(35 * minMs, summary.totalForegroundMs)
        assertEquals(35 * minMs, summary.totalScreenMs)
        assertEquals(5 * minMs, summary.totalPipMs)
        assertEquals(10 * minMs, summary.totalLockedMediaMs)

        assertEquals(15 * minMs, summary.buckets[0].screenMs)
        assertEquals(5 * minMs, summary.buckets[0].pipMs)
        assertEquals(5 * minMs, summary.buckets[1].screenMs)
        assertEquals(15 * minMs, summary.buckets[95].screenMs)
        assertEquals(10 * minMs, summary.buckets[95].lockedMediaMs)
    }
}
