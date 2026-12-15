package com.phonemon.app.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.io.IOException
import java.util.UUID

/**
 * Stores user-configured endpoint settings, device identifiers, and sync state.
 */
class AppConfig(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var ingestBaseUrl: String
        get() = prefs.getString(KEY_INGEST_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_INGEST_URL, value.trim().trimEnd('/')).apply()

    var deviceId: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_ID, null)
            if (!existing.isNullOrBlank()) return existing
            synchronized(deviceIdLock) {
                val rechecked = prefs.getString(KEY_DEVICE_ID, null)
                if (!rechecked.isNullOrBlank()) return rechecked
                val generated = "android-" + UUID.randomUUID().toString().take(8)
                commitOrThrow(prefs.edit().putString(KEY_DEVICE_ID, generated))
                return generated
            }
        }
        set(value) {
            synchronized(deviceIdLock) {
                commitOrThrow(prefs.edit().putString(KEY_DEVICE_ID, value.trim()))
            }
        }

    var deviceLabel: String
        get() = prefs.getString(KEY_DEVICE_LABEL, Build.MODEL) ?: Build.MODEL
        set(value) = prefs.edit().putString(KEY_DEVICE_LABEL, value.trim()).apply()

    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, true)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    var reportIntervalMinutes: Int
        get() = prefs.getInt(KEY_REPORT_INTERVAL_MIN, ConfigValidator.DEFAULT_REPORT_INTERVAL_MIN)
            .coerceIn(ConfigValidator.MIN_REPORT_INTERVAL_MIN, ConfigValidator.MAX_REPORT_INTERVAL_MIN)
        set(value) {
            val clamped = value.coerceIn(
                ConfigValidator.MIN_REPORT_INTERVAL_MIN,
                ConfigValidator.MAX_REPORT_INTERVAL_MIN
            )
            prefs.edit().putInt(KEY_REPORT_INTERVAL_MIN, clamped).apply()
        }

    var lastUsageQueryMs: Long
        get() = prefs.getLong(KEY_LAST_USAGE_QUERY_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_USAGE_QUERY_MS, value).apply()

    var usageCarryOverState: String?
        get() = prefs.getString(KEY_USAGE_CARRY_OVER_STATE, null)
        set(value) {
            if (value == null) {
                prefs.edit().remove(KEY_USAGE_CARRY_OVER_STATE).apply()
            } else {
                prefs.edit().putString(KEY_USAGE_CARRY_OVER_STATE, value).apply()
            }
        }

    var lastSyncMs: Long
        get() = prefs.getLong(KEY_LAST_SYNC_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC_MS, value).apply()

    var lastSyncStatus: String
        get() = prefs.getString(KEY_LAST_SYNC_STATUS, "Never synced") ?: "Never synced"
        set(value) = prefs.edit().putString(KEY_LAST_SYNC_STATUS, value).apply()

    var isPaired: Boolean
        get() = prefs.getBoolean(KEY_IS_PAIRED, false)
        set(value) = prefs.edit().putBoolean(KEY_IS_PAIRED, value).apply()

    var pairedKeyFingerprint: String
        get() = prefs.getString(KEY_PAIRED_FP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PAIRED_FP, value).apply()

    var pairedHardwareBacked: Boolean
        get() = prefs.getBoolean(KEY_PAIRED_HW, false)
        set(value) = prefs.edit().putBoolean(KEY_PAIRED_HW, value).apply()

    var activeKeyAlias: String
        get() {
            val alias = prefs.getString(KEY_ACTIVE_KEY_ALIAS, null)
            return if (alias.isNullOrBlank()) DEFAULT_KEY_ALIAS else alias
        }
        set(value) {
            val trimmed = value.trim()
            require(trimmed.isNotEmpty()) { "Active key alias cannot be blank." }
            synchronized(keyAliasLock) {
                commitOrThrow(prefs.edit().putString(KEY_ACTIVE_KEY_ALIAS, trimmed))
            }
        }

    fun nextSequenceNumber(): Long {
        synchronized(seqLock) {
            val next = prefs.getLong(KEY_LAST_SEQ, 0L) + 1L
            commitOrThrow(prefs.edit().putLong(KEY_LAST_SEQ, next))
            return next
        }
    }

    fun resetSequenceNumber() {
        synchronized(seqLock) {
            commitOrThrow(prefs.edit().putLong(KEY_LAST_SEQ, 0L))
        }
    }

    private fun commitOrThrow(editor: SharedPreferences.Editor) {
        if (!editor.commit()) {
            throw IOException("Failed to save configuration.")
        }
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "phonemon_device_signing_key"
        private val deviceIdLock = Any()
        private val keyAliasLock = Any()
        private val seqLock = Any()
        private const val PREFS_NAME = "phonemon_config"
        private const val KEY_INGEST_URL = "ingest_base_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_LABEL = "device_label"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_REPORT_INTERVAL_MIN = "report_interval_minutes"
        private const val KEY_LAST_USAGE_QUERY_MS = "last_usage_query_ms"
        private const val KEY_USAGE_CARRY_OVER_STATE = "usage_carry_over_state"
        private const val KEY_LAST_SYNC_MS = "last_sync_ms"
        private const val KEY_LAST_SYNC_STATUS = "last_sync_status"
        private const val KEY_IS_PAIRED = "is_paired"
        private const val KEY_PAIRED_FP = "paired_key_fingerprint"
        private const val KEY_PAIRED_HW = "paired_hardware_backed"
        private const val KEY_LAST_SEQ = "last_seq"
        private const val KEY_ACTIVE_KEY_ALIAS = "active_key_alias"
    }
}
