package com.pairsync.audio.net

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Compact binary UDP protocol for PairSync 2-phone wireless mirroring.
 *
 * Audio packet size: 24-byte header + (240 frames * 2 channels * 2 bytes) = 984 bytes.
 * Comfortably under 1500-byte Wi-Fi/Ethernet MTU to avoid IP fragmentation.
 */
object PairSyncProtocol {
    const val MAGIC: Int = 0x5053594E // "PSYN"
    const val VERSION: Byte = 1

    const val DISCOVERY_PORT = 48720
    const val STREAM_PORT = 48721

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val PACKET_FRAMES = 240 // 5 ms per packet (200 pkt/s, ~1.57 Mbps)
    const val AUDIO_PAYLOAD_BYTES = PACKET_FRAMES * CHANNELS * 2 // 960 bytes
    const val HEADER_BYTES = 24
    const val MAX_PACKET_BYTES = HEADER_BYTES + AUDIO_PAYLOAD_BYTES // 984 bytes

    // Packet types
    const val TYPE_AUDIO: Byte = 1
    const val TYPE_BEACON: Byte = 2
    const val TYPE_HELLO: Byte = 3
    const val TYPE_ACK: Byte = 4
    const val TYPE_PING: Byte = 5
    const val TYPE_BYE: Byte = 6
    const val TYPE_CALIBRATE_REQ: Byte = 7
    const val TYPE_CHIRP_GO: Byte = 8
    const val TYPE_CALIBRATE_DONE: Byte = 9
    const val TYPE_SET_DELAY: Byte = 10
    const val TYPE_DELAY_ACK: Byte = 11
    const val TYPE_CALIBRATION_REPORT: Byte = 12

    const val FLAG_CALIBRATING: Byte = 1

    data class DecodedHeader(
        val type: Byte,
        val flags: Byte,
        val seq: Int,
        val timestampMs: Long,
        val payloadLength: Int,
    )

    fun encodeAudioPacket(
        out: ByteArray,
        seq: Int,
        timestampMs: Long,
        pcmBytes: ByteArray,
        pcmLength: Int,
        flags: Byte = 0,
    ): Int {
        val len = pcmLength.coerceIn(0, AUDIO_PAYLOAD_BYTES)
        val bb = ByteBuffer.wrap(out, 0, HEADER_BYTES + len).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(MAGIC)
        bb.put(VERSION)
        bb.put(TYPE_AUDIO)
        bb.put(flags)
        bb.put(0) // reserved
        bb.putInt(seq)
        bb.putLong(timestampMs)
        bb.putInt(len)
        System.arraycopy(pcmBytes, 0, out, HEADER_BYTES, len)
        return HEADER_BYTES + len
    }

    fun encodeControlPacket(
        type: Byte,
        seq: Int = 0,
        timestampMs: Long = System.currentTimeMillis(),
        payloadText: String = "",
        flags: Byte = 0,
    ): ByteArray {
        val payload = payloadText.toByteArray(StandardCharsets.UTF_8)
        val maxPayload = 512
        val len = payload.size.coerceAtMost(maxPayload)
        val out = ByteArray(HEADER_BYTES + len)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(MAGIC)
        bb.put(VERSION)
        bb.put(type)
        bb.put(flags)
        bb.put(0)
        bb.putInt(seq)
        bb.putLong(timestampMs)
        bb.putInt(len)
        if (len > 0) {
            System.arraycopy(payload, 0, out, HEADER_BYTES, len)
        }
        return out
    }

    fun decodeHeader(packet: ByteArray, length: Int): DecodedHeader? {
        if (length < HEADER_BYTES) return null
        val bb = ByteBuffer.wrap(packet, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
        if (bb.int != MAGIC) return null
        val version = bb.get()
        if (version != VERSION) return null
        val type = bb.get()
        val flags = bb.get()
        bb.get() // reserved
        val seq = bb.int
        val timestampMs = bb.long
        val payloadLen = bb.int
        if (payloadLen < 0 || HEADER_BYTES + payloadLen > length) return null
        return DecodedHeader(
            type = type,
            flags = flags,
            seq = seq,
            timestampMs = timestampMs,
            payloadLength = payloadLen,
        )
    }

    fun decodeTextPayload(packet: ByteArray, header: DecodedHeader): String {
        if (header.payloadLength <= 0) return ""
        return String(packet, HEADER_BYTES, header.payloadLength, StandardCharsets.UTF_8)
    }

    /**
     * Converts little-endian 16-bit PCM bytes into normalized [-1f, 1f] floats.
     */
    fun pcm16LeBytesToFloat(src: ByteArray, srcOffset: Int, byteLength: Int, dst: FloatArray): Int {
        val sampleCount = byteLength / 2
        val inv = 1f / 32768f
        var i = 0
        while (i < sampleCount) {
            val lo = src[srcOffset + i * 2].toInt() and 0xFF
            val hi = src[srcOffset + i * 2 + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            dst[i] = sample * inv
            i++
        }
        return sampleCount
    }

    /**
     * Converts normalized [-1f, 1f] floats into little-endian 16-bit PCM bytes.
     */
    fun shortsToPcm16LeBytes(src: ShortArray, sampleCount: Int, dst: ByteArray): Int {
        var i = 0
        while (i < sampleCount) {
            val s = src[i].toInt()
            dst[i * 2] = (s and 0xFF).toByte()
            dst[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            i++
        }
        return sampleCount * 2
    }

    fun encodeSetDelayPayload(delayMs: Int): String = delayMs.coerceIn(0, 500).toString()

    fun decodeSetDelayPayload(text: String): Int? = text.trim().toIntOrNull()?.coerceIn(0, 500)

    fun encodeCalibrationReport(signedDelayMs: Int, spreadMs: Double, matchedRounds: Int): String =
        "${signedDelayMs.coerceIn(-500, 500)}|${"%.1f".format(java.util.Locale.US, spreadMs)}|$matchedRounds"

    data class CalibrationReport(
        val signedDelayMs: Int,
        val spreadMs: Double,
        val matchedRounds: Int,
    )

    fun decodeCalibrationReport(text: String): CalibrationReport? {
        val parts = text.split("|")
        if (parts.size < 3) return null
        val delay = parts[0].toIntOrNull()?.coerceIn(-500, 500) ?: return null
        val spread = parts[1].toDoubleOrNull() ?: return null
        val rounds = parts[2].toIntOrNull() ?: return null
        return CalibrationReport(delay, spread, rounds)
    }

    /**
     * Parses a beacon payload of the form "streamPort|deviceName|hosting(0/1)".
     */
    fun encodeBeaconPayload(streamPort: Int, deviceName: String, hosting: Boolean): String {
        val cleanName = deviceName.replace("|", " ").take(48).ifBlank { "Android Host" }
        return "$streamPort|$cleanName|${if (hosting) 1 else 0}"
    }

    data class BeaconInfo(
        val streamPort: Int,
        val deviceName: String,
        val hosting: Boolean,
    )

    fun decodeBeaconPayload(text: String): BeaconInfo? {
        val parts = text.split("|")
        if (parts.size < 3) return null
        val port = parts[0].toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val name = parts[1].ifBlank { "Android Host" }
        val hosting = parts[2] == "1"
        return BeaconInfo(port, name, hosting)
    }

    /**
     * Parses chirp trigger payload: "round|totalRounds|waitMs|hostQueuedMs".
     * The 4th field (hostQueuedMs) is optional for backwards compatibility.
     */
    fun encodeChirpGoPayload(
        round: Int,
        totalRounds: Int,
        waitMs: Int,
        hostQueuedMs: Double = 0.0,
    ): String = "$round|$totalRounds|$waitMs|${"%.2f".format(java.util.Locale.US, hostQueuedMs)}"

    data class ChirpGoInfo(
        val round: Int,
        val totalRounds: Int,
        val waitMs: Int,
        val hostQueuedMs: Double = 0.0,
    )

    fun decodeChirpGoPayload(text: String): ChirpGoInfo? {
        val parts = text.split("|")
        if (parts.size < 3) return null
        val round = parts[0].toIntOrNull() ?: return null
        val total = parts[1].toIntOrNull() ?: return null
        val waitMs = parts[2].toIntOrNull() ?: return null
        val hostQueuedMs = parts.getOrNull(3)?.toDoubleOrNull() ?: 0.0
        return ChirpGoInfo(round, total, waitMs, hostQueuedMs)
    }
}
