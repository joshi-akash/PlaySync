package com.pairsync.audio.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.pairsync.audio.MainActivity
import com.pairsync.audio.R
import com.pairsync.audio.audio.HostNetworkEngine
import com.pairsync.audio.audio.HostTelemetry
import com.pairsync.audio.audio.ReceiverNetworkEngine
import com.pairsync.audio.audio.ReceiverTelemetry
import com.pairsync.audio.data.PresetStore
import com.pairsync.audio.net.PairSyncProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ActiveSessionMode { IDLE, LAN_HOST, LAN_RECEIVER }

/**
 * Foreground service managing PairSync's 2-phone wireless audio modes:
 *   1. Host sender (MediaProjection + MediaPlayback for system audio, or MediaPlayback only for local songs)
 *   2. Join / Receiver listener (MediaPlayback only — no screen-capture prompt!)
 *
 * Holds a Partial WakeLock and Low-Latency WifiLock to prevent Wi-Fi power-save spikes
 * when screens lock.
 */
class AudioMirrorService : Service() {

    private var hostEngine: HostNetworkEngine? = null
    private var receiverEngine: ReceiverNetworkEngine? = null
    private var mediaProjection: MediaProjection? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var presetStore: PresetStore

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopEverythingAndSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        presetStore = PresetStore(applicationContext)
        hostEngine = HostNetworkEngine(applicationContext)
        receiverEngine = ReceiverNetworkEngine(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_HOST -> {
                startForegroundWithType(projection = true, "Hosting wireless audio stream")
                val projection = obtainProjection(intent) ?: run {
                    stopEverythingAndSelf()
                    return START_NOT_STICKY
                }
                stopAllEnginesOnly()
                acquireWakeLock()
                acquireWifiLock()

                activeInstance = this
                _activeMode.value = ActiveSessionMode.LAN_HOST
                hostEngine?.start(projection)
                startTelemetryPolling()
            }

            ACTION_START_HOST_LOCAL -> {
                startForegroundWithType(projection = false, "Hosting local audio stream")
                stopAllEnginesOnly()
                acquireWakeLock()
                acquireWifiLock()

                activeInstance = this
                _activeMode.value = ActiveSessionMode.LAN_HOST
                hostEngine?.startNetworkOnly()

                val uriStr = intent.getStringExtra(EXTRA_AUDIO_URI)
                if (!uriStr.isNullOrBlank()) {
                    hostEngine?.playLocalAudio(Uri.parse(uriStr))
                }
                startTelemetryPolling()
            }

            ACTION_HOST_PLAY_FILE -> {
                val uriStr = intent.getStringExtra(EXTRA_AUDIO_URI)
                if (!uriStr.isNullOrBlank()) {
                    hostEngine?.playLocalAudio(Uri.parse(uriStr))
                }
            }

            ACTION_HOST_STOP_FILE -> {
                hostEngine?.stopLocalAudio()
            }

            ACTION_HOST_SET_SYNC_DELAY -> {
                val delayMs = intent.getIntExtra(EXTRA_DELAY_MS, 0)
                hostEngine?.setSyncDelayMs(delayMs)
            }

            ACTION_START_RECEIVER -> {
                startForegroundWithType(projection = false, "Receiving wireless audio stream")
                stopAllEnginesOnly()
                acquireWakeLock()
                acquireWifiLock()

                val hostIp = intent.getStringExtra(EXTRA_HOST_IP).orEmpty()
                val hostPort = intent.getIntExtra(EXTRA_HOST_PORT, PairSyncProtocol.STREAM_PORT)
                val targetId = if (intent.hasExtra(EXTRA_TARGET_DEVICE_ID)) {
                    intent.getIntExtra(EXTRA_TARGET_DEVICE_ID, -1).takeIf { it >= 0 }
                } else null
                val delayMs = intent.getIntExtra(EXTRA_DELAY_MS, 0)
                val gain = intent.getFloatExtra(EXTRA_GAIN, 1.0f)
                val muted = intent.getBooleanExtra(EXTRA_MUTED, false)

                activeInstance = this
                _activeMode.value = ActiveSessionMode.LAN_RECEIVER
                receiverEngine?.start(
                    targetHostIp = hostIp,
                    targetHostPort = hostPort,
                    targetOutputDeviceId = targetId,
                    initialDelayMs = delayMs,
                    initialGain = gain,
                    initialMuted = muted,
                    onCalibrated = { newDelayMs, hostLabel ->
                        presetStore.saveDelayMs("lan:$hostLabel", newDelayMs)
                    },
                )
                startTelemetryPolling()
            }

            ACTION_UPDATE_GAIN -> {
                val gain = intent.getFloatExtra(EXTRA_GAIN, 1.0f)
                val muted = intent.getBooleanExtra(EXTRA_MUTED, false)
                if (_activeMode.value == ActiveSessionMode.LAN_RECEIVER) {
                    receiverEngine?.setGain(gain)
                    receiverEngine?.setMuted(muted)
                }
            }

            ACTION_HOST_TEST_TICK -> {
                val enabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
                hostEngine?.setTestTickEnabled(enabled)
            }

            ACTION_AUTO_CALIBRATE -> {
                receiverEngine?.triggerAutoCalibration()
            }

            ACTION_STOP -> stopEverythingAndSelf()
        }
        return START_NOT_STICKY
    }

    private fun obtainProjection(intent: Intent): MediaProjection? {
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            val msg = "Capture permission was denied or expired."
            _hostTelemetry.value = HostTelemetry(error = msg, statusMessage = msg)
            return null
        }

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            val msg = "Could not obtain MediaProjection session."
            _hostTelemetry.value = HostTelemetry(error = msg, statusMessage = msg)
            return null
        }

        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)
        return projection
    }

    private fun startTelemetryPolling() {
        mainHandler.removeCallbacksAndMessages(null)
        val poll = object : Runnable {
            override fun run() {
                if (activeInstance !== this@AudioMirrorService) return
                when (_activeMode.value) {
                    ActiveSessionMode.LAN_HOST -> {
                        hostEngine?.telemetry?.value?.let { _hostTelemetry.value = it }
                        if (hostEngine?.isRunning == true) mainHandler.postDelayed(this, 250L)
                    }
                    ActiveSessionMode.LAN_RECEIVER -> {
                        receiverEngine?.telemetry?.value?.let { _receiverTelemetry.value = it }
                        if (receiverEngine?.isRunning == true) mainHandler.postDelayed(this, 200L)
                    }
                    ActiveSessionMode.IDLE -> {}
                }
            }
        }
        mainHandler.post(poll)
    }

    private fun startForegroundWithType(projection: Boolean, contentText: String) {
        val notification = buildNotification(contentText)
        val type = if (projection) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, type)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, AudioMirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, getString(R.string.notif_stop), stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PairSync::AudioLock").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wm.createWifiLock(mode, "PairSync::WifiLock").apply { acquire() }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    private fun stopAllEnginesOnly() {
        hostEngine?.stop()
        receiverEngine?.stop()
        hostEngine?.telemetry?.value?.let { _hostTelemetry.value = it }
        receiverEngine?.telemetry?.value?.let { _receiverTelemetry.value = it }
    }

    private fun stopEverythingAndSelf() {
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        stopAllEnginesOnly()
        mediaProjection?.unregisterCallback(projectionCallback)
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        releaseLocks()
        _activeMode.value = ActiveSessionMode.IDLE
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopEverythingAndSelf()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "pairsync_mirror"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START_HOST = "com.pairsync.audio.action.START_HOST"
        const val ACTION_START_HOST_LOCAL = "com.pairsync.audio.action.START_HOST_LOCAL"
        const val ACTION_START_RECEIVER = "com.pairsync.audio.action.START_RECEIVER"
        const val ACTION_STOP = "com.pairsync.audio.action.STOP"
        const val ACTION_UPDATE_GAIN = "com.pairsync.audio.action.UPDATE_GAIN"
        const val ACTION_HOST_TEST_TICK = "com.pairsync.audio.action.HOST_TEST_TICK"
        const val ACTION_HOST_PLAY_FILE = "com.pairsync.audio.action.HOST_PLAY_FILE"
        const val ACTION_HOST_STOP_FILE = "com.pairsync.audio.action.HOST_STOP_FILE"
        const val ACTION_HOST_SET_SYNC_DELAY = "com.pairsync.audio.action.HOST_SET_SYNC_DELAY"
        const val ACTION_AUTO_CALIBRATE = "com.pairsync.audio.action.AUTO_CALIBRATE"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TARGET_DEVICE_ID = "target_device_id"
        const val EXTRA_DELAY_MS = "delay_ms"
        const val EXTRA_GAIN = "gain"
        const val EXTRA_MUTED = "muted"
        const val EXTRA_HOST_IP = "host_ip"
        const val EXTRA_HOST_PORT = "host_port"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_AUDIO_URI = "audio_uri"

        @Volatile
        private var activeInstance: AudioMirrorService? = null

        private val _activeMode = MutableStateFlow(ActiveSessionMode.IDLE)
        val activeMode: StateFlow<ActiveSessionMode> = _activeMode.asStateFlow()

        private val _hostTelemetry = MutableStateFlow(HostTelemetry())
        val hostTelemetry: StateFlow<HostTelemetry> = _hostTelemetry.asStateFlow()

        private val _receiverTelemetry = MutableStateFlow(ReceiverTelemetry())
        val receiverTelemetry: StateFlow<ReceiverTelemetry> = _receiverTelemetry.asStateFlow()

        fun startHost(context: Context, resultCode: Int, resultData: Intent) {
            val intent = Intent(context, AudioMirrorService::class.java).apply {
                action = ACTION_START_HOST
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            context.startForegroundService(intent)
        }

        fun startHostWithLocalFile(context: Context, audioUri: Uri) {
            val intent = Intent(context, AudioMirrorService::class.java).apply {
                action = ACTION_START_HOST_LOCAL
                putExtra(EXTRA_AUDIO_URI, audioUri.toString())
            }
            context.startForegroundService(intent)
        }

        fun hostPlayLocalFile(context: Context, audioUri: Uri) {
            if (activeInstance == null || _activeMode.value != ActiveSessionMode.LAN_HOST) {
                startHostWithLocalFile(context, audioUri)
                return
            }
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_HOST_PLAY_FILE)
                    .putExtra(EXTRA_AUDIO_URI, audioUri.toString())
            )
        }

        fun hostStopLocalFile(context: Context) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_HOST_STOP_FILE)
            )
        }

        fun setHostSyncDelay(context: Context, signedDelayMs: Int) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_HOST_SET_SYNC_DELAY)
                    .putExtra(EXTRA_DELAY_MS, signedDelayMs.coerceIn(-500, 500))
            )
        }

        fun startReceiver(
            context: Context,
            hostIp: String,
            hostPort: Int = PairSyncProtocol.STREAM_PORT,
            targetDeviceId: Int? = null,
            delayMs: Int,
            gain: Float,
            muted: Boolean,
        ) {
            val intent = Intent(context, AudioMirrorService::class.java).apply {
                action = ACTION_START_RECEIVER
                putExtra(EXTRA_HOST_IP, hostIp)
                putExtra(EXTRA_HOST_PORT, hostPort)
                if (targetDeviceId != null) putExtra(EXTRA_TARGET_DEVICE_ID, targetDeviceId)
                putExtra(EXTRA_DELAY_MS, delayMs)
                putExtra(EXTRA_GAIN, gain)
                putExtra(EXTRA_MUTED, muted)
            }
            context.startForegroundService(intent)
        }

        fun updateGain(context: Context, gain: Float, muted: Boolean) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_UPDATE_GAIN)
                    .putExtra(EXTRA_GAIN, gain)
                    .putExtra(EXTRA_MUTED, muted)
            )
        }

        fun setHostTestTick(context: Context, enabled: Boolean) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_HOST_TEST_TICK)
                    .putExtra(EXTRA_ENABLED, enabled)
            )
        }

        fun triggerAutoCalibration(context: Context) {
            if (activeInstance == null) return
            context.startService(
                Intent(context, AudioMirrorService::class.java)
                    .setAction(ACTION_AUTO_CALIBRATE)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, AudioMirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
