package dev.padear.audio

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class LanAddressTest {
    private fun link(name: String, vararg ips: String, local: Boolean = true, vpn: Boolean = false) =
        LanLink(name, ips.map(InetAddress::getByName), local, vpn)

    @Test fun skipsVpnEvenWithWifiTransportAndPrefersPrivateV4() {
        val networks = listOf(
            link("tun0", "172.19.0.1", vpn = true),
            link("rmnet0", "10.1.1.2", local = false),
            link("wlan0", "::1", "127.0.0.1", "169.254.1.2", "203.0.113.2"),
            link("eth0", "192.168.1.7", "10.0.0.2"),
        )
        assertEquals("192.168.1.7", selectLanAddress(networks)?.hostAddress)
        assertEquals("203.0.113.2", selectLanAddress(networks.dropLast(1))?.hostAddress)
        assertNull(selectLanAddress(networks.take(2)))
    }

    @Test fun hotspotFallbackExcludesTunnelCellularAndLinkLocal() {
        val networks = listOf(link("custom", "172.19.0.1", vpn = true), link("wlan0", "169.254.2.3"))
        val excluded = listOf("Tun0", "tap1", "ppp0", "rmnet_data0", "ccmni0", "v4-wlan0", "custom")
            .map { link(it, "10.0.0.1") } + link("other", "172.19.0.1", "169.254.0.1", "127.0.0.1")
        assertNull(selectLanAddress(networks, excluded.asSequence()))
        val hotspot = link("ap0", "192.168.43.1")
        assertEquals("192.168.43.1", selectLanAddress(networks, (excluded + hotspot).asSequence())?.hostAddress)
    }

    @Test fun realWifiWinsOverVpnProxyAndUnmarkedVirtualLinks() {
        val virtual = listOf("wg0", "utun3", "tailscale0", "dummy0", "docker0", "virbr1")
            .map { link(it, "172.19.0.1") }
        val fake = link("proxy0", "198.18.0.1", "198.19.255.254")
        val lan = link("wlan0", "10.29.52.18")
        val vpn = link("clash", "172.19.0.1", vpn = true)
        assertEquals("10.29.52.18", selectLanAddress(listOf(vpn, lan))?.hostAddress)
        for (links in listOf(virtual, listOf(fake))) {
            assertNull(selectLanAddress(links))
            assertNull(selectLanAddress(emptyList(), links.asSequence()))
            assertEquals("10.29.52.18", selectLanAddress(links + lan)?.hostAddress)
            assertEquals("10.29.52.18", selectLanAddress(emptyList(), (links + lan).asSequence())?.hostAddress)
        }
        assertEquals("172.19.0.1", selectLanAddress(listOf(link("ap0", "172.19.0.1")))?.hostAddress)
    }
}
