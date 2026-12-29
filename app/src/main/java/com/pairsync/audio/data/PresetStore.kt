package com.pairsync.audio.data

import android.content.Context

/**
 * Persists user delay presets keyed by output device or LAN Host name, plus last IP/volume.
 */
class PresetStore(context: Context) {
    private val prefs = context.getSharedPreferences("pairsync_presets", Context.MODE_PRIVATE)

    fun getDelayMs(key: String, defaultMs: Int = 180): Int {
        return prefs.getInt("delay_$key", defaultMs)
    }

    fun saveDelayMs(key: String, delayMs: Int) {
        prefs.edit().putInt("delay_$key", delayMs.coerceIn(0, 500)).apply()
    }

    fun getLastDelayMs(): Int = prefs.getInt("last_delay_ms", 180)

    fun setLastDelayMs(delayMs: Int) {
        prefs.edit().putInt("last_delay_ms", delayMs.coerceIn(0, 500)).apply()
    }

    fun getLastHostSyncDelayMs(): Int = prefs.getInt("last_host_sync_delay_ms", 0).coerceIn(-500, 500)

    fun setLastHostSyncDelayMs(delayMs: Int) {
        prefs.edit().putInt("last_host_sync_delay_ms", delayMs.coerceIn(-500, 500)).apply()
    }

    fun getLastLanDelayMs(): Int = prefs.getInt("last_lan_delay_ms", 0)

    fun setLastLanDelayMs(delayMs: Int) {
        prefs.edit().putInt("last_lan_delay_ms", delayMs.coerceIn(0, 500)).apply()
    }

    fun getLastVolume(): Float = prefs.getFloat("last_volume", 1.0f)

    fun setLastVolume(volume: Float) {
        prefs.edit().putFloat("last_volume", volume.coerceIn(0f, 1.5f)).apply()
    }

    fun getLastHostIp(): String = prefs.getString("last_host_ip", "").orEmpty()

    fun setLastHostIp(ip: String) {
        prefs.edit().putString("last_host_ip", ip.trim()).apply()
    }

    fun listPresets(): Map<String, Int> {
        return prefs.all
            .filterKeys { it.startsWith("delay_") }
            .mapKeys { it.key.removePrefix("delay_") }
            .mapValues { (it.value as? Int) ?: 180 }
    }
}
