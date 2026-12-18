package com.phonemon.app.security

import java.net.URLDecoder

/**
 * Parses pairing QR code contents (phonemon://pair?token=...&url=...&device_id=...&label=...&interval=...&wifi=...
 * or a plain manual token).
 */
object PairingQrParser {
    data class ParsedQr(
        val token: String,
        val ingestUrl: String? = null,
        val deviceId: String? = null,
        val deviceLabel: String? = null,
        val reportIntervalMinutes: Int? = null,
        val wifiOnly: Boolean? = null
    )

    fun parse(raw: String): ParsedQr? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("phonemon://pair", ignoreCase = true)) {
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx < 0 || queryIdx == trimmed.length - 1) return null
            val params = parseQuery(trimmed.substring(queryIdx + 1)) ?: return null
            val token = params["token"]?.trim().orEmpty()
            if (token.isEmpty()) return null
            val ingestUrl = (params["url"] ?: params["ingest_url"])?.trim()?.takeIf { it.isNotEmpty() }
            val deviceId = params["device_id"]?.trim()?.takeIf { it.isNotEmpty() }
            val deviceLabel = (params["label"] ?: params["device_label"])?.trim()?.takeIf { it.isNotEmpty() }
            val interval = (params["interval"] ?: params["report_interval_minutes"])?.trim()?.toIntOrNull()
            val wifiOnly = parseBool(params["wifi"] ?: params["wifi_only"])
            return ParsedQr(
                token = token,
                ingestUrl = ingestUrl,
                deviceId = deviceId,
                deviceLabel = deviceLabel,
                reportIntervalMinutes = interval,
                wifiOnly = wifiOnly
            )
        }

        // Reject unrelated URLs while allowing a plain pasted/scanned pairing token.
        if (trimmed.contains("://") || trimmed.contains(' ') || trimmed.contains('\n')) {
            return null
        }
        return ParsedQr(token = trimmed)
    }

    private fun parseBool(raw: String?): Boolean? {
        val v = raw?.trim()?.lowercase() ?: return null
        return when (v) {
            "1", "true", "yes" -> true
            "0", "false", "no" -> false
            else -> null
        }
    }

    private fun parseQuery(query: String): Map<String, String>? {
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            val decKey = try {
                URLDecoder.decode(key, "UTF-8")
            } catch (_: IllegalArgumentException) {
                // Return null when the query contains malformed percent-encoding.
                return null
            }
            val decVal = try {
                URLDecoder.decode(value, "UTF-8")
            } catch (_: IllegalArgumentException) {
                // Return null when the query contains malformed percent-encoding.
                return null
            }
            out[decKey] = decVal
        }
        return out
    }
}
