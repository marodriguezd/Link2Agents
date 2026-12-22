package com.marodriguezd.enlace.channel

import java.net.InetAddress
import java.net.NetworkInterface

/**
 * The listener binds only to the phone's own Tailscale address (never
 * 0.0.0.0: no LAN or internet surface). Tailscale assigns node IPv4
 * addresses from 100.64.0.0/10. The address is discovered at runtime —
 * it is stable per node but never hardcoded — and the selection logic
 * is pure so it can be unit-tested.
 */
object TailnetAddress {

    /** True when [address] is an IPv4 literal inside 100.64.0.0/10. */
    fun isTailnetIpv4(address: String): Boolean {
        val parts = address.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return octets[0] == 100 && octets[1] in 64..127
    }

    /** First tailnet IPv4 among [candidates], or null when there is none. */
    fun select(candidates: List<String>): String? =
        candidates.firstOrNull { isTailnetIpv4(it) }

    /** All addresses of all up, non-loopback interfaces of this device. */
    fun discover(): String? {
        val candidates = mutableListOf<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr: InetAddress in iface.inetAddresses) {
                addr.hostAddress?.let { candidates += it }
            }
        }
        return select(candidates)
    }
}
