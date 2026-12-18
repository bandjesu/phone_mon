package com.phonemon.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phonemon.app.storage.AppConfig
import com.phonemon.app.sync.SyncRunner
import com.phonemon.app.sync.SyncScheduler

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Clear stale carry-over state so powered-off time does not count as active usage.
            AppConfig(context).usageCarryOverState = null
        }
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            SyncRunner.checkWallClockJump(context)
            SyncRunner.recordLocalHeartbeat(context, source = "boot")
            SyncScheduler.ensureScheduled(context)
        }
    }
}
