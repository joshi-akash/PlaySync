package com.pairsync.audio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.pairsync.audio.audio.AudioDevices
import com.pairsync.audio.audio.HostDiscoveryClient
import com.pairsync.audio.audio.OutputDeviceOption
import com.pairsync.audio.data.PresetStore
import com.pairsync.audio.service.ActiveSessionMode
import com.pairsync.audio.service.AudioMirrorService
import com.pairsync.audio.ui.AppTab
import com.pairsync.audio.ui.MirrorScreen
import com.pairsync.audio.ui.MirrorUiState
import com.pairsync.audio.ui.theme.PairSyncTheme

class MainActivity : ComponentActivity() {

    private lateinit var presetStore: PresetStore
    private lateinit var audioManager: AudioManager
    private val discoveryClient = HostDiscoveryClient()

    private var onProjectionGranted: ((Int, android.content.Intent) -> Unit)? = null
    private var onAudioPermissionReady: (() -> Unit)? = null
    private var outputsState = mutableStateOf<List<OutputDeviceOption>>(emptyList())

    private val audioFilePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                AudioMirrorService.hostPlayLocalFile(applicationContext, uri)
            }
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == Activity.RESULT_OK && data != null) {
                onProjectionGranted?.invoke(result.resultCode, data)
            }
            onProjectionGranted = null
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants[Manifest.permission.RECORD_AUDIO] == true) {
                onAudioPermissionReady?.invoke()
            }
            onAudioPermissionReady = null
        }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refreshOutputs()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refreshOutputs()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        presetStore = PresetStore(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        refreshOutputs()
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))

        setContent {
            PairSyncTheme {
                val outputs by outputsState
                val activeMode by AudioMirrorService.activeMode.collectAsState()
                val hostTelemetry by AudioMirrorService.hostTelemetry.collectAsState()
                val receiverTelemetry by AudioMirrorService.receiverTelemetry.collectAsState()
                val discoveredHosts by discoveryClient.hosts.collectAsState()

                var selectedTab by remember { mutableStateOf(AppTab.WIFI_HOST) }
                var selectedReceiverOutId by remember { mutableStateOf<Int?>(null) }
                var hostSyncDelayMs by remember { mutableIntStateOf(presetStore.getLastHostSyncDelayMs()) }
                var gain by remember { mutableFloatStateOf(presetStore.getLastVolume()) }
                var muted by remember { mutableStateOf(false) }
                var manualHostIp by remember { mutableStateOf(presetStore.getLastHostIp()) }
                var hostTestTick by remember { mutableStateOf(false) }
                var presetFeedback by remember { mutableStateOf<String?>(null) }

                DisposableEffect(selectedTab) {
                    if (selectedTab == AppTab.WIFI_JOIN) {
                        discoveryClient.start()
                    } else {
                        discoveryClient.stop()
                    }
                    onDispose {
                        if (selectedTab == AppTab.WIFI_JOIN) {
                            discoveryClient.stop()
                        }
                    }
                }

                LaunchedEffect(activeMode) {
                    when (activeMode) {
                        ActiveSessionMode.LAN_HOST -> selectedTab = AppTab.WIFI_HOST
                        ActiveSessionMode.LAN_RECEIVER -> selectedTab = AppTab.WIFI_JOIN
                        ActiveSessionMode.IDLE -> hostTestTick = false
                    }
                }

                LaunchedEffect(hostTelemetry.lastCalibrationNote) {
                    if (!hostTelemetry.lastCalibrationNote.isNullOrBlank()) {
                        hostSyncDelayMs = hostTelemetry.syncDelayMs
                        presetStore.setLastHostSyncDelayMs(hostTelemetry.syncDelayMs)
                    }
                }

                LaunchedEffect(discoveredHosts) {
                    if (manualHostIp.isBlank() && discoveredHosts.isNotEmpty()) {
                        manualHostIp = discoveredHosts.first().hostIp
                    }
                }

                MirrorScreen(
                    state = MirrorUiState(
                        selectedTab = selectedTab,
                        activeMode = activeMode,
                        outputs = outputs,
                        selectedReceiverOutId = selectedReceiverOutId,
                        hostSyncDelayMs = hostSyncDelayMs,
                        gain = gain,
                        muted = muted,
                        hostTelemetry = hostTelemetry,
                        receiverTelemetry = receiverTelemetry,
                        discoveredHosts = discoveredHosts,
                        manualHostIp = manualHostIp,
                        hostTestTick = hostTestTick,
                        presetFeedback = presetFeedback,
                    ),
                    onSelectTab = {
                        selectedTab = it
                        presetFeedback = null
                    },
                    onRefreshDevices = { refreshOutputs() },
                    onSelectReceiverOut = { selectedReceiverOutId = it },
                    onSavePreset = {
                        presetStore.setLastHostSyncDelayMs(hostSyncDelayMs)
                        presetFeedback = "Saved $hostSyncDelayMs ms preset"
                    },
                    onGainChange = { raw ->
                        gain = raw.coerceIn(0f, 1.5f)
                        presetStore.setLastVolume(gain)
                        AudioMirrorService.updateGain(applicationContext, gain, muted)
                    },
                    onToggleMute = {
                        muted = !muted
                        AudioMirrorService.updateGain(applicationContext, gain, muted)
                    },
                    onToggleHost = {
                        if (activeMode == ActiveSessionMode.LAN_HOST) {
                            hostTestTick = false
                            AudioMirrorService.stop(applicationContext)
                        } else {
                            requestCaptureAndRun { code, data ->
                                AudioMirrorService.startHost(
                                    context = applicationContext,
                                    resultCode = code,
                                    resultData = data,
                                )
                            }
                        }
                    },
                    onToggleHostTick = {
                        val next = !hostTestTick
                        hostTestTick = next
                        AudioMirrorService.setHostTestTick(applicationContext, next)
                    },
                    onPickLocalAudio = {
                        audioFilePicker.launch(arrayOf("audio/*"))
                    },
                    onStopLocalAudio = {
                        AudioMirrorService.hostStopLocalFile(applicationContext)
                    },
                    onHostSyncDelayChange = { raw ->
                        val next = raw.coerceIn(-500, 500)
                        hostSyncDelayMs = next
                        presetFeedback = null
                        presetStore.setLastHostSyncDelayMs(next)
                        AudioMirrorService.setHostSyncDelay(applicationContext, next)
                    },
                    onManualHostIpChange = {
                        manualHostIp = it
                        presetStore.setLastHostIp(it)
                    },
                    onPickDiscoveredHost = { host ->
                        manualHostIp = host.hostIp
                        presetStore.setLastHostIp(host.hostIp)
                    },
                    onToggleReceiver = {
                        if (activeMode == ActiveSessionMode.LAN_RECEIVER) {
                            AudioMirrorService.stop(applicationContext)
                        } else {
                            presetStore.setLastHostIp(manualHostIp)
                            requestNotificationsIfNeeded {
                                AudioMirrorService.startReceiver(
                                    context = applicationContext,
                                    hostIp = manualHostIp,
                                    targetDeviceId = selectedReceiverOutId,
                                    delayMs = 0,
                                    gain = gain,
                                    muted = muted,
                                )
                            }
                        }
                    },
                    onAutoCalibrate = {
                        requestAudioPermission {
                            AudioMirrorService.triggerAutoCalibration(applicationContext)
                        }
                    },
                    modifier = Modifier.safeDrawingPadding(),
                )
            }
        }
    }

    private fun refreshOutputs() {
        outputsState.value = AudioDevices.listOutputs(applicationContext)
    }

    private fun requestCaptureAndRun(onReady: (Int, android.content.Intent) -> Unit) {
        requestAudioPermission {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            onProjectionGranted = onReady
            projectionLauncher.launch(mpManager.createScreenCaptureIntent())
        }
    }

    private fun requestAudioPermission(onReady: () -> Unit) {
        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            onReady()
        } else {
            val needed = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            onAudioPermissionReady = onReady
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun requestNotificationsIfNeeded(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        }
        onReady()
    }

    override fun onDestroy() {
        discoveryClient.stop()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        super.onDestroy()
    }
}
