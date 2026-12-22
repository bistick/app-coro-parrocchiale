package it.parrocchia.coro.data.karaoke.server

import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkInterfaceCandidate(
    val name: String,
    val ipv4Address: String,
    val isLoopback: Boolean,
    val isSiteLocal: Boolean
)

object NetworkAddressResolver {

    fun resolveLocalIpv4Address(): String {
        val candidates = mutableListOf<NetworkInterfaceCandidate>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLinkLocalAddress) {
                        candidates += NetworkInterfaceCandidate(
                            name = iface.name.orEmpty(),
                            ipv4Address = addr.hostAddress.orEmpty(),
                            isLoopback = addr.isLoopbackAddress,
                            isSiteLocal = addr.isSiteLocalAddress
                        )
                    }
                }
            }
        }
        return selectBestIpv4Address(candidates)
    }

    internal fun selectBestIpv4Address(candidates: List<NetworkInterfaceCandidate>): String {
        val usable = candidates.filter { !it.isLoopback && it.ipv4Address.isNotBlank() }
        if (usable.isEmpty()) return "127.0.0.1"

        return usable
            .sortedBy { candidate ->
                val lower = candidate.name.lowercase()
                when {
                    lower.startsWith("wlan") || lower.startsWith("ap") || lower.startsWith("swlan") -> 0
                    candidate.isSiteLocal && (lower.startsWith("eth") || lower.startsWith("en")) -> 1
                    candidate.isSiteLocal -> 2
                    else -> 3
                }
            }
            .first()
            .ipv4Address
    }
}
