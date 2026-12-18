package com.phonemon.app.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Pure parser that converts Android UsageEvents records into foreground app and screen-on intervals.
 */
object UsageEventParser {
    // Values match android.app.usage.UsageEvents.Event constants so JVM tests run without Android.
    const val EVENT_ACTIVITY_RESUMED = 1
    const val EVENT_ACTIVITY_PAUSED = 2
    const val EVENT_SCREEN_INTERACTIVE = 15
    const val EVENT_SCREEN_NON_INTERACTIVE = 16
    const val EVENT_KEYGUARD_SHOWN = 17
    const val EVENT_KEYGUARD_HIDDEN = 18
    const val EVENT_ACTIVITY_STOPPED = 23
    const val EVENT_DEVICE_SHUTDOWN = 26
    const val EVENT_DEVICE_STARTUP = 27

    const val SCREEN_PACKAGE = "_screen_"
    const val MAX_SPAN_MS = 7L * 24L * 60L * 60L * 1000L
    const val EMPTY_APPS_GRACE_MS = 60_000L
    private const val MIN_DURATION_MS = 1_000L
    private const val MAX_SESSION_MS = 23 * 60 * 60 * 1000L

    data class RawUsageEvent(
        val timestampMs: Long,
        val packageName: String,
        val eventType: Int,
        val className: String = ""
    )

    data class IncrementalResult(
        val sessions: List<AppSessionRecord>,
        val nextStateJson: String
    )

    private data class ActiveAppState(
        var startMs: Long,
        val activeClasses: MutableSet<String> = mutableSetOf(),
        var unnamedCount: Int = 0
    )

    fun parse(
        events: List<RawUsageEvent>,
        windowEndMs: Long,
        labelResolver: (String) -> String = { it }
    ): List<AppSessionRecord> {
        return parseIncremental(events, windowEndMs, null, true, labelResolver).sessions
    }

    fun parseIncremental(
        events: List<RawUsageEvent>,
        windowEndMs: Long,
        previousStateJson: String?,
        isScreenInteractive: Boolean = true,
        labelResolver: (String) -> String = { it }
    ): IncrementalResult {
        val activeApps = mutableMapOf<String, ActiveAppState>()
        var screenStartMs: Long? = null
        var screenUnlocked = false
        var emptyAppsSinceMs: Long? = null

        restoreState(previousStateJson, activeApps) { restoredScreenStart, restoredUnlocked, restoredEmptySince ->
            screenStartMs = restoredScreenStart
            screenUnlocked = restoredUnlocked
            emptyAppsSinceMs = if (activeApps.isEmpty()) restoredEmptySince else null
        }

        if (events.isEmpty() && activeApps.isEmpty() && screenStartMs == null) {
            return IncrementalResult(
                sessions = emptyList(),
                nextStateJson = serializeState(activeApps, screenStartMs, screenUnlocked, emptyAppsSinceMs)
            )
        }

        val sorted = events.sortedWith(
            compareBy<RawUsageEvent> { it.timestampMs }
                .thenBy { eventPriority(it.eventType) }
        )
        val result = mutableListOf<AppSessionRecord>()

        fun closeApp(pkg: String, endMs: Long) {
            val state = activeApps.remove(pkg) ?: return
            emitSession(result, pkg, labelResolver(pkg), state.startMs, endMs, "foreground")
        }

        fun closeAllApps(endMs: Long) {
            for ((pkg, state) in activeApps.toList()) {
                emitSession(result, pkg, labelResolver(pkg), state.startMs, endMs, "foreground")
            }
            activeApps.clear()
        }

        fun closeScreen(endMs: Long) {
            val startMs = screenStartMs ?: return
            screenStartMs = null
            emptyAppsSinceMs = null
            emitSession(result, SCREEN_PACKAGE, "Screen", startMs, endMs, "screen_on")
        }

        fun closeStaleEmptyScreen(referenceMs: Long) {
            if (screenStartMs == null || activeApps.isNotEmpty()) return
            val emptySince = emptyAppsSinceMs ?: return
            if (referenceMs - emptySince > EMPTY_APPS_GRACE_MS) {
                closeScreen(emptySince)
                screenUnlocked = false
            }
        }

        var lastInteractiveEventTs: Long? = null

        for (ev in sorted) {
            when (ev.eventType) {
                EVENT_DEVICE_STARTUP -> {
                    // Discard open carry-over state without emitting across an unknown power-off gap.
                    activeApps.clear()
                    screenStartMs = null
                    screenUnlocked = false
                    emptyAppsSinceMs = null
                    lastInteractiveEventTs = null
                }
                EVENT_KEYGUARD_HIDDEN -> {
                    closeStaleEmptyScreen(ev.timestampMs)
                    screenUnlocked = true
                    lastInteractiveEventTs = ev.timestampMs
                    val currentScreen = screenStartMs
                    if (currentScreen == null || ev.timestampMs < currentScreen) {
                        screenStartMs = ev.timestampMs
                    }
                    if (activeApps.isEmpty() && emptyAppsSinceMs == null) {
                        emptyAppsSinceMs = ev.timestampMs
                    }
                }
                EVENT_SCREEN_INTERACTIVE -> {
                    closeStaleEmptyScreen(ev.timestampMs)
                    // Ignore screen-interactive wakes while locked (charging screensaver, plug-in
                    // wake, or lock-screen notifications) so plugged-in time is not counted as screen time.
                    if (screenUnlocked) {
                        lastInteractiveEventTs = ev.timestampMs
                        val currentScreen = screenStartMs
                        if (currentScreen == null || ev.timestampMs < currentScreen) {
                            screenStartMs = ev.timestampMs
                        }
                        if (activeApps.isEmpty() && emptyAppsSinceMs == null) {
                            emptyAppsSinceMs = ev.timestampMs
                        }
                    }
                }
                EVENT_SCREEN_NON_INTERACTIVE, EVENT_DEVICE_SHUTDOWN -> {
                    closeStaleEmptyScreen(ev.timestampMs)
                    lastInteractiveEventTs = ev.timestampMs
                    screenUnlocked = false
                    closeAllApps(ev.timestampMs)
                    closeScreen(ev.timestampMs)
                }
                EVENT_KEYGUARD_SHOWN -> {
                    closeStaleEmptyScreen(ev.timestampMs)
                    lastInteractiveEventTs = ev.timestampMs
                    screenUnlocked = false
                    closeAllApps(ev.timestampMs)
                    closeScreen(ev.timestampMs)
                }
                EVENT_ACTIVITY_RESUMED -> {
                    closeStaleEmptyScreen(ev.timestampMs)
                    lastInteractiveEventTs = ev.timestampMs
                    screenUnlocked = true
                    if (ev.packageName.isNotBlank()) {
                        emptyAppsSinceMs = null
                        val state = activeApps.getOrPut(ev.packageName) {
                            ActiveAppState(startMs = ev.timestampMs)
                        }
                        if (ev.timestampMs < state.startMs) {
                            state.startMs = ev.timestampMs
                        }
                        if (ev.className.isNotBlank()) {
                            state.activeClasses.add(ev.className)
                        } else {
                            state.unnamedCount += 1
                        }
                        // Infer that the screen is active when an activity resumes without a prior screen event.
                        val currentScreen = screenStartMs
                        if (currentScreen == null || ev.timestampMs < currentScreen) {
                            screenStartMs = ev.timestampMs
                        }
                    }
                }
                EVENT_ACTIVITY_PAUSED, EVENT_ACTIVITY_STOPPED -> {
                    lastInteractiveEventTs = ev.timestampMs
                    if (ev.packageName.isNotBlank()) {
                        val state = activeApps[ev.packageName]
                        if (state != null) {
                            if (ev.className.isNotBlank()) {
                                val removed = state.activeClasses.remove(ev.className)
                                if (!removed && state.activeClasses.isEmpty() && state.unnamedCount > 0) {
                                    state.unnamedCount -= 1
                                }
                            } else if (state.unnamedCount > 0) {
                                state.unnamedCount -= 1
                            } else {
                                state.activeClasses.clear()
                            }
                            if (state.activeClasses.isEmpty() && state.unnamedCount <= 0) {
                                closeApp(ev.packageName, ev.timestampMs)
                            } else if (ev.timestampMs < state.startMs) {
                                state.startMs = ev.timestampMs
                            }
                        }
                    }
                    if (activeApps.isEmpty() && screenStartMs != null && emptyAppsSinceMs == null) {
                        emptyAppsSinceMs = ev.timestampMs
                    }
                }
            }
        }

        if (windowEndMs > 0) {
            if (!isScreenInteractive) {
                // Close open intervals at the last interactive event when the screen is off or locked.
                // Do not extend them across idle windows.
                closeStaleEmptyScreen(windowEndMs)
                screenUnlocked = false
                emptyAppsSinceMs = null
                val closeTs = lastInteractiveEventTs
                if (closeTs != null) {
                    closeAllApps(closeTs)
                    closeScreen(closeTs)
                } else {
                    activeApps.clear()
                    screenStartMs = null
                }
            } else {
                closeStaleEmptyScreen(windowEndMs)
                for ((pkg, state) in activeApps) {
                    if (windowEndMs < state.startMs) {
                        state.startMs = windowEndMs
                    } else if (windowEndMs - state.startMs >= MIN_DURATION_MS) {
                        emitSession(result, pkg, labelResolver(pkg), state.startMs, windowEndMs, "foreground")
                        state.startMs = windowEndMs
                    }
                }
                val currentScreenStart = screenStartMs
                if (currentScreenStart != null) {
                    if (activeApps.isNotEmpty()) {
                        if (windowEndMs < currentScreenStart) {
                            screenStartMs = windowEndMs
                        } else if (windowEndMs - currentScreenStart >= MIN_DURATION_MS) {
                            emitSession(result, SCREEN_PACKAGE, "Screen", currentScreenStart, windowEndMs, "screen_on")
                            screenStartMs = windowEndMs
                        }
                    } else {
                        // Emit confirmed screen time up to the last activity pause and hold only
                        // the remaining grace tail until an activity resumes or the grace window expires.
                        val emptySince = emptyAppsSinceMs
                        if (emptySince != null && emptySince > currentScreenStart) {
                            if (emptySince - currentScreenStart >= MIN_DURATION_MS) {
                                emitSession(result, SCREEN_PACKAGE, "Screen", currentScreenStart, emptySince, "screen_on")
                                screenStartMs = emptySince
                            }
                        } else if (windowEndMs < currentScreenStart) {
                            screenStartMs = windowEndMs
                            emptyAppsSinceMs = windowEndMs
                        }
                    }
                }
            }
        }

        return IncrementalResult(
            sessions = result,
            nextStateJson = serializeState(activeApps, screenStartMs, screenUnlocked, emptyAppsSinceMs)
        )
    }

    private fun eventPriority(eventType: Int): Int {
        return when (eventType) {
            EVENT_ACTIVITY_PAUSED -> 0
            EVENT_ACTIVITY_STOPPED -> 1
            EVENT_DEVICE_STARTUP -> 2
            EVENT_KEYGUARD_HIDDEN -> 3
            EVENT_SCREEN_INTERACTIVE -> 4
            EVENT_ACTIVITY_RESUMED -> 5
            EVENT_KEYGUARD_SHOWN -> 6
            EVENT_SCREEN_NON_INTERACTIVE -> 7
            EVENT_DEVICE_SHUTDOWN -> 8
            else -> 9
        }
    }

    private fun restoreState(
        previousStateJson: String?,
        activeApps: MutableMap<String, ActiveAppState>,
        onScreenState: (Long?, Boolean, Long?) -> Unit
    ) {
        if (previousStateJson.isNullOrBlank()) return
        try {
            val root = JSONObject(previousStateJson)
            var restoredScreenStart: Long? = null
            if (root.has("screen_start_ms") && !root.isNull("screen_start_ms")) {
                val screenStart = root.optLong("screen_start_ms", -1L)
                if (screenStart > 0L) {
                    restoredScreenStart = screenStart
                }
            }
            var restoredEmptySince: Long? = null
            if (root.has("empty_apps_since_ms") && !root.isNull("empty_apps_since_ms")) {
                val emptySince = root.optLong("empty_apps_since_ms", -1L)
                if (emptySince > 0L) {
                    restoredEmptySince = emptySince
                }
            }
            val restoredUnlocked = root.optBoolean("screen_unlocked", restoredScreenStart != null)
            val appsObj = root.optJSONObject("active_apps")
            if (appsObj != null) {
                val keys = appsObj.keys()
                while (keys.hasNext()) {
                    val pkg = keys.next()
                    if (pkg.isBlank()) continue
                    val appObj = appsObj.optJSONObject(pkg) ?: continue
                    val startMs = appObj.optLong("start_ms", -1L)
                    if (startMs <= 0L) continue
                    val classes = mutableSetOf<String>()
                    val classesArr = appObj.optJSONArray("classes")
                    if (classesArr != null) {
                        for (i in 0 until classesArr.length()) {
                            val cls = classesArr.optString(i, "")
                            if (cls.isNotBlank()) {
                                classes.add(cls)
                            }
                        }
                    }
                    val unnamedCount = appObj.optInt("unnamed_count", 0).coerceAtLeast(0)
                    if (classes.isNotEmpty() || unnamedCount > 0) {
                        activeApps[pkg] = ActiveAppState(
                            startMs = startMs,
                            activeClasses = classes,
                            unnamedCount = unnamedCount
                        )
                    }
                }
            }
            onScreenState(restoredScreenStart, restoredUnlocked, restoredEmptySince)
        } catch (_: JSONException) {
            // Reset to empty state when stored carry-over JSON is malformed.
            activeApps.clear()
            onScreenState(null, false, null)
        }
    }

    private fun serializeState(
        activeApps: Map<String, ActiveAppState>,
        screenStartMs: Long?,
        screenUnlocked: Boolean,
        emptyAppsSinceMs: Long?
    ): String {
        val root = JSONObject()
        if (screenStartMs != null) {
            root.put("screen_start_ms", screenStartMs)
        } else {
            root.put("screen_start_ms", JSONObject.NULL)
        }
        root.put("screen_unlocked", screenUnlocked)
        if (emptyAppsSinceMs != null) {
            root.put("empty_apps_since_ms", emptyAppsSinceMs)
        } else {
            root.put("empty_apps_since_ms", JSONObject.NULL)
        }
        val appsObj = JSONObject()
        for ((pkg, state) in activeApps) {
            val classesArr = JSONArray()
            for (cls in state.activeClasses.sorted()) {
                classesArr.put(cls)
            }
            appsObj.put(
                pkg,
                JSONObject()
                    .put("start_ms", state.startMs)
                    .put("classes", classesArr)
                    .put("unnamed_count", state.unnamedCount)
            )
        }
        root.put("active_apps", appsObj)
        return root.toString()
    }

    private fun emitSession(
        out: MutableList<AppSessionRecord>,
        pkg: String,
        label: String,
        startMs: Long,
        endMs: Long,
        category: String
    ) {
        if (endMs <= startMs) return
        val durationMs = endMs - startMs
        if (durationMs < MIN_DURATION_MS || durationMs > MAX_SPAN_MS) return
        var chunkStart = startMs
        while (chunkStart < endMs) {
            val chunkEnd = minOf(chunkStart + MAX_SESSION_MS, endMs)
            if (chunkEnd - chunkStart >= MIN_DURATION_MS) {
                val id = deterministicId("$category|$pkg|$chunkStart|$chunkEnd")
                out.add(
                    AppSessionRecord(
                        id = id,
                        packageName = pkg,
                        appLabel = label,
                        startMs = chunkStart,
                        endMs = chunkEnd,
                        category = category
                    )
                )
            }
            chunkStart = chunkEnd
        }
    }

    internal fun deterministicId(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (i in 0 until 16) {
            sb.append(String.format("%02x", digest[i]))
        }
        return sb.toString()
    }
}
