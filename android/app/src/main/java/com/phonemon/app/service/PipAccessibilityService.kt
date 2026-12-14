package com.phonemon.app.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import com.phonemon.app.PhoneMonApp
import com.phonemon.app.core.PipSessionRecord
import com.phonemon.app.core.PipSessionTracker
import com.phonemon.app.core.PipWindowAnalyzer
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Inspects visible application window bounds and PiP flags to record picture-in-picture sessions.
 * Reads only root package names and window bounds. Does not read screen text.
 */
class PipAccessibilityService : AccessibilityService() {
    private val trackerLock = Any()
    private lateinit var tracker: PipSessionTracker
    private val dbExecutor = Executors.newSingleThreadExecutor()

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                flushActive()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        unregisterScreenReceiver()
        synchronized(trackerLock) {
            tracker = PipSessionTracker { pkg -> PermissionHelper.resolveAppLabel(this, pkg) }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        ContextCompat.registerReceiver(this, screenOffReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        activeInstance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            return
        }
        evaluateWindows()
    }

    override fun onInterrupt() {
        flushActive()
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        unregisterScreenReceiver()
        flushActive()
        dbExecutor.shutdown()
        super.onDestroy()
    }

    private fun evaluateWindows() {
        if (!::tracker.isInitialized) return
        val metrics = resources.displayMetrics
        val currentWindows = windows ?: return
        val snapshots = currentWindows.mapNotNull { w ->
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val root = w.root
            val pkg = try {
                root?.packageName?.toString()
            } finally {
                if (root != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            } ?: return@mapNotNull null
            if (!PipWindowAnalyzer.isValidPackageName(pkg)) return@mapNotNull null

            val inPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                w.isInPictureInPictureMode
            } else {
                false
            }
            PipWindowAnalyzer.WindowSnapshot(
                packageName = pkg,
                windowType = w.type,
                left = rect.left,
                top = rect.top,
                right = rect.right,
                bottom = rect.bottom,
                isInPictureInPictureMode = inPip
            )
        }

        val state = PipWindowAnalyzer.detect(
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels,
            windows = snapshots
        )
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.onSnapshot(state, System.currentTimeMillis())
        }
        persistAsync(completed)
    }

    private fun flushActive() {
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.flush(System.currentTimeMillis())
        }
        persistAsync(completed)
    }

    private fun checkpointNow() {
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.checkpoint(System.currentTimeMillis())
        }
        if (completed.isEmpty()) return
        val app = application as PhoneMonApp
        try {
            dbExecutor.submit {
                for (record in completed) {
                    app.database.insertPipSession(record)
                }
            }.get()
        } catch (_: RejectedExecutionException) {
            // The service is stopping. Method onDestroy flushes active sessions before shutdown.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: ExecutionException) {
            // Database insertion failed. Keep remaining queued rows for the next sync.
        }
    }

    private fun persistAsync(records: List<PipSessionRecord>) {
        if (records.isEmpty()) return
        val app = application as PhoneMonApp
        try {
            dbExecutor.execute {
                for (record in records) {
                    app.database.insertPipSession(record)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The executor already stopped during service shutdown.
        }
    }

    private fun unregisterScreenReceiver() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: IllegalArgumentException) {
            // Android throws IllegalArgumentException when the receiver is not registered.
        }
    }

    companion object {
        @Volatile
        private var activeInstance: PipAccessibilityService? = null

        @JvmStatic
        fun checkpointActive() {
            activeInstance?.checkpointNow()
        }
    }
}
