package com.phonemon.app.core

/**
 * Stateful tracker that records active media playback split by screen lock state,
 * audio output, and track metadata (title and artist).
 */
class MediaSessionTracker(
    private val labelResolver: (String) -> String = { it }
) {
    data class TrackInfo(
        val title: String = "",
        val artist: String = ""
    )

    private data class ActivePlay(
        val packageName: String,
        val startMs: Long,
        val screenState: String,
        val audioOutput: String,
        val mediaTitle: String = "",
        val mediaArtist: String = ""
    )

    private var screenLocked: Boolean = false
    private var audioOutput: String = "speaker"
    private val active = mutableMapOf<String, ActivePlay>()

    fun onActivePlayingPackagesChanged(playingPackages: Set<String>, nowMs: Long): List<MediaSessionRecord> {
        val mapped = playingPackages.associateWith { pkg ->
            val existing = active[pkg]
            TrackInfo(
                title = existing?.mediaTitle ?: "",
                artist = existing?.mediaArtist ?: ""
            )
        }
        return onActiveMediaChanged(mapped, nowMs)
    }

    fun onActiveMediaChanged(playing: Map<String, TrackInfo>, nowMs: Long): List<MediaSessionRecord> {
        val completed = mutableListOf<MediaSessionRecord>()
        val stopped = active.keys - playing.keys
        for (pkg in stopped) {
            val session = active.remove(pkg) ?: continue
            completed.addAll(buildRecords(session, nowMs))
        }
        val state = currentScreenState()
        for ((pkg, rawTrack) in playing) {
            if (pkg.isBlank()) continue
            val title = sanitizeMetadata(rawTrack.title)
            val artist = sanitizeMetadata(rawTrack.artist)
            val existing = active[pkg]
            if (existing == null) {
                active[pkg] = ActivePlay(
                    packageName = pkg,
                    startMs = nowMs,
                    screenState = state,
                    audioOutput = audioOutput,
                    mediaTitle = title,
                    mediaArtist = artist
                )
            } else if (existing.mediaTitle != title || existing.mediaArtist != artist) {
                // Split the session when the track or episode changes so the tracker records each title and artist separately.
                completed.addAll(buildRecords(existing, nowMs))
                active[pkg] = ActivePlay(
                    packageName = pkg,
                    startMs = nowMs,
                    screenState = state,
                    audioOutput = audioOutput,
                    mediaTitle = title,
                    mediaArtist = artist
                )
            }
        }
        return completed
    }

    fun onScreenStateChanged(isLocked: Boolean, nowMs: Long): List<MediaSessionRecord> {
        if (screenLocked == isLocked) return emptyList()
        screenLocked = isLocked
        return splitAllActive(nowMs)
    }

    fun onAudioOutputChanged(newOutput: String, nowMs: Long): List<MediaSessionRecord> {
        val normalized = normalizeAudioOutput(newOutput)
        if (audioOutput == normalized) return emptyList()
        audioOutput = normalized
        return splitAllActive(nowMs)
    }

    fun flushOpenSessions(nowMs: Long): List<MediaSessionRecord> {
        val completed = mutableListOf<MediaSessionRecord>()
        for (pkg in active.keys.toList()) {
            val prev = active[pkg] ?: continue
            if (nowMs < prev.startMs) {
                active[pkg] = prev.copy(startMs = nowMs)
                continue
            }
            if (nowMs - prev.startMs < MIN_DURATION_MS) continue
            completed.addAll(buildRecords(prev, nowMs))
            active[pkg] = prev.copy(startMs = nowMs)
        }
        return completed
    }

    fun stopAll(nowMs: Long): List<MediaSessionRecord> {
        val completed = mutableListOf<MediaSessionRecord>()
        for ((_, session) in active.toList()) {
            completed.addAll(buildRecords(session, nowMs))
        }
        active.clear()
        return completed
    }

    private fun splitAllActive(nowMs: Long): List<MediaSessionRecord> {
        val completed = mutableListOf<MediaSessionRecord>()
        val newState = currentScreenState()
        for (pkg in active.keys.toList()) {
            val prev = active[pkg] ?: continue
            completed.addAll(buildRecords(prev, nowMs))
            active[pkg] = prev.copy(
                startMs = nowMs,
                screenState = newState,
                audioOutput = audioOutput
            )
        }
        return completed
    }

    private fun buildRecords(session: ActivePlay, endMs: Long): List<MediaSessionRecord> {
        if (endMs <= session.startMs) return emptyList()
        val durationMs = endMs - session.startMs
        if (durationMs < MIN_DURATION_MS || durationMs > MAX_SPAN_MS) return emptyList()
        val label = labelResolver(session.packageName)
        val out = mutableListOf<MediaSessionRecord>()
        var chunkStart = session.startMs
        while (chunkStart < endMs) {
            val chunkEnd = minOf(chunkStart + MAX_SESSION_MS, endMs)
            if (chunkEnd - chunkStart >= MIN_DURATION_MS) {
                out.add(
                    MediaSessionRecord(
                        id = UsageEventParser.deterministicId(
                            "media|${session.packageName}|${session.screenState}|${session.audioOutput}|${session.mediaTitle}|${session.mediaArtist}|$chunkStart|$chunkEnd"
                        ),
                        packageName = session.packageName,
                        appLabel = label,
                        startMs = chunkStart,
                        endMs = chunkEnd,
                        screenState = session.screenState,
                        audioOutput = session.audioOutput,
                        mediaTitle = session.mediaTitle,
                        mediaArtist = session.mediaArtist
                    )
                )
            }
            chunkStart = chunkEnd
        }
        return out
    }

    private fun currentScreenState(): String = if (screenLocked) "locked" else "screen_on"

    companion object {
        const val MAX_SPAN_MS = UsageEventParser.MAX_SPAN_MS
        private const val MIN_DURATION_MS = 1_000L
        private const val MAX_SESSION_MS = 23 * 60 * 60 * 1000L
        private const val MAX_METADATA_CHARS = 128

        fun sanitizeMetadata(raw: String?): String {
            return raw?.trim()?.replace(Regex("\\s+"), " ")?.take(MAX_METADATA_CHARS) ?: ""
        }

        fun normalizeAudioOutput(raw: String): String {
            return when (raw) {
                "earphones_bt", "earphones_wired", "speaker", "other" -> raw
                else -> "other"
            }
        }
    }
}
