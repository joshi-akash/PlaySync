package com.pairsync.audio.net

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkUtils {

    /**
     * Returns all non-loopback IPv4 addresses on active network interfaces
     * (Wi-Fi LAN, Mobile Hotspot AP, USB tethering, etc.).
     */
    fun localIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { result.add(it) }
                    }
                }
            }
        }
        return result.distinct().sortedBy { ipRank(it) }
    }

    /**
     * Returns subnet broadcast targets plus 255.255.255.255 so UDP discovery works
     * across both home Wi-Fi routers and Android Mobile Hotspot interfaces.
     */
    fun broadcastAddresses(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    if (ia.address is Inet4Address && ia.broadcast != null) {
                        targets.add(ia.broadcast)
                    }
                }
            }
        }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        return targets.toList()
    }

    private fun ipRank(ip: String): Int = when {
        ip.startsWith("192.168.43.") || ip.startsWith("192.168.137.") -> 0 // Hotspot common
        ip.startsWith("192.168.") -> 1
        ip.startsWith("10.") -> 2
        ip.startsWith("172.") -> 3
        else -> 4
    }
}
