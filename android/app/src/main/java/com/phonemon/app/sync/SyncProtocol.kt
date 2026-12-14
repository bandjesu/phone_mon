package com.phonemon.app.sync

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Classifies sync results for WorkManager retry policy.
 */
enum class SyncOutcomeKind {
    SUCCESS,
    TRANSIENT_FAILURE,
    PERMANENT_FAILURE
}

/**
 * Provides pure protocol helpers for server ack parsing, bounded reads, and retry classification.
 */
object SyncProtocol {
    const val MAX_RESPONSE_BYTES = 4096
    const val MAX_STATUS_CHARS = 256

    data class AckResult(
        val accepted: Boolean,
        val status: String,
        val errorMessage: String? = null
    )

    data class ReportResponseEvaluation(
        val kind: SyncOutcomeKind,
        val message: String
    )

    fun readBoundedUtf8(stream: InputStream?, maxBytes: Int = MAX_RESPONSE_BYTES): String {
        if (stream == null || maxBytes <= 0) return ""
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(minOf(1024, maxBytes))
        var remaining = maxBytes
        while (remaining > 0) {
            val read = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun parseReportAck(body: String): AckResult {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) {
            return AckResult(false, "", "Server returned an empty response.")
        }
        return try {
            val json = JSONObject(trimmed)
            val status = json.optString("status", "")
            if (status == "accepted" || status == "duplicate") {
                AckResult(true, status)
            } else {
                val label = truncateStatus(status.ifEmpty { "missing" })
                AckResult(false, status, "Server returned unexpected status: $label.")
            }
        } catch (_: JSONException) {
            AckResult(false, "", "Server returned invalid JSON.")
        }
    }

    fun classifyHttpStatus(code: Int): SyncOutcomeKind {
        return when {
            code in 200..299 -> SyncOutcomeKind.SUCCESS
            code == 408 || code == 429 || code in 500..599 -> SyncOutcomeKind.TRANSIENT_FAILURE
            else -> SyncOutcomeKind.PERMANENT_FAILURE
        }
    }

    fun evaluateReportResponse(httpCode: Int, body: String): ReportResponseEvaluation {
        val httpKind = classifyHttpStatus(httpCode)
        if (httpKind != SyncOutcomeKind.SUCCESS) {
            val snippet = truncateStatus(body)
            val detail = if (snippet.isEmpty()) "HTTP $httpCode" else "HTTP $httpCode: $snippet"
            return ReportResponseEvaluation(httpKind, truncateStatus("Upload failed ($detail)."))
        }
        val ack = parseReportAck(body)
        if (!ack.accepted) {
            return ReportResponseEvaluation(
                SyncOutcomeKind.TRANSIENT_FAILURE,
                truncateStatus(ack.errorMessage ?: "Server rejected the report batch.")
            )
        }
        return ReportResponseEvaluation(SyncOutcomeKind.SUCCESS, "Accepted (${ack.status}).")
    }

    fun truncateStatus(message: String, maxChars: Int = MAX_STATUS_CHARS): String {
        if (maxChars <= 0) return ""
        val singleLine = message.replace(Regex("\\s+"), " ").trim()
        if (singleLine.length <= maxChars) return singleLine
        if (maxChars <= 3) return singleLine.take(maxChars)
        return singleLine.take(maxChars - 3) + "..."
    }
}
