package com.phonemon.app.service

import android.content.Context
import android.net.wifi.WifiManager
import com.phonemon.app.core.HotspotTracker
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Probes Wi-Fi hotspot state without privileged permissions.
 */
object HotspotDetector {
    const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    const val EXTRA_WIFI_AP_STATE = "wifi_state"
    const val WIFI_AP_STATE_ENABLED = 13

    data class Snapshot(
        val enabled: Boolean,
        val source: String
    )

    fun probe(context: Context): Snapshot {
        if (hasActiveHotspotInterface()) {
            return Snapshot(enabled = true, source = "interface")
        }
        if (tryReflectIsWifiApEnabled(context)) {
            return Snapshot(enabled = true, source = "broadcast")
        }
        return Snapshot(enabled = false, source = "interface")
    }

    private fun tryReflectIsWifiApEnabled(context: Context): Boolean {
        return try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return false
            val method = wm.javaClass.getMethod("isWifiApEnabled")
            (method.invoke(wm) as? Boolean) == true
        } catch (_: ReflectiveOperationException) {
            // Fall back to NetworkInterface detection when hidden reflection is blocked.
            false
        } catch (_: SecurityException) {
            // Fall back to NetworkInterface detection when permission is denied.
            false
        }
    }

    private fun hasActiveHotspotInterface(): Boolean {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                if (!HotspotTracker.isHotspotInterfaceName(iface.name ?: "")) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return true
                    }
                }
            }
            false
        } catch (_: Exception) {
            // NetworkInterface enumeration can fail transiently during interface teardown.
            false
        }
    }
}
