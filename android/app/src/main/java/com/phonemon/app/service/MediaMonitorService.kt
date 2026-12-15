package com.phonemon.app.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.content.ContextCompat
import com.phonemon.app.PhoneMonApp
import com.phonemon.app.core.MediaSessionRecord
import com.phonemon.app.core.MediaSessionTracker
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Observes active media playback, screen lock state, and audio output routing.
 * Records locked and unlocked media listening sessions.
 */
class MediaMonitorService : NotificationListenerService() {
    private val trackerLock = Any()
    private lateinit var tracker: MediaSessionTracker
    private val dbExecutor = Executors.newSingleThreadExecutor()
    private var mediaSessionManager: MediaSessionManager? = null
    private var audioManager: AudioManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val controllers = mutableMapOf<MediaController, MediaController.Callback>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { activeList ->
        rebindControllers(activeList ?: emptyList())
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val completed = synchronized(trackerLock) {
                if (!::tracker.isInitialized) return
                tracker.onScreenStateChanged(isDeviceLocked(), System.currentTimeMillis())
            }
            persistAsync(completed)
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            updateAudioOutput()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            updateAudioOutput()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        cleanup()

        synchronized(trackerLock) {
            tracker = MediaSessionTracker { pkg -> PermissionHelper.resolveAppLabel(this, pkg) }
            tracker.onScreenStateChanged(isDeviceLocked(), System.currentTimeMillis())
        }

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager?.registerAudioDeviceCallback(audioCallback, mainHandler)
        updateAudioOutput()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val component = ComponentName(this, MediaMonitorService::class.java)
        try {
            mediaSessionManager?.addOnActiveSessionsChangedListener(sessionsListener, component, mainHandler)
            rebindControllers(mediaSessionManager?.getActiveSessions(component) ?: emptyList())
        } catch (_: SecurityException) {
            // The user revoked notification access. The heartbeat reports this permission as disabled.
        }
        activeInstance = this
    }

    override fun onListenerDisconnected() {
        cleanup()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        cleanup()
        dbExecutor.shutdown()
        super.onDestroy()
    }

    private fun rebindControllers(list: List<MediaController>) {
        for ((ctrl, cb) in controllers) {
            ctrl.unregisterCallback(cb)
        }
        controllers.clear()

        for (ctrl in list) {
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    evaluatePlayingPackages()
                }

                override fun onSessionDestroyed() {
                    controllers.remove(ctrl)?.let { removedCb ->
                        ctrl.unregisterCallback(removedCb)
                    }
                    evaluatePlayingPackages()
                }
            }
            ctrl.registerCallback(cb, mainHandler)
            controllers[ctrl] = cb
        }
        evaluatePlayingPackages()
    }

    private fun evaluatePlayingPackages() {
        val playing = controllers.keys
            .filter { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            .mapNotNull { it.packageName }
            .toSet()
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.onActivePlayingPackagesChanged(playing, System.currentTimeMillis())
        }
        persistAsync(completed)
    }

    private fun updateAudioOutput() {
        val out = detectAudioOutput(audioManager)
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.onAudioOutputChanged(out, System.currentTimeMillis())
        }
        persistAsync(completed)
    }

    private fun isDeviceLocked(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return !pm.isInteractive || km.isKeyguardLocked
    }

    private fun checkpointNow() {
        val completed = synchronized(trackerLock) {
            if (!::tracker.isInitialized) return
            tracker.flushOpenSessions(System.currentTimeMillis())
        }
        if (completed.isEmpty()) return
        val app = application as PhoneMonApp
        try {
            dbExecutor.submit {
                app.database.insertMediaSessions(completed)
            }.get()
        } catch (_: RejectedExecutionException) {
            // Write directly because the tracker already advanced its start timestamp before shutdown.
            try {
                app.database.insertMediaSessions(completed)
            } catch (e: Exception) {
                Log.e(TAG, "Cannot write checkpointed media sessions during shutdown.", e)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: ExecutionException) {
            // Log database write failures because the tracker already advanced its state.
            Log.e(TAG, "Cannot write checkpointed media sessions.", e)
        }
    }

    private fun persistAsync(records: List<MediaSessionRecord>) {
        if (records.isEmpty()) return
        val app = application as PhoneMonApp
        try {
            dbExecutor.execute {
                try {
                    app.database.insertMediaSessions(records)
                } catch (e: Exception) {
                    // Log database write failures so background errors remain visible.
                    Log.e(TAG, "Cannot write media sessions.", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            // The executor already stopped during service shutdown.
        }
    }

    private fun cleanup() {
        if (activeInstance === this) {
            activeInstance = null
        }
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
            // Android throws IllegalArgumentException when the receiver is not registered.
        }
        audioManager?.unregisterAudioDeviceCallback(audioCallback)
        mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        for ((ctrl, cb) in controllers) {
            ctrl.unregisterCallback(cb)
        }
        controllers.clear()
        val stopped = synchronized(trackerLock) {
            if (!::tracker.isInitialized) {
                emptyList()
            } else {
                tracker.stopAll(System.currentTimeMillis())
            }
        }
        persistAsync(stopped)
    }

    companion object {
        private const val TAG = "MediaMonitorService"

        @Volatile
        private var activeInstance: MediaMonitorService? = null

        @JvmStatic
        fun checkpointActive() {
            activeInstance?.checkpointNow()
        }

        fun detectAudioOutput(am: AudioManager?): String {
            val devices = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return "speaker"
            var hasWired = false
            var hasBt = false
            var hasSpeaker = false
            for (d in devices) {
                when (d.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    AudioDeviceInfo.TYPE_HEARING_AID -> hasBt = true
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> hasWired = true
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> hasSpeaker = true
                }
            }
            return when {
                hasBt -> "earphones_bt"
                hasWired -> "earphones_wired"
                hasSpeaker -> "speaker"
                else -> "other"
            }
        }
    }
}
