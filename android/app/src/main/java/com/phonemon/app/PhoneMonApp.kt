package com.phonemon.app

import android.app.Application
import com.phonemon.app.storage.LocalDatabase
import com.phonemon.app.sync.SyncScheduler

class PhoneMonApp : Application() {
    lateinit var database: LocalDatabase
        private set

    override fun onCreate() {
        super.onCreate()
        database = LocalDatabase(this)
        SyncScheduler.ensureScheduled(this)
    }
}
