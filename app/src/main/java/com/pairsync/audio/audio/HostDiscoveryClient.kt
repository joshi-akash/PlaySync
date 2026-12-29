package com.pairsync.audio.audio

import com.pairsync.audio.net.PairSyncProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredHost(
    val hostIp: String,
    val streamPort: Int,
    val deviceName: String,
    val hosting: Boolean,
    val lastSeenMs: Long,
)

/**
 * Listens for PairSync UDP discovery beacons on port 48720.
 */
class HostDiscoveryClient {
    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    private val hostsMap = ConcurrentHashMap<String, DiscoveredHost>()

    private val _hosts = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val hosts: StateFlow<List<DiscoveredHost>> = _hosts.asStateFlow()

    fun start() {
        if (running.getAndSet(true)) return
        thread = Thread({ runListenLoop() }, "PairSync-Discovery").apply {
            isDaemon = true
            start()
        }
    }

    private fun runListenLoop() {
        val buf = ByteArray(1024)
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 1000
                bind(InetSocketAddress(PairSyncProtocol.DISCOVERY_PORT))
            }
            socket = sock

            while (running.get()) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val header = PairSyncProtocol.decodeHeader(pkt.data, pkt.length) ?: continue
                    if (header.type != PairSyncProtocol.TYPE_BEACON) continue
                    val text = PairSyncProtocol.decodeTextPayload(pkt.data, header)
                    val info = PairSyncProtocol.decodeBeaconPayload(text) ?: continue
                    val ip = pkt.address?.hostAddress ?: continue
                    hostsMap[ip] = DiscoveredHost(
                        hostIp = ip,
                        streamPort = info.streamPort,
                        deviceName = info.deviceName,
                        hosting = info.hosting,
                        lastSeenMs = System.currentTimeMillis(),
                    )
                } catch (_: SocketTimeoutException) {
                    // Prune stale hosts on each timeout tick.
                }
                val now = System.currentTimeMillis()
                hostsMap.entries.removeIf { now - it.value.lastSeenMs > STALE_TIMEOUT_MS }
                _hosts.value = hostsMap.values.sortedByDescending { it.lastSeenMs }
            }
        } catch (_: Throwable) {
            // Socket closed on stop or port temporarily unavailable.
        } finally {
            runCatching { sock?.close() }
            socket = null
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        thread?.join(300)
        thread = null
        hostsMap.clear()
        _hosts.value = emptyList()
    }

    companion object {
        private const val STALE_TIMEOUT_MS = 4_500L
    }
}
