package com.pairsync.audio.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

enum class OutputKind(val label: String) {
    BLUETOOTH_A2DP("Bluetooth"),
    BLUETOOTH_LE("BT LE Audio"),
    WIRED("Wired"),
    USB("USB Audio"),
    SPEAKER("Speaker"),
    OTHER("Other"),
}

data class OutputDeviceOption(
    val id: Int,
    val name: String,
    val kind: OutputKind,
    val rawType: Int,
    val presetKey: String,
)

object AudioDevices {

    fun listOutputs(context: Context): List<OutputDeviceOption> {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices
            .filter { isUserRelevantOutput(it) }
            .map { toOption(it) }
            .sortedBy { sortRank(it.kind) }
    }

    fun findDeviceById(context: Context, id: Int?): AudioDeviceInfo? {
        if (id == null) return null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == id }
    }

    fun describeDevice(device: AudioDeviceInfo?): String {
        if (device == null) return "Unknown"
        val option = toOption(device)
        return "${option.name} (${option.kind.label})"
    }

    private fun isUserRelevantOutput(info: AudioDeviceInfo): Boolean {
        return when (info.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            -> true
            else -> isBleAudioOutput(info.type)
        }
    }

    private fun isBleAudioOutput(type: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                type == AudioDeviceInfo.TYPE_BLE_BROADCAST
        }
        return false
    }

    private fun classify(type: Int): OutputKind {
        return when {
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> OutputKind.BLUETOOTH_A2DP
            isBleAudioOutput(type) -> OutputKind.BLUETOOTH_LE
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> OutputKind.WIRED
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET -> OutputKind.USB
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputKind.SPEAKER
            else -> OutputKind.OTHER
        }
    }

    private fun sortRank(kind: OutputKind): Int = when (kind) {
        OutputKind.WIRED -> 0
        OutputKind.USB -> 1
        OutputKind.BLUETOOTH_A2DP -> 2
        OutputKind.BLUETOOTH_LE -> 3
        OutputKind.SPEAKER -> 4
        OutputKind.OTHER -> 5
    }

    private fun toOption(info: AudioDeviceInfo): OutputDeviceOption {
        val kind = classify(info.type)
        val rawName = info.productName?.toString()?.trim().orEmpty()
        val displayName = when {
            kind == OutputKind.SPEAKER && rawName.isEmpty() -> "Phone Speaker"
            rawName.isNotEmpty() -> rawName
            else -> "${kind.label} Output"
        }
        val key = "${kind.name}:$displayName"
        return OutputDeviceOption(
            id = info.id,
            name = displayName,
            kind = kind,
            rawType = info.type,
            presetKey = key,
        )
    }
}
