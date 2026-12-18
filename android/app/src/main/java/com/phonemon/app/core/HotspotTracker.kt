package com.phonemon.app.core

/**
 * Pure state machine that turns Wi-Fi hotspot state changes into completed HotspotSessionRecord intervals.
 */
class HotspotTracker {
    private var active: Boolean = false
    private var startMs: Long = 0L
    private var source: String = "broadcast"

    fun onStateChanged(
        enabled: Boolean,
        source: String,
        nowMs: Long
    ): List<HotspotSessionRecord> {
        val cleanSource = normalizeSource(source)

        if (!enabled) {
            if (!active) return emptyList()
            val out = buildRecords(startMs, nowMs, this.source)
            active = false
            startMs = 0L
            return out
        }

        if (!active) {
            active = true
            startMs = nowMs
            this.source = cleanSource
        } else if (nowMs < startMs) {
            startMs = nowMs
        }
        return emptyList()
    }

    fun checkpoint(nowMs: Long): List<HotspotSessionRecord> {
        if (!active) return emptyList()
        if (nowMs < startMs) {
            startMs = nowMs
            return emptyList()
        }
        if (nowMs - startMs < MIN_DURATION_MS) return emptyList()
        val out = buildRecords(startMs, nowMs, source)
        startMs = nowMs
        return out
    }

    fun stop(nowMs: Long): List<HotspotSessionRecord> {
        if (!active) return emptyList()
        val out = buildRecords(startMs, nowMs, source)
        active = false
        startMs = 0L
        return out
    }

    private fun buildRecords(
        rawStartMs: Long,
        rawEndMs: Long,
        src: String
    ): List<HotspotSessionRecord> {
        val durationMs = rawEndMs - rawStartMs
        if (durationMs < MIN_DURATION_MS || durationMs > MAX_SPAN_MS) return emptyList()
        val out = mutableListOf<HotspotSessionRecord>()
        var cursor = rawStartMs
        while (rawEndMs - cursor >= MIN_DURATION_MS) {
            val chunkEnd = minOf(cursor + MAX_SESSION_MS, rawEndMs)
            out.add(
                HotspotSessionRecord(
                    id = UsageEventParser.deterministicId("hotspot|$src|$cursor|$chunkEnd"),
                    startMs = cursor,
                    endMs = chunkEnd,
                    source = src
                )
            )
            cursor = chunkEnd
        }
        return out
    }

    companion object {
        private const val MAX_SPAN_MS = UsageEventParser.MAX_SPAN_MS
        private const val MIN_DURATION_MS = 1_000L
        private const val MAX_SESSION_MS = 23L * 60L * 60L * 1000L

        private val HOTSPOT_IFACE_PREFIXES = listOf(
            "ap0", "ap1", "ap_br_", "wlan1", "wlan2", "swlan", "softap", "wlan_ap"
        )

        fun isHotspotInterfaceName(name: String): Boolean {
            val lower = name.trim().lowercase()
            if (lower.isEmpty()) return false
            return HOTSPOT_IFACE_PREFIXES.any { lower == it || lower.startsWith(it) }
        }

        private fun normalizeSource(raw: String): String {
            return when (raw) {
                "broadcast", "interface", "notification" -> raw
                else -> "broadcast"
            }
        }
    }
}
