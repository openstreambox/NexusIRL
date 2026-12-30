package io.github.mesmerize08.nexusirl.ingest

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestNetworkPolicyTest {
    private fun iface(
        name: String,
        vararg ips: String,
        isUp: Boolean = true,
        isLoopback: Boolean = false,
        isPointToPoint: Boolean = false,
    ) = LocalInterface(
        name = name,
        isUp = isUp,
        isLoopback = isLoopback,
        isPointToPoint = isPointToPoint,
        addresses = ips.map { InetAddress.getByName(it) },
    )

    @Test
    fun publishHostsKeepWifiHotspotAndEthernetAndHideMobileVpnLoopbackAndTailscale() {
        val interfaces = listOf(
            iface("lo", "127.0.0.1", isLoopback = true),
            iface("rmnet_data0", "10.22.33.44"),
            iface("tun0", "10.8.0.2", "100.100.1.2", isPointToPoint = true),
            iface("wg0", "172.16.0.2"),
            iface("wlan0", "192.168.1.50"),
            iface("ap0", "192.168.43.1"),
            iface("eth0", "10.0.2.15"),
            iface("wlan2", "192.168.5.5", isUp = false),
        )
        val excluded = setOf("rmnet_data0", "tun0", "wg0")
        assertEquals(
            listOf("192.168.1.50", "192.168.43.1", "10.0.2.15"),
            IngestNetworkPolicy.publishHosts(interfaces, excluded),
        )
    }

    @Test
    fun publishHostsHidePointToPointVpnEvenWhenNotListedInExcludedSet() {
        val interfaces = listOf(
            iface("tun0", "10.9.0.2", isPointToPoint = true),
            iface("ap0", "192.168.43.1"),
        )
        assertEquals(listOf("192.168.43.1"), IngestNetworkPolicy.publishHosts(interfaces, emptySet()))
    }

    @Test
    fun publishHostsReturnEmptyWhenExcludedSetUnavailable() {
        val interfaces = listOf(iface("wlan0", "192.168.1.50"))
        assertEquals(emptyList(), IngestNetworkPolicy.publishHosts(interfaces, excludedInterfaces = null))
    }

    @Test
    fun rtmpPeerAdmissionAllowsLoopbackLanHotspotEthernetAndTailscale() {
        val cellular = setOf("rmnet_data0")
        assertTrue(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("127.0.0.1"),
                remote = InetAddress.getByName("127.0.0.1"),
                interfaceNameFor = { null },
                cellularInterfaces = { null },
            ),
        )
        assertTrue(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { "wlan0" },
                cellularInterfaces = { cellular },
            ),
        )
        assertTrue(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("100.100.1.2"),
                remote = InetAddress.getByName("100.100.1.9"),
                interfaceNameFor = { "tun0" },
                cellularInterfaces = { cellular },
            ),
        )
    }

    @Test
    fun rtmpPeerAdmissionRejectsCellularPublicAndUnclassifiedInterfacesFailClosed() {
        val cellular = setOf("rmnet_data0")
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("100.64.1.2"),
                remote = InetAddress.getByName("100.64.1.3"),
                interfaceNameFor = { "rmnet_data0" },
                cellularInterfaces = { cellular },
            ),
        )
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { null },
                cellularInterfaces = { cellular },
            ),
        )
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { throw SecurityException("denied") },
                cellularInterfaces = { cellular },
            ),
        )
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { "wlan0" },
                cellularInterfaces = { null },
            ),
        )
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("8.8.8.8"),
                interfaceNameFor = { "wlan0" },
                cellularInterfaces = { cellular },
            ),
        )
    }
}
