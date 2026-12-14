package com.phonemon.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.phonemon.app.sync.SyncRunner
import com.phonemon.app.sync.SyncScheduler

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            SyncRunner.recordLocalHeartbeat(context, source = "boot")
            SyncScheduler.ensureScheduled(context)
        }
    }
}
