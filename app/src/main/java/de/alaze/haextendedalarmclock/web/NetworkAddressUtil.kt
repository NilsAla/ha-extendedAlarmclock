package de.alaze.haextendedalarmclock.web

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Resolves the device's active local IPv4 address (preferring wlan/eth site-local interfaces)
 * so InfoActivity and status endpoints can display the clickable LAN URL.
 */
object NetworkAddressUtil {

    fun findLocalIpv4Address(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()

            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                val priority = when {
                    name.startsWith("wlan") -> 1
                    name.startsWith("eth") -> 2
                    name.startsWith("ap") || name.startsWith("en") -> 3
                    else -> 4
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val siteBoost = if (addr.isSiteLocalAddress) 0 else 10
                        candidates.add((priority + siteBoost) to host)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        }.getOrNull()
    }
}
