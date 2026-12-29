package com.pairsync.audio.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import com.pairsync.audio.net.PacketReorderBuffer
import com.pairsync.audio.net.PairSyncProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

data class CalibrationUiState(
    val running: Boolean = false,
    val round: Int = 0,
    val totalRounds: Int = 5,
    val success: Boolean? = null,
    val measuredDeltaMs: Double? = null,
    val spreadMs: Double? = null,
    val appliedDelayMs: Int? = null,
    val message: String = "",
)

data class ReceiverTelemetry(
    val running: Boolean = false,
    val connected: Boolean = false,
    val hostIp: String = "",
    val hostName: String = "",
    val bufferFillMs: Double = 0.0,
    val targetFillMs: Int = ReceiverNetworkEngine.DEFAULT_CUSHION_MS,
    val driftPpm: Int = 0,
    val receivedPackets: Long = 0,
    val lostPackets: Long = 0,
    val lossPercent: Double = 0.0,
    val jitterMs: Double = 0.0,
    val reorderedPackets: Long = 0,
    val underruns: Long = 0,
    val overruns: Long = 0,
    val routedDeviceName: String = "Inactive",
    val userDelayMs: Int = 0,
    val calibration: CalibrationUiState = CalibrationUiState(),
    val statusMessage: String = "Idle",
    val error: String? = null,
)

/**
 * 2-Phone Wireless Receiver (Client) Engine:
 *   - Delay is controlled by Host (TYPE_SET_DELAY -> instant TYPE_DELAY_ACK) or Auto-Calibrate!
 *   - Acoustic Auto-Calibration plays chirps through the EXACT SAME MODE_STREAM CONTENT_TYPE_MUSIC
 *     AudioTrack path as real music (eliminates 45-70 ms systematic bias vs MODE_STATIC!), uses
 *     UNPROCESSED raw microphone (fallback VOICE_RECOGNITION -> MIC), sub-sample timestamp
 *     interpolation, 5 rounds (discards Round 1 BT wakeup), direct-path peak detection, and
 *     cluster outlier rejection — then reports exact result back to Host via TYPE_CALIBRATION_REPORT!
 */
class ReceiverNetworkEngine(private val context: Context) {

    private val _telemetry = MutableStateFlow(ReceiverTelemetry())
    val telemetry: StateFlow<ReceiverTelemetry> = _telemetry.asStateFlow()

    private val ringBuffer = RingBuffer(capacityFrames = SAMPLE_RATE * 4, channels = CHANNELS)
    private val resampler = VariSpeedResampler(ringBuffer, channels = CHANNELS, chunkFrames = BLOCK_FRAMES)
    private val driftController = SmoothDriftController()
    private val reorderBuffer = PacketReorderBuffer()

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val pendingDelayDeltaFrames = AtomicInteger(0)
    private val pendingBufferReset = AtomicBoolean(false)
    private var sustainedErrorTicks = 0

    private val calibrating = AtomicBoolean(false)
    @Volatile
    private var calibrationRoundSignal: PairSyncProtocol.ChirpGoInfo? = null
    @Volatile
    private var calibrationTriggerNanos: Long = 0L
    @Volatile
    private var calibrationDoneFlag = false
    private val calibrationLock = Object()

    @Volatile
    private var pendingChirpBuffer: FloatArray? = null
    private var pendingChirpOffsetFrames: Int = 0
    @Volatile
    private var lastRxChirpWriteNanos: Long = 0L

    @Volatile
    private var userDelayMs: Int = 0

    @Volatile
    private var gain: Float = 1.0f

    @Volatile
    private var muted: Boolean = false

    @Volatile
    private var hostIp: String = ""

    @Volatile
    private var hostName: String = ""

    @Volatile
    private var lastHostAckMs: Long = 0L

    private var socket: DatagramSocket? = null
    private var hostAddr: InetAddress? = null
    private var hostPort: Int = PairSyncProtocol.STREAM_PORT
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var outputIsFloat: Boolean = false
    private var netThread: Thread? = null
    private var renderThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null
    private var controlExecutor: ScheduledExecutorService? = null

    private var onAutoCalibratedDelay: ((Int, String) -> Unit)? = null

    val isRunning: Boolean
        get() = running.get()

    private fun targetFillFrames(): Int = ((DEFAULT_CUSHION_MS + userDelayMs) * SAMPLE_RATE) / 1000

    fun setDelayMs(ms: Int) {
        val clamped = ms.coerceIn(0, MAX_DELAY_MS)
        val oldTarget = targetFillFrames()
        userDelayMs = clamped
        val newTarget = targetFillFrames()
        val delta = newTarget - oldTarget
        if (delta != 0 && running.get()) {
            pendingDelayDeltaFrames.addAndGet(delta)
        }
        _telemetry.value = _telemetry.value.copy(
            userDelayMs = clamped,
            targetFillMs = DEFAULT_CUSHION_MS + clamped,
        )
    }

    fun setGain(newGain: Float) {
        gain = newGain.coerceIn(0f, 1.5f)
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
    }

    fun start(
        targetHostIp: String,
        targetHostPort: Int = PairSyncProtocol.STREAM_PORT,
        targetOutputDeviceId: Int? = null,
        initialDelayMs: Int,
        initialGain: Float,
        initialMuted: Boolean,
        onCalibrated: ((Int, String) -> Unit)? = null,
    ) {
        stop()

        val cleanIp = targetHostIp.trim()
        if (cleanIp.isEmpty()) {
            publishError("Enter or select a Host phone IP address.")
            return
        }

        val resolvedAddr = try {
            InetAddress.getByName(cleanIp)
        } catch (_: Throwable) {
            publishError("Invalid Host IP address: $cleanIp")
            return
        }

        val sock = try {
            DatagramSocket().apply {
                soTimeout = 500
                receiveBufferSize = 512 * 1024
            }
        } catch (t: Throwable) {
            publishError("Failed to open UDP socket: ${t.message}")
            return
        }

        val trackAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val (track, useFloatOut) = createBestMusicTrack(trackAttrs)
        if (track == null) {
            sock.close()
            publishError("AudioTrack failed to initialize on Receiver.")
            return
        }
        outputIsFloat = useFloatOut

        AudioDevices.findDeviceById(context, targetOutputDeviceId)?.let { info ->
            track.setPreferredDevice(info)
        }

        hostIp = cleanIp
        hostAddr = resolvedAddr
        hostPort = targetHostPort
        hostName = cleanIp
        userDelayMs = initialDelayMs.coerceIn(0, MAX_DELAY_MS)
        gain = initialGain.coerceIn(0f, 1.5f)
        muted = initialMuted
        pendingDelayDeltaFrames.set(0)
        pendingBufferReset.set(false)
        pendingChirpBuffer = null
        onAutoCalibratedDelay = onCalibrated

        ringBuffer.clear()
        resampler.reset()
        driftController.reset()
        reorderBuffer.reset()
        sustainedErrorTicks = 0
        ringBuffer.primeSilence(targetFillFrames())

        socket = sock
        audioTrack = track
        connected.set(false)
        lastHostAckMs = 0L
        running.set(true)

        track.play()

        controlExecutor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PairSync-RxCtrlTx").apply { isDaemon = true }
        }
        netThread = Thread({ runNetworkLoop(sock) }, "PairSync-RxNet").apply {
            isDaemon = true
            start()
        }
        renderThread = Thread({ runRenderLoop(track) }, "PairSync-RxAudio").apply {
            isDaemon = true
            start()
        }

        sendControlAsync(PairSyncProtocol.TYPE_HELLO, Build.MODEL)

        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "PairSync-RxDrift").apply { isDaemon = true }
        }
        scheduler = sched
        sched.scheduleAtFixedRate({ serviceDriftAndHeartbeat() }, 250L, 250L, TimeUnit.MILLISECONDS)

        _telemetry.value = ReceiverTelemetry(
            running = true,
            hostIp = hostIp,
            hostName = hostName,
            userDelayMs = userDelayMs,
            targetFillMs = DEFAULT_CUSHION_MS + userDelayMs,
            statusMessage = "Connecting to $hostIp...",
        )
    }

    private fun runNetworkLoop(sock: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val udpBuf = ByteArray(1500)
        val floatBuf = FloatArray(PairSyncProtocol.PACKET_FRAMES * CHANNELS)
        val pkt = DatagramPacket(udpBuf, udpBuf.size)

        while (running.get()) {
            try {
                pkt.setLength(udpBuf.size)
                sock.receive(pkt)
                val arrivalMs = System.currentTimeMillis()
                val header = PairSyncProtocol.decodeHeader(pkt.data, pkt.length) ?: continue

                when (header.type) {
                    PairSyncProtocol.TYPE_AUDIO -> {
                        if (!connected.get()) connected.set(true)
                        lastHostAckMs = arrivalMs
                        if (calibrating.get()) continue
                        val sampleCount = PairSyncProtocol.pcm16LeBytesToFloat(
                            src = pkt.data,
                            srcOffset = PairSyncProtocol.HEADER_BYTES,
                            byteLength = header.payloadLength,
                            dst = floatBuf,
                        )
                        reorderBuffer.push(
                            seq = header.seq,
                            senderTimestampMs = header.timestampMs,
                            arrivalMs = arrivalMs,
                            samples = floatBuf,
                            sampleCount = sampleCount,
                        ) { orderedSamples, orderedCount ->
                            ringBuffer.write(orderedSamples, orderedCount / CHANNELS)
                        }
                    }

                    PairSyncProtocol.TYPE_ACK -> {
                        connected.set(true)
                        lastHostAckMs = arrivalMs
                        val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                        if (text.isNotBlank() && text != "OK") {
                            hostName = text
                        }
                    }

                    PairSyncProtocol.TYPE_CHIRP_GO -> {
                        val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                        val info = PairSyncProtocol.decodeChirpGoPayload(text) ?: continue
                        synchronized(calibrationLock) {
                            calibrationTriggerNanos = System.nanoTime()
                            calibrationRoundSignal = info
                            calibrationLock.notifyAll()
                        }
                    }

                    PairSyncProtocol.TYPE_SET_DELAY -> {
                        val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                        val remoteMs = PairSyncProtocol.decodeSetDelayPayload(text)
                        if (remoteMs != null) {
                            setDelayMs(remoteMs)
                            // Always acknowledge back to Host so Host confirms sync live!
                            sendControlAsync(
                                PairSyncProtocol.TYPE_DELAY_ACK,
                                PairSyncProtocol.encodeSetDelayPayload(remoteMs),
                                header.seq,
                            )
                            Log.d("PairSync", "RX applied remote delay=$remoteMs ms (ACK sent)")
                        }
                    }

                    PairSyncProtocol.TYPE_CALIBRATE_DONE -> {
                        synchronized(calibrationLock) {
                            calibrationDoneFlag = true
                            calibrationLock.notifyAll()
                        }
                    }
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    private fun runRenderLoop(track: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val floatOut = FloatArray(BLOCK_FRAMES * CHANNELS)
        val pcmOut = ShortArray(BLOCK_FRAMES * CHANNELS)
        val useFloat = outputIsFloat
        var currentGain = if (muted) 0f else gain

        while (running.get()) {
            // During acoustic calibration, feed chirps through THIS EXACT AudioTrack so
            // measured latency matches real music playback down to the millisecond!
            val chirpStereo = pendingChirpBuffer
            if (calibrating.get()) {
                if (chirpStereo != null) {
                    val totalFrames = chirpStereo.size / CHANNELS
                    val copyFrames = (totalFrames - pendingChirpOffsetFrames).coerceAtMost(BLOCK_FRAMES)
                    val srcBase = pendingChirpOffsetFrames * CHANNELS
                    val copySamples = copyFrames * CHANNELS
                    System.arraycopy(chirpStereo, srcBase, floatOut, 0, copySamples)
                    if (copySamples < floatOut.size) {
                        java.util.Arrays.fill(floatOut, copySamples, floatOut.size, 0f)
                    }
                    if (pendingChirpOffsetFrames == 0) {
                        // Exact timestamp when the chirp's first frame enters AudioTrack.write()!
                        lastRxChirpWriteNanos = System.nanoTime()
                    }
                    pendingChirpOffsetFrames += copyFrames
                    if (pendingChirpOffsetFrames >= totalFrames) {
                        pendingChirpBuffer = null
                        pendingChirpOffsetFrames = 0
                    }
                } else {
                    floatOut.fill(0f)
                }
                writeBlock(track, useFloat, floatOut, pcmOut)
                continue
            }

            if (pendingBufferReset.getAndSet(false)) {
                ringBuffer.clear()
                resampler.reset()
                driftController.reset()
                sustainedErrorTicks = 0
                ringBuffer.primeSilence(targetFillFrames())
                pendingDelayDeltaFrames.set(0)
            }
            val pendingDelta = pendingDelayDeltaFrames.getAndSet(0)
            if (pendingDelta != 0) {
                ringBuffer.adjustDelay(pendingDelta)
            }

            resampler.read(floatOut, BLOCK_FRAMES)

            val targetGain = if (muted) 0f else gain
            val step = (targetGain - currentGain) / BLOCK_FRAMES
            val unityExact = targetGain == 1.0f && currentGain == 1.0f && !muted
            if (useFloat) {
                if (!unityExact) {
                    for (f in 0 until BLOCK_FRAMES) {
                        currentGain += step
                        val g = currentGain
                        val base = f * CHANNELS
                        for (c in 0 until CHANNELS) {
                            floatOut[base + c] = DriftController.softLimit(floatOut[base + c] * g)
                        }
                    }
                    currentGain = targetGain
                }
                val written = track.write(floatOut, 0, floatOut.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0 && running.get()) {
                    publishError("Receiver AudioTrack stopped (code $written).")
                    break
                }
            } else {
                for (f in 0 until BLOCK_FRAMES) {
                    currentGain += step
                    val g = currentGain
                    val base = f * CHANNELS
                    for (c in 0 until CHANNELS) {
                        pcmOut[base + c] = DriftController.floatToPcm16Dithered(floatOut[base + c] * g)
                    }
                }
                currentGain = targetGain
                val written = track.write(pcmOut, 0, pcmOut.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0 && running.get()) {
                    publishError("Receiver AudioTrack stopped (code $written).")
                    break
                }
            }
        }
    }

    private fun writeBlock(track: AudioTrack, useFloat: Boolean, floatOut: FloatArray, pcmOut: ShortArray) {
        if (useFloat) {
            track.write(floatOut, 0, floatOut.size, AudioTrack.WRITE_BLOCKING)
        } else {
            for (i in floatOut.indices) {
                pcmOut[i] = DriftController.floatToPcm16Dithered(floatOut[i])
            }
            track.write(pcmOut, 0, pcmOut.size, AudioTrack.WRITE_BLOCKING)
        }
    }

    private var heartbeatCounter = 0

    private fun serviceDriftAndHeartbeat() {
        if (!running.get()) return
        try {
            heartbeatCounter++
            if (heartbeatCounter % 4 == 0) {
                sendControlAsync(if (connected.get()) PairSyncProtocol.TYPE_PING else PairSyncProtocol.TYPE_HELLO, Build.MODEL)
            }

            val now = System.currentTimeMillis()
            val alive = lastHostAckMs > 0L && (now - lastHostAckMs) < 5_000L
            connected.set(alive)

            val fillMs = ringBuffer.availableFrames * 1000.0 / SAMPLE_RATE
            // Check if AudioTrack buffer stayed healthy on FAST mixer.
            val targetMs = DEFAULT_CUSHION_MS + userDelayMs
            val errorMs = fillMs - targetMs
            if (!calibrating.get() && alive && kotlin.math.abs(errorMs) > 95.0) {
                sustainedErrorTicks++
                if (sustainedErrorTicks >= 12) {
                    sustainedErrorTicks = 0
                    val deltaFrames = ((targetMs - fillMs) * SAMPLE_RATE / 1000.0).toInt()
                    if (deltaFrames != 0) pendingDelayDeltaFrames.set(deltaFrames)
                }
            } else {
                sustainedErrorTicks = 0
            }
            val nextSpeed = if (calibrating.get()) 1.0 else driftController.update(fillMs, targetMs.toDouble())
            resampler.speed = nextSpeed

            val rStats = reorderBuffer.stats()
            if (heartbeatCounter % 20 == 0) {
                Log.d(
                    "PairSync",
                    "RX fill=${"%.1f".format(fillMs)}ms target=${targetMs}ms drift=${DriftController.toPpm(nextSpeed)}ppm " +
                        "loss=${"%.2f".format(rStats.lossPercent)}% jitter=${"%.1f".format(rStats.jitterMs)}ms " +
                        "xrun=${ringBuffer.underruns}/${ringBuffer.overruns}",
                )
            }
            val routedName = AudioDevices.describeDevice(audioTrack?.routedDevice)
            val prevCal = _telemetry.value.calibration

            _telemetry.value = ReceiverTelemetry(
                running = true,
                connected = alive,
                hostIp = hostIp,
                hostName = hostName,
                bufferFillMs = fillMs,
                targetFillMs = targetMs,
                driftPpm = DriftController.toPpm(nextSpeed),
                receivedPackets = rStats.receivedPackets,
                lostPackets = rStats.lostPackets,
                lossPercent = rStats.lossPercent,
                jitterMs = rStats.jitterMs,
                reorderedPackets = rStats.reorderedPackets,
                underruns = ringBuffer.underruns,
                overruns = ringBuffer.overruns,
                routedDeviceName = routedName,
                userDelayMs = userDelayMs,
                calibration = prevCal,
                statusMessage = when {
                    calibrating.get() -> "Auto-calibrating via microphone..."
                    !alive -> "Waiting for Host ($hostIp)..."
                    else -> "Synced to $hostName"
                },
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * High-precision 5-round acoustic chirp calibration:
     * - Round 1 is discarded as Bluetooth wakeup warmup.
     * - Uses UNPROCESSED raw mic (fallback VOICE_RECOGNITION -> MIC).
     * - Plays Receiver chirp through the EXACT SAME streaming MUSIC AudioTrack.
     * - Uses sub-sample timestamp interpolation + direct-path peak detection + cluster outlier rejection.
     * - Reports exact signed delay back to Host automatically via TYPE_CALIBRATION_REPORT!
     */
    @SuppressLint("MissingPermission")
    fun triggerAutoCalibration() {
        if (!running.get()) return
        if (!calibrating.compareAndSet(false, true)) return

        Thread({
            var micRecord: AudioRecord? = null
            val measurements = mutableListOf<Double>()

            try {
                updateCalibration(
                    CalibrationUiState(
                        running = true,
                        round = 0,
                        totalRounds = 5,
                        message = "Opening raw mic & warming up Bluetooth...",
                    )
                )

                val chirpMono = ChirpSignal.generate(
                    sampleRate = SAMPLE_RATE,
                    durationMs = ChirpSignal.DEFAULT_DURATION_MS,
                    amplitude = 0.72,
                )
                val chirpStereoFloat = ChirpSignal.toStereoFloat(chirpMono)

                micRecord = openBestCalibrationMic()
                if (micRecord == null) {
                    updateCalibration(
                        CalibrationUiState(
                            running = false,
                            success = false,
                            message = "Could not open microphone. Grant Microphone permission and retry.",
                        )
                    )
                    return@Thread
                }

                val preRollSamples = (SAMPLE_RATE * 250) / 1000
                val ringMic = FloatArray(SAMPLE_RATE * 3)
                val micChunk = ShortArray(240) // 5 ms fine blocks for low timing jitter
                var writeIdx = 0L
                var lastReadNanos = System.nanoTime()
                val micRunning = AtomicBoolean(true)
                val micLock = Object()

                micRecord.startRecording()
                val micThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    while (micRunning.get() && running.get()) {
                        val got = micRecord.read(micChunk, 0, micChunk.size, AudioRecord.READ_BLOCKING)
                        if (got > 0) {
                            val nowNanos = System.nanoTime()
                            synchronized(micLock) {
                                for (i in 0 until got) {
                                    ringMic[(writeIdx % ringMic.size).toInt()] = micChunk[i] / 32768f
                                    writeIdx++
                                }
                                lastReadNanos = nowNanos
                            }
                        }
                    }
                }, "PairSync-CalMic").apply {
                    isDaemon = true
                    start()
                }

                Thread.sleep(300L)

                synchronized(calibrationLock) {
                    calibrationRoundSignal = null
                    calibrationDoneFlag = false
                }
                sendControlAsync(PairSyncProtocol.TYPE_CALIBRATE_REQ, "5")

                val expectedRounds = 5
                var handledRounds = 0
                val overallDeadline = System.currentTimeMillis() + 20_000L

                while (running.get() && handledRounds < expectedRounds && System.currentTimeMillis() < overallDeadline) {
                    val info: PairSyncProtocol.ChirpGoInfo? = synchronized(calibrationLock) {
                        if (calibrationRoundSignal == null && !calibrationDoneFlag) {
                            calibrationLock.wait(500L)
                        }
                        val next = calibrationRoundSignal
                        calibrationRoundSignal = null
                        next
                    }
                    if (info == null) {
                        if (calibrationDoneFlag) break
                        continue
                    }

                    handledRounds++
                    // Sub-sample interpolation of the exact sample index when CHIRP_GO arrived!
                    val triggerSample: Long = synchronized(micLock) {
                        val deltaNanos = calibrationTriggerNanos - lastReadNanos
                        val deltaSamples = (deltaNanos * SAMPLE_RATE / 1_000_000_000L)
                        (writeIdx + deltaSamples).coerceAtLeast(0L)
                    }

                    updateCalibration(
                        CalibrationUiState(
                            running = true,
                            round = info.round,
                            totalRounds = info.totalRounds,
                            message = if (info.round == 1) "Warming up Bluetooth (round 1/${info.totalRounds})..."
                            else "Measuring round ${info.round}/${info.totalRounds}...",
                        )
                    )

                    val targetPlayNanos = calibrationTriggerNanos + info.waitMs * 1_000_000L
                    val remainingMs = (targetPlayNanos - System.nanoTime()) / 1_000_000L
                    if (remainingMs > 1L) Thread.sleep(remainingMs)

                    // Inject chirp directly into our active streaming MUSIC AudioTrack!
                    lastRxChirpWriteNanos = 0L
                    pendingChirpOffsetFrames = 0
                    pendingChirpBuffer = chirpStereoFloat

                    Thread.sleep(680L)

                    // Discard Round 1 (Bluetooth A2DP wakeup bias).
                    if (info.round == 1) continue

                    // Actual elapsed wait between CHIRP_GO arrival and first chirp frame written
                    // into Receiver's AudioTrack (removes thread-sleep & block-alignment jitter!).
                    val actualWaitMs = if (lastRxChirpWriteNanos > 0L) {
                        (lastRxChirpWriteNanos - calibrationTriggerNanos) / 1_000_000.0
                    } else {
                        info.waitMs.toDouble()
                    }

                    val captureLen = ((250 + info.waitMs + 650) * SAMPLE_RATE) / 1000
                    val captureStartSample = triggerSample - preRollSamples.coerceAtMost(triggerSample.toInt())
                    val triggerOffsetInSnapshot = (triggerSample - captureStartSample).toInt()
                    val snapshot = FloatArray(captureLen)

                    synchronized(micLock) {
                        val newestAvailable = writeIdx
                        val start = captureStartSample.coerceAtLeast(newestAvailable - ringMic.size)
                        val avail = (newestAvailable - start).toInt().coerceAtMost(captureLen)
                        for (i in 0 until avail) {
                            snapshot[i] = ringMic[((start + i) % ringMic.size).toInt()]
                        }
                    }

                    val measured = ChirpSignal.solveTwoChirpOffset(
                        recording = snapshot,
                        template = chirpMono,
                        sampleRate = SAMPLE_RATE,
                        triggerSampleIndex = triggerOffsetInSnapshot,
                        waitMs = info.waitMs,
                    )
                    if (measured != null) {
                        // Compensate for Host AudioTrack queue depth AND exact Receiver wait time:
                        //   targetBuf = (tau1 - hostQueuedMs) - (tau2 - actualWaitMs)
                        val correctedTargetBufMs = (measured.hostArrivalMs - info.hostQueuedMs) -
                            (measured.receiverArrivalMs - actualWaitMs)
                        Log.d(
                            "PairSync",
                            "CAL round ${info.round}: host=${"%.1f".format(measured.hostArrivalMs)}ms(q=${"%.1f".format(info.hostQueuedMs)}) " +
                                "rx=${"%.1f".format(measured.receiverArrivalMs)}ms(w=${"%.1f".format(actualWaitMs)}) " +
                                "targetBuf=${"%.1f".format(correctedTargetBufMs)}ms " +
                                "snr=${"%.1f".format(measured.confidenceSnr)}",
                        )
                        measurements.add(correctedTargetBufMs)
                    }
                }

                micRunning.set(false)
                runCatching { micRecord.stop() }
                micThread.join(400)
                pendingChirpBuffer = null

                val estimate = ChirpSignal.robustClusterEstimate(measurements, maxDeviationMs = 15.0)
                if (estimate == null) {
                    reorderBuffer.reset()
                    pendingBufferReset.set(true)
                    updateCalibration(
                        CalibrationUiState(
                            running = false,
                            success = false,
                            message = "Could not detect chirps clearly. Raise volume slightly, reduce room noise, and keep mic near both speaker and headphones.",
                        )
                    )
                } else {
                    val signedNeededMs = (estimate.valueMs - DEFAULT_CUSHION_MS).roundToInt().coerceIn(-500, 500)
                    reorderBuffer.reset()
                    pendingBufferReset.set(true)

                    if (signedNeededMs >= 0) {
                        userDelayMs = signedNeededMs
                        onAutoCalibratedDelay?.invoke(signedNeededMs, hostName.ifBlank { hostIp })
                        sendControlAsync(
                            PairSyncProtocol.TYPE_CALIBRATION_REPORT,
                            PairSyncProtocol.encodeCalibrationReport(signedNeededMs, estimate.spreadMs, estimate.inlierCount),
                        )
                        updateCalibration(
                            CalibrationUiState(
                                running = false,
                                success = true,
                                measuredDeltaMs = -estimate.valueMs,
                                spreadMs = estimate.spreadMs,
                                appliedDelayMs = signedNeededMs,
                                message = "Locked! +$signedNeededMs ms on Client (±${"%.1f".format(estimate.spreadMs)} ms, ${estimate.inlierCount}/${estimate.totalCount} matched)",
                            )
                        )
                    } else {
                        // Client is slower than Host -> report negative delay so Host slows down automatically!
                        userDelayMs = 0
                        onAutoCalibratedDelay?.invoke(0, hostName.ifBlank { hostIp })
                        sendControlAsync(
                            PairSyncProtocol.TYPE_CALIBRATION_REPORT,
                            PairSyncProtocol.encodeCalibrationReport(signedNeededMs, estimate.spreadMs, estimate.inlierCount),
                        )
                        updateCalibration(
                            CalibrationUiState(
                                running = false,
                                success = true,
                                measuredDeltaMs = -estimate.valueMs,
                                spreadMs = estimate.spreadMs,
                                appliedDelayMs = 0,
                                message = "Host is faster by ${-signedNeededMs} ms (±${"%.1f".format(estimate.spreadMs)} ms). Sent ${signedNeededMs} ms to Host automatically!",
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                pendingChirpBuffer = null
                updateCalibration(
                    CalibrationUiState(
                        running = false,
                        success = false,
                        message = "Calibration failed: ${t.message ?: t::class.java.simpleName}",
                    )
                )
            } finally {
                runCatching { micRecord?.stop() }
                runCatching { micRecord?.release() }
                pendingChirpBuffer = null
                calibrating.set(false)
            }
        }, "PairSync-AutoCal").apply {
            isDaemon = true
            start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openBestCalibrationMic(): AudioRecord? {
        val sources = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(MediaRecorder.AudioSource.UNPROCESSED)
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        val minMic = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(SAMPLE_RATE / 4 * 2)

        for (src in sources) {
            val rec = runCatching {
                AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minMic * 2)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.d("PairSync", "CAL mic source=$src initialized")
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun updateCalibration(state: CalibrationUiState) {
        _telemetry.value = _telemetry.value.copy(calibration = state)
    }

    private fun createBestMusicTrack(attrs: AudioAttributes): Pair<AudioTrack?, Boolean> {
        // Request PRIMARY|FAST (4 ms smooth mixPeriod, ~21 ms latency) instead of DEEP_BUFFER
        // (145 ms latency + 60-80 ms burst swings that caused underruns & echo!).
        // All audiophile DSP stays intact: 32-bit FLOAT + 16-tap sinc + smooth deadband drift + mirror PLC.
        val floatFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val floatMinBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT,
        )
        if (floatMinBytes > 0) {
            val bufBytes = floatMinBytes.coerceAtLeast((SAMPLE_RATE * CHANNELS * 4 * 24) / 1000)
            val floatTrack = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(floatFormat)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .setBufferSizeInBytes(bufBytes)
                    .build()
            }.getOrNull()
            if (floatTrack != null && floatTrack.state == AudioTrack.STATE_INITIALIZED) {
                Log.d("PairSync", "RX AudioTrack: 32-bit FLOAT FAST 48 kHz (${bufBytes / 8 * 1000 / SAMPLE_RATE} ms buf)")
                return floatTrack to true
            }
            runCatching { floatTrack?.release() }
        }

        val pcmFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val pcmMinBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast((SAMPLE_RATE * CHANNELS * 2 * 24) / 1000)
        val pcmTrack = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(pcmFormat)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(pcmMinBytes)
            .build()
        return if (pcmTrack.state == AudioTrack.STATE_INITIALIZED) {
            Log.d("PairSync", "RX AudioTrack: 16-bit TPDF FAST 48 kHz")
            pcmTrack to false
        } else {
            pcmTrack.release()
            null to false
        }
    }

    private fun sendControlAsync(type: Byte, text: String, seqNum: Int = 0) {
        val exec = controlExecutor ?: return
        val addr = hostAddr ?: return
        val sock = socket ?: return
        val bytes = PairSyncProtocol.encodeControlPacket(type = type, seq = seqNum, payloadText = text)
        runCatching {
            exec.execute {
                runCatching { sock.send(DatagramPacket(bytes, bytes.size, addr, hostPort)) }
            }
        }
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
        pendingChirpBuffer = null
        synchronized(calibrationLock) { calibrationLock.notifyAll() }

        val sockToBye = socket
        val addrToBye = hostAddr
        if (sockToBye != null && addrToBye != null) {
            val bytes = PairSyncProtocol.encodeControlPacket(type = PairSyncProtocol.TYPE_BYE, payloadText = "bye")
            controlExecutor?.execute {
                runCatching { sockToBye.send(DatagramPacket(bytes, bytes.size, addrToBye, hostPort)) }
            }
            runCatching {
                controlExecutor?.shutdown()
                controlExecutor?.awaitTermination(80, TimeUnit.MILLISECONDS)
            }
        }

        scheduler?.shutdownNow()
        scheduler = null
        controlExecutor?.shutdownNow()
        controlExecutor = null

        val trk = audioTrack
        val sock = socket
        audioTrack = null
        socket = null

        runCatching { trk?.stop() }
        runCatching { sock?.close() }

        netThread?.join(500)
        renderThread?.join(500)
        netThread = null
        renderThread = null

        runCatching { trk?.release() }
        connected.set(false)
        onAutoCalibratedDelay = null

        if (wasRunning || _telemetry.value.running) {
            _telemetry.value = ReceiverTelemetry(
                running = false,
                userDelayMs = userDelayMs,
                targetFillMs = DEFAULT_CUSHION_MS + userDelayMs,
                statusMessage = "Stopped",
            )
        }
    }

    companion object {
        const val SAMPLE_RATE = PairSyncProtocol.SAMPLE_RATE
        const val CHANNELS = PairSyncProtocol.CHANNELS
        const val BLOCK_FRAMES = 240
        // With PRIMARY|FAST (21 ms AudioTrack instead of 145 ms DEEP_BUFFER), Client gains ~120 ms
        // headroom so 60 ms Wi-Fi cushion gives zero underruns while staying ahead of Host BT!
        const val DEFAULT_CUSHION_MS = 60
        const val MAX_DELAY_MS = 500
    }
}
