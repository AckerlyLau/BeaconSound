package dev.padear.audio

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

internal data class LanLink(
    val name: String?,
    val addresses: List<InetAddress>,
    val local: Boolean,
    val vpn: Boolean = false,
)

private val virtual = listOf(
    "tun", "tap", "ppp", "rmnet", "ccmni", "v4-", "wg", "utun", "tailscale", "dummy", "docker", "virbr",
)

private fun Inet4Address.isProxyRange(): Boolean {
    val bytes = address
    return bytes[0] == 198.toByte() && bytes[1].toInt() in 18..19
}

internal fun selectLanAddress(
    networks: List<LanLink>,
    interfaces: Sequence<LanLink> = emptySequence(),
): Inet4Address? {
    val vpns = networks.filter { it.vpn }
    fun preferred(links: Sequence<LanLink>) = links
        .filter { it.local && !it.vpn }
        .filter { link ->
            val name = link.name.orEmpty()
            virtual.none { name.startsWith(it, ignoreCase = true) } && vpns.none { it.name == name }
        }
        .flatMap { it.addresses }
        .filterIsInstance<Inet4Address>()
        .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress || it.isAnyLocalAddress || it.isMulticastAddress }
        .filterNot { ip -> ip.isProxyRange() || vpns.any { ip in it.addresses } }
        .maxByOrNull { it.isSiteLocalAddress }

    // A hotspot may be visible only as an interface. Never re-select the VPN via this path.
    return preferred(networks.asSequence()) ?: preferred(interfaces)
}

@Suppress("DEPRECATION")
internal fun ConnectivityManager.lanAddress(): Inet4Address? {
    val networks = (listOfNotNull(activeNetwork) + allNetworks).distinct().mapNotNull { net ->
        val caps = getNetworkCapabilities(net) ?: return@mapNotNull null
        val props = getLinkProperties(net) ?: return@mapNotNull null
        LanLink(
            props.interfaceName, props.linkAddresses.map { it.address },
            local = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        )
    }
    return selectLanAddress(networks, sequence {
        for (nic in NetworkInterface.getNetworkInterfaces() ?: return@sequence) {
            try {
                if (nic.isUp && !nic.isLoopback) {
                    yield(LanLink(nic.name, nic.inetAddresses.toList(), local = true))
                }
            } catch (_: SocketException) {
                // The interface went away during enumeration.
            }
        }
    })
}
