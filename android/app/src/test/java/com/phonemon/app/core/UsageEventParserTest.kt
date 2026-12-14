package com.phonemon.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageEventParserTest {
    private val base = 1_700_000_000_000L
    private val hourMs = 60 * 60 * 1000L

    @Test
    fun parsesForegroundAndScreenOnIntervals() {
        val events = listOf(
            UsageEventParser.RawUsageEvent(base, "android", UsageEventParser.EVENT_SCREEN_INTERACTIVE),
            UsageEventParser.RawUsageEvent(base + 5_000, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_RESUMED),
            UsageEventParser.RawUsageEvent(base + 125_000, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_PAUSED),
            UsageEventParser.RawUsageEvent(base + 130_000, "com.netflix.mediaclient", UsageEventParser.EVENT_ACTIVITY_RESUMED),
            UsageEventParser.RawUsageEvent(base + 300_000, "android", UsageEventParser.EVENT_SCREEN_NON_INTERACTIVE)
        )

        val sessions = UsageEventParser.parse(events, base + 310_000) { pkg ->
            when (pkg) {
                "com.whatsapp" -> "WhatsApp"
                "com.netflix.mediaclient" -> "Netflix"
                else -> pkg
            }
        }

        val whatsapp = sessions.first { it.packageName == "com.whatsapp" }
        assertEquals("WhatsApp", whatsapp.appLabel)
        assertEquals(120_000L, whatsapp.endMs - whatsapp.startMs)
        assertEquals("foreground", whatsapp.category)

        val netflix = sessions.first { it.packageName == "com.netflix.mediaclient" }
        assertEquals(170_000L, netflix.endMs - netflix.startMs)

        val screen = sessions.first { it.category == "screen_on" }
        assertEquals(300_000L, screen.endMs - screen.startMs)
    }

    @Test
    fun filtersSubSecondNoiseAndClosesDanglingSessionAtWindowEnd() {
        val events = listOf(
            UsageEventParser.RawUsageEvent(base, "com.noise.app", UsageEventParser.EVENT_ACTIVITY_RESUMED),
            UsageEventParser.RawUsageEvent(base + 500, "com.noise.app", UsageEventParser.EVENT_ACTIVITY_PAUSED),
            UsageEventParser.RawUsageEvent(base + 2_000, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_RESUMED)
        )

        val sessions = UsageEventParser.parse(events, base + 62_000)
        assertTrue(sessions.none { it.packageName == "com.noise.app" })
        val whatsapp = sessions.first { it.packageName == "com.whatsapp" }
        assertEquals(60_000L, whatsapp.endMs - whatsapp.startMs)
    }

    @Test
    fun parseIncrementalCarriesStateAcrossWindowsWithoutLossOrDoubleCount() {
        val w1End = base + 900_000L
        val w2End = base + 1_800_000L
        val w3End = base + 2_700_000L

        val w1 = UsageEventParser.parseIncremental(
            events = listOf(
                UsageEventParser.RawUsageEvent(base, "android", UsageEventParser.EVENT_SCREEN_INTERACTIVE),
                UsageEventParser.RawUsageEvent(
                    base + 10_000L,
                    "com.google.android.youtube",
                    UsageEventParser.EVENT_ACTIVITY_RESUMED,
                    "com.google.android.youtube.WatchActivity"
                )
            ),
            windowEndMs = w1End,
            previousStateJson = null
        )

        // Window 2 has no events while playback continues.
        val w2 = UsageEventParser.parseIncremental(
            events = emptyList(),
            windowEndMs = w2End,
            previousStateJson = w1.nextStateJson
        )

        // Window 3 closes the activity and turns the screen off.
        val w3 = UsageEventParser.parseIncremental(
            events = listOf(
                UsageEventParser.RawUsageEvent(
                    base + 2_000_000L,
                    "com.google.android.youtube",
                    UsageEventParser.EVENT_ACTIVITY_PAUSED,
                    "com.google.android.youtube.WatchActivity"
                ),
                UsageEventParser.RawUsageEvent(
                    base + 2_010_000L,
                    "android",
                    UsageEventParser.EVENT_SCREEN_NON_INTERACTIVE
                )
            ),
            windowEndMs = w3End,
            previousStateJson = w2.nextStateJson
        )

        val all = w1.sessions + w2.sessions + w3.sessions
        val ytChunks = all.filter { it.packageName == "com.google.android.youtube" }.sortedBy { it.startMs }
        assertEquals(3, ytChunks.size)
        assertEquals(base + 10_000L, ytChunks[0].startMs)
        assertEquals(w1End, ytChunks[0].endMs)
        assertEquals(w1End, ytChunks[1].startMs)
        assertEquals(w2End, ytChunks[1].endMs)
        assertEquals(w2End, ytChunks[2].startMs)
        assertEquals(base + 2_000_000L, ytChunks[2].endMs)
        assertEquals(1_990_000L, ytChunks.sumOf { it.endMs - it.startMs })

        val screenChunks = all.filter { it.category == "screen_on" }.sortedBy { it.startMs }
        assertEquals(3, screenChunks.size)
        assertEquals(2_010_000L, screenChunks.sumOf { it.endMs - it.startMs })

        // Window 4 with no events emits nothing after everything closed.
        val w4 = UsageEventParser.parseIncremental(
            events = emptyList(),
            windowEndMs = w3End + 900_000L,
            previousStateJson = w3.nextStateJson
        )
        assertTrue(w4.sessions.isEmpty())
    }

    @Test
    fun parseIncrementalPreservesSubSecondSessionAcrossWindowBoundary() {
        val w1End = base + 900_000L
        val w2End = base + 1_800_000L

        val w1 = UsageEventParser.parseIncremental(
            events = listOf(
                UsageEventParser.RawUsageEvent(
                    w1End - 500L,
                    "com.whatsapp",
                    UsageEventParser.EVENT_ACTIVITY_RESUMED,
                    "MainActivity"
                )
            ),
            windowEndMs = w1End,
            previousStateJson = null
        )
        assertTrue(w1.sessions.isEmpty())

        val w2 = UsageEventParser.parseIncremental(
            events = listOf(
                UsageEventParser.RawUsageEvent(
                    w1End + 700L,
                    "com.whatsapp",
                    UsageEventParser.EVENT_ACTIVITY_PAUSED,
                    "MainActivity"
                )
            ),
            windowEndMs = w2End,
            previousStateJson = w1.nextStateJson
        )

        val whatsapp = w2.sessions.first { it.packageName == "com.whatsapp" }
        assertEquals(w1End - 500L, whatsapp.startMs)
        assertEquals(w1End + 700L, whatsapp.endMs)
    }

    @Test
    fun parseIncrementalRecoversFromCorruptedStateJson() {
        val result = UsageEventParser.parseIncremental(
            events = listOf(
                UsageEventParser.RawUsageEvent(base, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_RESUMED),
                UsageEventParser.RawUsageEvent(base + 5_000L, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_PAUSED)
            ),
            windowEndMs = base + 10_000L,
            previousStateJson = "{not-valid-json"
        )
        val whatsapp = result.sessions.first { it.packageName == "com.whatsapp" }
        assertEquals(5_000L, whatsapp.endMs - whatsapp.startMs)
    }

    @Test
    fun keepsPackageOpenAcrossMultiActivityTransitions() {
        val events = listOf(
            UsageEventParser.RawUsageEvent(base, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_RESUMED, "HomeActivity"),
            UsageEventParser.RawUsageEvent(base + 10_000L, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_RESUMED, "ChatActivity"),
            UsageEventParser.RawUsageEvent(base + 10_200L, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_PAUSED, "HomeActivity"),
            UsageEventParser.RawUsageEvent(base + 10_500L, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_STOPPED, "HomeActivity"),
            UsageEventParser.RawUsageEvent(base + 60_000L, "com.whatsapp", UsageEventParser.EVENT_ACTIVITY_PAUSED, "ChatActivity")
        )

        val sessions = UsageEventParser.parse(events, base + 70_000L)
        val fg = sessions.filter { it.category == "foreground" }
        assertEquals(1, fg.size)
        assertEquals("com.whatsapp", fg[0].packageName)
        assertEquals(base, fg[0].startMs)
        assertEquals(base + 60_000L, fg[0].endMs)
    }

    @Test
    fun sortsEqualTimestampEventsByDeterministicPriority() {
        // Unsorted input with identical timestamps at transitions.
        val events = listOf(
            UsageEventParser.RawUsageEvent(base, "com.app.a", UsageEventParser.EVENT_ACTIVITY_RESUMED, "A"),
            UsageEventParser.RawUsageEvent(base + 10_000L, "com.app.b", UsageEventParser.EVENT_ACTIVITY_RESUMED, "B"),
            UsageEventParser.RawUsageEvent(base + 10_000L, "com.app.a", UsageEventParser.EVENT_ACTIVITY_PAUSED, "A"),
            UsageEventParser.RawUsageEvent(base + 25_000L, "android", UsageEventParser.EVENT_SCREEN_NON_INTERACTIVE),
            UsageEventParser.RawUsageEvent(base + 25_000L, "com.app.c", UsageEventParser.EVENT_ACTIVITY_RESUMED, "C"),
            UsageEventParser.RawUsageEvent(base + 25_000L, "android", UsageEventParser.EVENT_KEYGUARD_SHOWN)
        )

        val sessions = UsageEventParser.parse(events, base + 60_000L)
        val appA = sessions.first { it.packageName == "com.app.a" }
        assertEquals(10_000L, appA.endMs - appA.startMs)

        val appB = sessions.first { it.packageName == "com.app.b" }
        assertEquals(15_000L, appB.endMs - appB.startMs)

        // App C resumed at the same instant as KEYGUARD_SHOWN and SCREEN_NON_INTERACTIVE, so it closed at 0ms.
        assertTrue(sessions.none { it.packageName == "com.app.c" })

        val screen = sessions.first { it.category == "screen_on" }
        assertEquals(25_000L, screen.endMs - screen.startMs)
    }

    @Test
    fun splitsSessionsExceeding23HoursIntoBoundedChunks() {
        val totalMs = 30 * hourMs
        val events = listOf(
            UsageEventParser.RawUsageEvent(base, "com.video.app", UsageEventParser.EVENT_ACTIVITY_RESUMED, "Player"),
            UsageEventParser.RawUsageEvent(base + totalMs, "com.video.app", UsageEventParser.EVENT_ACTIVITY_PAUSED, "Player")
        )

        val sessions = UsageEventParser.parse(events, base + totalMs + 1_000L)
        val fg = sessions.filter { it.packageName == "com.video.app" }.sortedBy { it.startMs }
        assertEquals(2, fg.size)
        assertEquals(23 * hourMs, fg[0].endMs - fg[0].startMs)
        assertEquals(7 * hourMs, fg[1].endMs - fg[1].startMs)
        assertEquals(fg[0].endMs, fg[1].startMs)
        assertNotEquals(fg[0].id, fg[1].id)
    }
}
