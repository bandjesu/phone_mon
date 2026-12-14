package com.phonemon.app.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsTest {
    @Test
    fun serializesFullReportBatchPayloadToJson() {
        val payload = ReportBatchPayload(
            batchId = "batch-1",
            deviceId = "dev-1",
            deviceLabel = "Pixel 8",
            sentAtMs = 1_700_000_500_000L,
            appSessions = listOf(
                AppSessionRecord(
                    id = "app-1",
                    packageName = "com.whatsapp",
                    appLabel = "WhatsApp",
                    startMs = 1_700_000_000_000L,
                    endMs = 1_700_000_060_000L,
                    category = "foreground"
                )
            ),
            pipSessions = listOf(
                PipSessionRecord(
                    id = "pip-1",
                    pipPackage = "com.google.android.youtube",
                    pipAppLabel = "YouTube",
                    underPackage = "com.whatsapp",
                    underAppLabel = "WhatsApp",
                    startMs = 1_700_000_010_000L,
                    endMs = 1_700_000_040_000L,
                    source = "accessibility"
                )
            ),
            mediaSessions = listOf(
                MediaSessionRecord(
                    id = "media-1",
                    packageName = "com.spotify.music",
                    appLabel = "Spotify",
                    startMs = 1_700_000_000_000L,
                    endMs = 1_700_000_300_000L,
                    screenState = "locked",
                    audioOutput = "earphones_bt"
                )
            ),
            heartbeat = HeartbeatRecord(
                timestampMs = 1_700_000_500_000L,
                usageAccessGranted = true,
                notificationAccessGranted = true,
                accessibilityEnabled = true,
                batteryOptIgnored = false,
                appVersion = "1.0.0",
                androidSdk = 35,
                deviceModel = "Pixel 8"
            )
        )

        val json = JSONObject(payload.toJsonString())
        assertEquals("batch-1", json.getString("batch_id"))
        assertEquals("dev-1", json.getString("device_id"))
        assertEquals("Pixel 8", json.getString("device_label"))
        assertEquals(1_700_000_500_000L, json.getLong("sent_at_ms"))

        val appJson = json.getJSONArray("app_sessions").getJSONObject(0)
        assertEquals("app-1", appJson.getString("id"))
        assertEquals("com.whatsapp", appJson.getString("package_name"))
        assertEquals("foreground", appJson.getString("category"))

        val pipJson = json.getJSONArray("pip_sessions").getJSONObject(0)
        assertEquals("pip-1", pipJson.getString("id"))
        assertEquals("com.google.android.youtube", pipJson.getString("pip_package"))
        assertEquals("com.whatsapp", pipJson.getString("under_package"))
        assertEquals("accessibility", pipJson.getString("source"))

        val mediaJson = json.getJSONArray("media_sessions").getJSONObject(0)
        assertEquals("media-1", mediaJson.getString("id"))
        assertEquals("locked", mediaJson.getString("screen_state"))
        assertEquals("earphones_bt", mediaJson.getString("audio_output"))

        assertTrue(json.has("heartbeat"))
        val hbJson = json.getJSONObject("heartbeat")
        assertEquals(1_700_000_500_000L, hbJson.getLong("timestamp_ms"))
        assertTrue(hbJson.getBoolean("usage_access_granted"))
        assertFalse(hbJson.getBoolean("battery_opt_ignored"))
        assertEquals(35, hbJson.getInt("android_sdk"))
    }

    @Test
    fun omitsHeartbeatKeyWhenNull() {
        val payload = ReportBatchPayload(
            batchId = "batch-2",
            deviceId = "dev-2",
            deviceLabel = "Phone",
            sentAtMs = 1_700_000_000_000L,
            appSessions = emptyList(),
            pipSessions = emptyList(),
            mediaSessions = emptyList(),
            heartbeat = null
        )

        val json = JSONObject(payload.toJsonString())
        assertFalse(json.has("heartbeat"))
        assertEquals(0, json.getJSONArray("app_sessions").length())
        assertEquals(0, json.getJSONArray("pip_sessions").length())
        assertEquals(0, json.getJSONArray("media_sessions").length())
    }
}
