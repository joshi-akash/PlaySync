package com.pairsync.audio.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.OpenableColumns
import android.util.Log
import com.pairsync.audio.net.NetworkUtils
import com.pairsync.audio.net.PairSyncProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

data class ConnectedReceiver(
    val key: String,
    val name: String,
    val address: InetAddress,
    val port: Int,
    val lastSeenMs: Long,
)

data class HostTelemetry(
    val running: Boolean = false,
    val localIps: List<String> = emptyList(),
    val receiverCount: Int = 0,
    val receiverNames: List<String> = emptyList(),
    val packetsSent: Long = 0,
    val captureRms: Float = 0f,
    val calibrating: Boolean = false,
    val localFilePlaying: Boolean = false,
    val localFileName: String = "",
    /** Unified signed delay (-500..+500 ms). Positive delays Client; negative delays Host. */
    val syncDelayMs: Int = 0,
    val hostDelayMs: Int = 0,
    val remoteDelayMs: Int = 0,
    val clientAckedDelayMs: Int? = null,
    val lastCalibrationNote: String? = null,
    val statusMessage: String = "Idle",
    val error: String? = null,
)

/**
 * 2-Phone Wireless Host Engine:
 *   - ALL UDP control sends execute on a dedicated background executor (zero NetworkOnMainThreadException!)
 *   - Unified signed Sync Delay (-500..+500 ms):
 *       +ms -> reliably pushes TYPE_SET_DELAY to Client(s) with 3x retry + TYPE_DELAY_ACK verification
 *       -ms -> delays Host's own Local Song / 1 Hz Tick playback so Client catches up
 *   - 5-round matched-path acoustic calibration (Round 1 warmup, Rounds 2-5 measured via
 *     MODE_STREAM CONTENT_TYPE_MUSIC AudioTrack — identical latency path to real music!)
 */
class HostNetworkEngine(
    private val context: Context,
) {
    private val _telemetry = MutableStateFlow(HostTelemetry())
    val telemetry: StateFlow<HostTelemetry> = _telemetry.asStateFlow()

    private val running = AtomicBoolean(false)
    private val calibrating = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val delaySeq = AtomicInteger(0)
    private val packetsSent = AtomicLong(0)
    private val receivers = ConcurrentHashMap<String, ConnectedReceiver>()

    private val hostDelayBuffer = RingBuffer(capacityFrames = PairSyncProtocol.SAMPLE_RATE * 2, channels = 2)
    private val pendingHostDelayDelta = AtomicInteger(0)

    @Volatile
    private var syncDelayMs: Int = 0

    @Volatile
    private var hostDelayMs: Int = 0

    @Volatile
    private var remoteDelayMs: Int = 0

    @Volatile
    private var clientAckedDelayMs: Int? = null

    @Volatile
    private var lastCalibrationNote: String? = null

    @Volatile
    private var latestRms: Float = 0f

    @Volatile
    private var testTickEnabled: Boolean = false

    @Volatile
    private var localFilePlaying: Boolean = false

    @Volatile
    private var localFileName: String = ""

    @Volatile
    private var hostTrackIsFloat: Boolean = false

    private var activeDecoder: LocalAudioDecoder? = null
    private var socket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var controlThread: Thread? = null
    private var tickThread: Thread? = null
    private var localPlayerThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null
    private var controlExecutor: ScheduledExecutorService? = null

    private val reusableTxPacket = DatagramPacket(ByteArray(PairSyncProtocol.MAX_PACKET_BYTES), 0)

    val isRunning: Boolean
        get() = running.get()

    /**
     * Unified signed Sync Delay control owned entirely by the Host:
     *   - positive (+1..+500 ms): delays Client (works for ALL apps & sources)
     *   - negative (-500..-1 ms): delays Host (Local Song & 1 Hz Tick)
     */
    fun setSyncDelayMs(signedMs: Int) {
        val clamped = signedMs.coerceIn(-500, 500)
        syncDelayMs = clamped
        if (clamped >= 0) {
            applyHostDelayInternal(0)
            pushRemoteDelayReliable(clamped)
        } else {
            applyHostDelayInternal(-clamped)
            pushRemoteDelayReliable(0)
        }
        _telemetry.value = _telemetry.value.copy(
            syncDelayMs = syncDelayMs,
            hostDelayMs = hostDelayMs,
            remoteDelayMs = remoteDelayMs,
        )
    }

    private fun applyHostDelayInternal(ms: Int) {
        val clamped = ms.coerceIn(0, 500)
        val deltaMs = clamped - hostDelayMs
        hostDelayMs = clamped
        if (deltaMs != 0) {
            val deltaFrames = (deltaMs * PairSyncProtocol.SAMPLE_RATE) / 1000
            pendingHostDelayDelta.addAndGet(deltaFrames)
        }
    }

    private fun pushRemoteDelayReliable(ms: Int) {
        val clamped = ms.coerceIn(0, 500)
        remoteDelayMs = clamped
        val token = delaySeq.incrementAndGet()
        val payload = PairSyncProtocol.encodeSetDelayPayload(clamped)
        val exec = controlExecutor ?: return

        // Send immediately on background thread, then retry twice in case a UDP packet drops.
        val delaysMs = longArrayOf(0L, 45L, 110L)
        for (wait in delaysMs) {
            runCatching {
                exec.schedule({
                    if (!running.get() || delaySeq.get() != token) return@schedule
                    if (clientAckedDelayMs == clamped && wait > 0L) return@schedule
                    val sock = socket ?: return@schedule
                    for (rx in receivers.values) {
                        sendControlNow(sock, rx.address, rx.port, PairSyncProtocol.TYPE_SET_DELAY, payload, token)
                    }
                }, wait, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun setTestTickEnabled(enabled: Boolean) {
        testTickEnabled = enabled
        if (enabled && running.get()) {
            stopLocalAudio()
            if (tickThread == null) startTickThread()
        } else if (!enabled) {
            stopTickThread()
        }
    }

    fun playLocalAudio(uri: Uri) {
        if (!running.get()) {
            startNetworkOnly()
        }
        if (!running.get()) return
        stopTickThread()
        testTickEnabled = false
        stopLocalAudio()

        val name = queryFileName(uri)
        localFileName = name
        localFilePlaying = true
        val sock = socket ?: return

        val decoder = LocalAudioDecoder(context, uri, PairSyncProtocol.SAMPLE_RATE, PairSyncProtocol.PACKET_FRAMES)
        activeDecoder = decoder

        localPlayerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val pcmBytes = ByteArray(PairSyncProtocol.AUDIO_PAYLOAD_BYTES)
            val udpBuf = ByteArray(PairSyncProtocol.MAX_PACKET_BYTES)
            val floatChunk = FloatArray(PairSyncProtocol.PACKET_FRAMES * 2)
            val renderShorts = ShortArray(PairSyncProtocol.PACKET_FRAMES * 2)
            val renderFloats = FloatArray(PairSyncProtocol.PACKET_FRAMES * 2)
            val invScale = 1f / 32768f

            hostDelayBuffer.clear()
            pendingHostDelayDelta.set(0)
            hostDelayBuffer.primeSilence(((20 + hostDelayMs) * PairSyncProtocol.SAMPLE_RATE) / 1000)

            val track = buildMusicTrack()
            try {
                track.play()
                decoder.decodeLoop { stereoShorts, frameCount ->
                    if (!running.get() || !localFilePlaying) return@decodeLoop

                    while (calibrating.get() && running.get() && localFilePlaying) {
                        Thread.sleep(20)
                    }

                    val sampleCount = frameCount * 2
                    var sumSq = 0.0
                    for (i in 0 until sampleCount) {
                        val v = stereoShorts[i] * invScale
                        floatChunk[i] = v
                        sumSq += (v * v).toDouble()
                    }
                    latestRms = sqrt(sumSq / sampleCount).toFloat()

                    if (receivers.isNotEmpty()) {
                        sendAudioFrameToReceivers(sock, stereoShorts, sampleCount, pcmBytes, udpBuf)
                    }

                    hostDelayBuffer.write(floatChunk, frameCount)
                    val delta = pendingHostDelayDelta.getAndSet(0)
                    if (delta != 0) hostDelayBuffer.adjustDelay(delta)

                    hostDelayBuffer.read(renderFloats, frameCount)
                    if (hostTrackIsFloat) {
                        track.write(renderFloats, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
                    } else {
                        for (i in 0 until sampleCount) {
                            renderShorts[i] = DriftController.floatToPcm16Dithered(renderFloats[i])
                        }
                        track.write(renderShorts, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
                localFilePlaying = false
                localFileName = ""
                if (activeDecoder === decoder) activeDecoder = null
                _telemetry.value = _telemetry.value.copy(
                    localFilePlaying = false,
                    localFileName = "",
                    statusMessage = if (running.get()) {
                        if (receivers.isEmpty()) "Hosting • waiting for Client phone"
                        else "Streaming ready • ${receivers.size} phone(s) connected"
                    } else "Stopped",
                )
            }
        }, "PairSync-HostFile").apply {
            isDaemon = true
            start()
        }
    }

    fun stopLocalAudio() {
        localFilePlaying = false
        activeDecoder?.requestStop()
        activeDecoder = null
        localPlayerThread?.join(500)
        localPlayerThread = null
        localFileName = ""
    }

    fun startNetworkOnly() {
        if (running.get()) return
        val sock = openHostSocket() ?: return
        socket = sock
        seq.set(0)
        packetsSent.set(0)
        latestRms = 0f
        calibrating.set(false)
        clientAckedDelayMs = null
        receivers.clear()
        running.set(true)
        startExecutorsAndControl(sock)
        _telemetry.value = HostTelemetry(
            running = true,
            localIps = NetworkUtils.localIpv4Addresses(),
            syncDelayMs = syncDelayMs,
            hostDelayMs = hostDelayMs,
            remoteDelayMs = remoteDelayMs,
            statusMessage = "Hosting local audio • waiting for Client",
        )
    }

    @SuppressLint("MissingPermission")
    fun start(mediaProjection: MediaProjection) {
        stop()

        val sock = openHostSocket() ?: return

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .excludeUid(Process.myUid())
            .build()

        val recordFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(PairSyncProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minRecBytes = AudioRecord.getMinBufferSize(
            PairSyncProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(PairSyncProtocol.AUDIO_PAYLOAD_BYTES * 8)

        val record = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(captureConfig)
            .setAudioFormat(recordFormat)
            .setBufferSizeInBytes(minRecBytes * 2)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            sock.close()
            publishError("AudioPlaybackCapture failed to initialize.")
            return
        }

        socket = sock
        audioRecord = record
        seq.set(0)
        packetsSent.set(0)
        latestRms = 0f
        calibrating.set(false)
        clientAckedDelayMs = null
        receivers.clear()
        running.set(true)

        record.startRecording()
        startExecutorsAndControl(sock)

        captureThread = Thread({ runCaptureAndSendLoop(record, sock) }, "PairSync-HostAudio").apply {
            isDaemon = true
            start()
        }

        _telemetry.value = HostTelemetry(
            running = true,
            localIps = NetworkUtils.localIpv4Addresses(),
            syncDelayMs = syncDelayMs,
            hostDelayMs = hostDelayMs,
            remoteDelayMs = remoteDelayMs,
            statusMessage = "Hosting • waiting for Client phone",
        )
    }

    private fun openHostSocket(): DatagramSocket? {
        return try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 500
                sendBufferSize = 512 * 1024
                bind(InetSocketAddress(PairSyncProtocol.STREAM_PORT))
            }
        } catch (t: Throwable) {
            publishError("Failed to open UDP port ${PairSyncProtocol.STREAM_PORT}: ${t.message}")
            null
        }
    }

    private fun startExecutorsAndControl(sock: DatagramSocket) {
        controlExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PairSync-HostCtrlTx").apply { isDaemon = true }
        }
        controlThread = Thread({ runControlLoop(sock) }, "PairSync-HostCtrlRx").apply {
            isDaemon = true
            start()
        }
        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PairSync-HostBeacon").apply { isDaemon = true }
        }
        scheduler = sched
        sched.scheduleAtFixedRate({ sendBeaconAndPublishTelemetry(sock) }, 0L, 1_000L, TimeUnit.MILLISECONDS)
    }

    private fun runCaptureAndSendLoop(record: AudioRecord, sock: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcmShorts = ShortArray(PairSyncProtocol.PACKET_FRAMES * PairSyncProtocol.CHANNELS)
        val pcmBytes = ByteArray(PairSyncProtocol.AUDIO_PAYLOAD_BYTES)
        val udpBuf = ByteArray(PairSyncProtocol.MAX_PACKET_BYTES)
        val invScale = 1f / 32768f

        while (running.get()) {
            val readSamples = record.read(pcmShorts, 0, pcmShorts.size, AudioRecord.READ_BLOCKING)
            if (readSamples > 0) {
                if (calibrating.get() || testTickEnabled || localFilePlaying) continue

                var sumSq = 0.0
                for (i in 0 until readSamples) {
                    val v = pcmShorts[i] * invScale
                    sumSq += (v * v).toDouble()
                }
                latestRms = sqrt(sumSq / readSamples).toFloat()

                if (receivers.isEmpty()) continue
                sendAudioFrameToReceivers(sock, pcmShorts, readSamples, pcmBytes, udpBuf)
            } else if (readSamples == AudioRecord.ERROR_INVALID_OPERATION ||
                readSamples == AudioRecord.ERROR_BAD_VALUE
            ) {
                if (running.get()) {
                    publishError("Host audio capture stopped (code $readSamples).")
                }
                break
            }
        }
    }

    private fun runControlLoop(sock: DatagramSocket) {
        val buf = ByteArray(1024)
        while (running.get()) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val header = PairSyncProtocol.decodeHeader(pkt.data, pkt.length) ?: continue
                val addr = pkt.address ?: continue
                val port = pkt.port
                val key = "${addr.hostAddress}:$port"
                val now = System.currentTimeMillis()

                when (header.type) {
                    PairSyncProtocol.TYPE_HELLO -> {
                        val name = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                            .ifBlank { "Client" }
                            .take(48)
                        receivers[key] = ConnectedReceiver(key, name, addr, port, now)
                        sendControlNow(sock, addr, port, PairSyncProtocol.TYPE_ACK, Build.MODEL)
                        sendControlNow(
                            sock, addr, port, PairSyncProtocol.TYPE_SET_DELAY,
                            PairSyncProtocol.encodeSetDelayPayload(remoteDelayMs),
                            delaySeq.incrementAndGet(),
                        )
                    }

                    PairSyncProtocol.TYPE_PING -> {
                        receivers[key]?.let { existing ->
                            receivers[key] = existing.copy(lastSeenMs = now)
                        } ?: run {
                            receivers[key] = ConnectedReceiver(key, "Client", addr, port, now)
                        }
                        sendControlNow(sock, addr, port, PairSyncProtocol.TYPE_ACK, "OK")
                    }

                    PairSyncProtocol.TYPE_BYE -> {
                        receivers.remove(key)
                        if (receivers.isEmpty()) clientAckedDelayMs = null
                    }

                    PairSyncProtocol.TYPE_DELAY_ACK -> {
                        val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                        val acked = PairSyncProtocol.decodeSetDelayPayload(text)
                        if (acked != null) {
                            clientAckedDelayMs = acked
                            _telemetry.value = _telemetry.value.copy(clientAckedDelayMs = acked)
                            Log.d("PairSync", "Client ACK delay=$acked ms")
                        }
                    }

                    PairSyncProtocol.TYPE_CALIBRATION_REPORT -> {
                        val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                        val report = PairSyncProtocol.decodeCalibrationReport(text)
                        if (report != null) {
                            Log.d("PairSync", "Host received calibration report: $report")
                            syncDelayMs = report.signedDelayMs
                            if (report.signedDelayMs >= 0) {
                                applyHostDelayInternal(0)
                                remoteDelayMs = report.signedDelayMs
                                clientAckedDelayMs = report.signedDelayMs
                                lastCalibrationNote = "Auto-calibrated: +${report.signedDelayMs} ms on Client (±${report.spreadMs} ms, ${report.matchedRounds} rounds)"
                            } else {
                                applyHostDelayInternal(-report.signedDelayMs)
                                remoteDelayMs = 0
                                clientAckedDelayMs = 0
                                lastCalibrationNote = "Auto-calibrated: ${report.signedDelayMs} ms (delays Host on Local Song / Tick; swap phones for YouTube)"
                            }
                            _telemetry.value = _telemetry.value.copy(
                                syncDelayMs = syncDelayMs,
                                hostDelayMs = hostDelayMs,
                                remoteDelayMs = remoteDelayMs,
                                clientAckedDelayMs = clientAckedDelayMs,
                                lastCalibrationNote = lastCalibrationNote,
                            )
                        }
                    }

                    PairSyncProtocol.TYPE_CALIBRATE_REQ -> {
                        val rx = receivers[key] ?: ConnectedReceiver(key, "Client", addr, port, now).also {
                            receivers[key] = it
                        }
                        if (calibrating.compareAndSet(false, true)) {
                            Thread({ runCalibrationSequence(sock, rx) }, "PairSync-HostChirp").apply {
                                isDaemon = true
                                start()
                            }
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    /**
     * Plays 500 ms silent warmup on a MODE_STREAM CONTENT_TYPE_MUSIC AudioTrack (exact same
     * pipeline & buffer as real music!) then emits 5 chirp rounds (Round 1 = BT wakeup warmup,
     * Rounds 2-5 = measured by Receiver).
     */
    private fun runCalibrationSequence(sock: DatagramSocket, rx: ConnectedReceiver) {
        val sr = PairSyncProtocol.SAMPLE_RATE
        val chirpMono = ChirpSignal.generate(sampleRate = sr, durationMs = ChirpSignal.DEFAULT_DURATION_MS, amplitude = 0.72)
        val chirpStereoFloat = ChirpSignal.toStereoFloat(chirpMono)
        val chirpStereoShort = ChirpSignal.toStereoPcm16(chirpMono)
        val silenceBlockFloat = FloatArray(PairSyncProtocol.PACKET_FRAMES * 2)
        val silenceBlockShort = ShortArray(PairSyncProtocol.PACKET_FRAMES * 2)

        val track = buildMusicTrack()
        var hostFramesWritten = 0L
        try {
            track.play()
            // 500 ms warmup keeps Bluetooth A2DP active with steady latency before Round 1.
            repeat(100) {
                if (!running.get()) return
                val written = if (hostTrackIsFloat) {
                    track.write(silenceBlockFloat, 0, silenceBlockFloat.size, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(silenceBlockShort, 0, silenceBlockShort.size, AudioTrack.WRITE_BLOCKING)
                }
                if (written > 0) hostFramesWritten += written / 2
            }

            val totalRounds = 5
            val waitMs = 900
            for (round in 1..totalRounds) {
                if (!running.get()) break
                // Exact ms currently queued in Host's AudioTrack ahead of the chirp we're about to write!
                // Eliminates the -30/-30/+90 ms AudioTrack ring-buffer phase sawtooth across rounds.
                val headPos = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val queuedFrames = (hostFramesWritten - headPos).coerceAtLeast(0L)
                val hostQueuedMs = queuedFrames * 1000.0 / sr

                val goPayload = PairSyncProtocol.encodeChirpGoPayload(round, totalRounds, waitMs, hostQueuedMs)
                sendControlNow(sock, rx.address, rx.port, PairSyncProtocol.TYPE_CHIRP_GO, goPayload, round)

                // Immediately write the chirp into the ALREADY ACTIVE music stream!
                val chirpWritten = if (hostTrackIsFloat) {
                    track.write(chirpStereoFloat, 0, chirpStereoFloat.size, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(chirpStereoShort, 0, chirpStereoShort.size, AudioTrack.WRITE_BLOCKING)
                }
                if (chirpWritten > 0) hostFramesWritten += chirpWritten / 2
                Log.d("PairSync", "CAL host round $round: hostQueued=${"%.1f".format(hostQueuedMs)}ms")

                // Keep stream continuously warm with silence between rounds (never call stop()!).
                repeat(420) { // ~2.1 s
                    if (!running.get()) return
                    val w = if (hostTrackIsFloat) {
                        track.write(silenceBlockFloat, 0, silenceBlockFloat.size, AudioTrack.WRITE_BLOCKING)
                    } else {
                        track.write(silenceBlockShort, 0, silenceBlockShort.size, AudioTrack.WRITE_BLOCKING)
                    }
                    if (w > 0) hostFramesWritten += w / 2
                }
            }
            sendControlNow(sock, rx.address, rx.port, PairSyncProtocol.TYPE_CALIBRATE_DONE, "OK")
        } catch (_: Throwable) {
            runCatching {
                sendControlNow(sock, rx.address, rx.port, PairSyncProtocol.TYPE_CALIBRATE_DONE, "ERR")
            }
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            calibrating.set(false)
        }
    }

    private fun buildMusicTrack(): AudioTrack {
        val sr = PairSyncProtocol.SAMPLE_RATE
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val floatMinBytes = AudioTrack.getMinBufferSize(
            sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT,
        )
        if (floatMinBytes > 0) {
            val bufBytes = floatMinBytes.coerceAtLeast((sr * 8 * 50) / 1000)
            val floatTrack = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sr)
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
                    .setBufferSizeInBytes(bufBytes)
                    .build()
            }.getOrNull()
            if (floatTrack != null && floatTrack.state == AudioTrack.STATE_INITIALIZED) {
                hostTrackIsFloat = true
                return floatTrack
            }
            runCatching { floatTrack?.release() }
        }
        hostTrackIsFloat = false
        val minBytes = AudioTrack.getMinBufferSize(
            sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast((sr * 4 * 50) / 1000)
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .setBufferSizeInBytes(minBytes)
            .build()
    }

    private fun sendControlNow(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        type: Byte,
        text: String,
        seqNum: Int = 0,
    ) {
        val bytes = PairSyncProtocol.encodeControlPacket(type = type, seq = seqNum, payloadText = text)
        runCatching { sock.send(DatagramPacket(bytes, bytes.size, addr, port)) }
            .onFailure { Log.w("PairSync", "Host control send failed type=$type: ${it.message}") }
    }

    private fun sendBeaconAndPublishTelemetry(sock: DatagramSocket) {
        if (!running.get()) return
        val now = System.currentTimeMillis()
        receivers.entries.removeIf { now - it.value.lastSeenMs > RECEIVER_TIMEOUT_MS }

        val beaconPayload = PairSyncProtocol.encodeBeaconPayload(
            streamPort = PairSyncProtocol.STREAM_PORT,
            deviceName = Build.MODEL,
            hosting = true,
        )
        val beaconBytes = PairSyncProtocol.encodeControlPacket(
            type = PairSyncProtocol.TYPE_BEACON,
            payloadText = beaconPayload,
        )
        for (bcast in NetworkUtils.broadcastAddresses()) {
            runCatching {
                sock.send(DatagramPacket(beaconBytes, beaconBytes.size, bcast, PairSyncProtocol.DISCOVERY_PORT))
            }
        }

        val currentReceivers = receivers.values.toList()
        val ips = NetworkUtils.localIpv4Addresses()
        val msg = when {
            calibrating.get() -> "Auto-calibrating (5 chirp rounds)..."
            localFilePlaying -> "Playing \"$localFileName\""
            testTickEnabled -> "Playing 1 Hz sync tick"
            currentReceivers.isEmpty() -> "Hosting • waiting for Client phone"
            latestRms < 0.0005f -> "Connected (${currentReceivers.size}) • silence or blocked app"
            else -> "Streaming 48 kHz PCM to ${currentReceivers.size} phone(s)"
        }

        _telemetry.value = HostTelemetry(
            running = true,
            localIps = ips,
            receiverCount = currentReceivers.size,
            receiverNames = currentReceivers.map { it.name },
            packetsSent = packetsSent.get(),
            captureRms = latestRms,
            calibrating = calibrating.get(),
            localFilePlaying = localFilePlaying,
            localFileName = localFileName,
            syncDelayMs = syncDelayMs,
            hostDelayMs = hostDelayMs,
            remoteDelayMs = remoteDelayMs,
            clientAckedDelayMs = clientAckedDelayMs,
            lastCalibrationNote = lastCalibrationNote,
            statusMessage = msg,
        )
    }

    private fun sendAudioFrameToReceivers(
        sock: DatagramSocket,
        pcmShorts: ShortArray,
        sampleCount: Int,
        pcmBytes: ByteArray,
        udpBuf: ByteArray,
    ) {
        val payloadLen = PairSyncProtocol.shortsToPcm16LeBytes(pcmShorts, sampleCount, pcmBytes)
        val packetLen = PairSyncProtocol.encodeAudioPacket(
            out = udpBuf,
            seq = seq.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            pcmBytes = pcmBytes,
            pcmLength = payloadLen,
        )
        var sentAny = false
        synchronized(reusableTxPacket) {
            reusableTxPacket.setData(udpBuf, 0, packetLen)
            for (rx in receivers.values) {
                try {
                    reusableTxPacket.address = rx.address
                    reusableTxPacket.port = rx.port
                    sock.send(reusableTxPacket)
                    sentAny = true
                } catch (_: Throwable) {
                }
            }
        }
        if (sentAny) {
            packetsSent.incrementAndGet()
        }
    }

    private fun startTickThread() {
        val sock = socket ?: return
        tickThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val sr = PairSyncProtocol.SAMPLE_RATE
            val chunkFrames = PairSyncProtocol.PACKET_FRAMES
            val chunkSamples = chunkFrames * PairSyncProtocol.CHANNELS
            val pcmShorts = ShortArray(chunkSamples)
            val pcmFloats = FloatArray(chunkSamples)
            val renderFloats = FloatArray(chunkSamples)
            val renderShorts = ShortArray(chunkSamples)
            val pcmBytes = ByteArray(PairSyncProtocol.AUDIO_PAYLOAD_BYTES)
            val udpBuf = ByteArray(PairSyncProtocol.MAX_PACKET_BYTES)
            val tickLenFrames = sr * 35 / 1000
            var frameInSec = 0

            hostDelayBuffer.clear()
            pendingHostDelayDelta.set(0)
            hostDelayBuffer.primeSilence(((20 + hostDelayMs) * sr) / 1000)

            val track = buildMusicTrack()
            try {
                track.play()
                while (running.get() && testTickEnabled) {
                    for (f in 0 until chunkFrames) {
                        val sample = if (frameInSec < tickLenFrames) {
                            val t = frameInSec.toDouble() / sr
                            val env = kotlin.math.exp(-t * 110.0)
                            (kotlin.math.sin(2.0 * kotlin.math.PI * 1600.0 * t) * 0.55 * env * Short.MAX_VALUE)
                                .toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                .toShort()
                        } else 0
                        pcmShorts[f * 2] = sample
                        pcmShorts[f * 2 + 1] = sample
                        val fv = sample / 32768f
                        pcmFloats[f * 2] = fv
                        pcmFloats[f * 2 + 1] = fv
                        frameInSec = (frameInSec + 1) % sr
                    }
                    if (!calibrating.get() && receivers.isNotEmpty()) {
                        sendAudioFrameToReceivers(sock, pcmShorts, chunkSamples, pcmBytes, udpBuf)
                    }
                    hostDelayBuffer.write(pcmFloats, chunkFrames)
                    val delta = pendingHostDelayDelta.getAndSet(0)
                    if (delta != 0) hostDelayBuffer.adjustDelay(delta)
                    hostDelayBuffer.read(renderFloats, chunkFrames)
                    if (hostTrackIsFloat) {
                        track.write(renderFloats, 0, chunkSamples, AudioTrack.WRITE_BLOCKING)
                    } else {
                        for (i in 0 until chunkSamples) {
                            renderShorts[i] = DriftController.floatToPcm16Dithered(renderFloats[i])
                        }
                        track.write(renderShorts, 0, chunkSamples, AudioTrack.WRITE_BLOCKING)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }, "PairSync-HostTick").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopTickThread() {
        val t = tickThread
        tickThread = null
        t?.join(400)
    }

    private fun queryFileName(uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "Local track"
            }
        }
        return uri.lastPathSegment ?: "Local track"
    }

    private fun publishError(message: String) {
        _telemetry.value = _telemetry.value.copy(
            running = false,
            error = message,
            statusMessage = message,
        )
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        calibrating.set(false)
        testTickEnabled = false
        stopLocalAudio()
        stopTickThread()

        scheduler?.shutdownNow()
        scheduler = null
        controlExecutor?.shutdownNow()
        controlExecutor = null

        val rec = audioRecord
        val sock = socket
        audioRecord = null
        socket = null

        runCatching { rec?.stop() }
        runCatching { sock?.close() }

        captureThread?.join(500)
        controlThread?.join(500)
        captureThread = null
        controlThread = null

        runCatching { rec?.release() }
        receivers.clear()
        clientAckedDelayMs = null
        latestRms = 0f

        if (wasRunning || _telemetry.value.running) {
            _telemetry.value = HostTelemetry(
                running = false,
                syncDelayMs = syncDelayMs,
                hostDelayMs = hostDelayMs,
                remoteDelayMs = remoteDelayMs,
                statusMessage = "Stopped",
            )
        }
    }

    companion object {
        private const val RECEIVER_TIMEOUT_MS = 6_500L
    }
}
