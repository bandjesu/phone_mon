package com.phonemon.app.security

import java.net.URLDecoder

/**
 * Parses pairing QR code contents (phonemon://pair?token=...&device_id=... or raw token).
 */
object PairingQrParser {
    data class ParsedQr(
        val token: String,
        val deviceId: String? = null
    )

    fun parse(raw: String): ParsedQr? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("phonemon://pair", ignoreCase = true)) {
            val queryIdx = trimmed.indexOf('?')
            if (queryIdx < 0 || queryIdx == trimmed.length - 1) return null
            val params = parseQuery(trimmed.substring(queryIdx + 1))
            val token = params["token"]?.trim().orEmpty()
            if (token.isEmpty()) return null
            val deviceId = params["device_id"]?.trim()?.takeIf { it.isNotEmpty() }
            return ParsedQr(token = token, deviceId = deviceId)
        }

        // Reject unrelated URLs while allowing a plain pasted/scanned pairing token.
        if (trimmed.contains("://") || trimmed.contains(' ') || trimmed.contains('\n')) {
            return null
        }
        return ParsedQr(token = trimmed, deviceId = null)
    }

    private fun parseQuery(query: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            val decKey = URLDecoder.decode(key, "UTF-8")
            val decVal = URLDecoder.decode(value, "UTF-8")
            out[decKey] = decVal
        }
        return out
    }
}
