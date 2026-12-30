package io.github.mesmerize08.nexusirl.ingest

import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestNetworkPolicyTest {
    /** One network as ConnectivityManager answers for it: null capabilities or link properties. */
    private data class Listed(val transports: Set<Int>?, val interfaceName: String?, val failure: RuntimeException? = null)

    private val mobile = Listed(setOf(TRANSPORT_CELLULAR), "rmnet_data0")
    private val wifi = Listed(setOf(TRANSPORT_WIFI), "wlan0")
    private val ethernet = Listed(setOf(TRANSPORT_ETHERNET), "eth0")
    private val vpn = Listed(setOf(TRANSPORT_VPN, TRANSPORT_WIFI), "tun0")

    private fun answers(vararg listed: Listed) = IngestNetworkPolicy.readNetworks(
        networks = listed.toList(),
        transports = { network -> network.failure?.let { throw it } ?: network.transports },
        interfaceName = { it.interfaceName },
    )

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

    private val phoneInterfaces = listOf(
        iface("rmnet_data0", "10.22.33.44"),
        iface("v4-rmnet_data0", "192.0.0.4", "10.22.33.45"),
        iface("wlan0", "192.168.1.50"),
        iface("ap0", "192.168.43.1"),
        iface("eth0", "10.0.2.15"),
    )

    private fun shown(vararg listed: Listed) = IngestNetworkPolicy.publishHosts(phoneInterfaces, answers(*listed))

    private fun admits(
        interfaceName: String?,
        networks: List<NetworkAnswer>?,
        local: String = "192.168.1.50",
        remote: String = "192.168.1.99",
    ) = IngestNetworkPolicy.isAllowedRtmpPeer(
        local = InetAddress.getByName(local),
        remote = InetAddress.getByName(remote),
        interfaceNameFor = { interfaceName },
        networks = { networks },
    )

    @Test
    fun publishHostsKeepWifiHotspotAndEthernetAndHideMobileVpnLoopbackAndTailscale() {
        val interfaces = phoneInterfaces + listOf(
            iface("lo", "127.0.0.1", isLoopback = true),
            iface("tun0", "10.8.0.2", "100.100.1.2", isPointToPoint = true),
            iface("wg0", "172.16.0.2"),
            iface("wlan2", "192.168.5.5", isUp = false),
        )
        val networks = answers(mobile, wifi, ethernet, vpn, Listed(setOf(TRANSPORT_VPN), "wg0"))
        assertEquals(
            listOf("192.168.1.50", "192.168.43.1", "10.0.2.15"),
            IngestNetworkPolicy.publishHosts(interfaces, networks),
        )
    }

    @Test
    fun publishHostsHidePointToPointVpnEvenWhenItIsNotListed() {
        val interfaces = listOf(
            iface("tun0", "10.9.0.2", isPointToPoint = true),
            iface("ap0", "192.168.43.1"),
        )
        assertEquals(listOf("192.168.43.1"), IngestNetworkPolicy.publishHosts(interfaces, answers()))
    }

    @Test
    fun publishHostsAreEmptyWhenNetworksCannotBeListed() {
        assertEquals(emptyList(), IngestNetworkPolicy.publishHosts(phoneInterfaces, networks = null))
    }

    @Test
    fun mobileDataIsNeitherShownNorAdmittedWhileItsAnswersAreMissing() {
        val halfKnown = listOf(
            mobile.copy(transports = null),
            mobile.copy(interfaceName = null),
            Listed(null, null),
            mobile.copy(transports = emptySet()),
            mobile.copy(failure = SecurityException("denied")),
        )
        for (network in halfKnown) {
            assertEquals(listOf("192.168.1.50", "10.0.2.15"), shown(network, wifi, ethernet), "$network")
            val networks = answers(network, wifi, ethernet)
            assertFalse(admits("rmnet_data0", networks), "$network")
            assertFalse(admits("v4-rmnet_data0", networks), "$network")
            assertFalse(admits("ap0", networks), "$network")
            assertTrue(admits("wlan0", networks), "$network")
            assertTrue(admits("eth0", networks), "$network")
        }
    }

    @Test
    fun wifiWithMissingAnswersIsRefusedLikeAnyUnknownInterface() {
        assertEquals(emptyList(), shown(mobile, wifi.copy(transports = null)))
        assertFalse(admits("wlan0", answers(mobile, wifi.copy(interfaceName = null))))
    }

    @Test
    fun hotspotWorksAsSoonAsEveryListedNetworkIsClassified() {
        assertFalse(admits("ap0", answers(mobile.copy(transports = null))))
        assertTrue(admits("ap0", answers(mobile)))
        assertTrue(admits("ap0", answers()))
        assertTrue("192.168.43.1" in shown(mobile))
    }

    @Test
    fun ipv4SideOfMobileDataCountsAsMobileData() {
        assertFalse(admits("v4-rmnet_data0", answers(mobile, wifi)))
        assertFalse(admits("rmnet_data0", answers(mobile.copy(interfaceName = "v4-rmnet_data0"), wifi)))
        assertEquals(listOf("192.168.1.50", "192.168.43.1", "10.0.2.15"), shown(mobile, wifi))
    }

    @Test
    fun mobileDataWinsWhenAnInterfaceIsListedTwice() {
        assertFalse(admits("rmnet_data0", answers(wifi.copy(interfaceName = "rmnet_data0"), mobile)))
        assertFalse(admits("tun0", answers(Listed(setOf(TRANSPORT_VPN, TRANSPORT_CELLULAR), "tun0"))))
    }

    @Test
    fun loopbackLanAndTailscalePeersAreAdmitted() {
        assertTrue(admits(interfaceName = null, networks = null, local = "127.0.0.1", remote = "127.0.0.1"))
        assertTrue(admits("wlan0", answers(mobile, wifi)))
        assertTrue(admits("tun0", answers(mobile, wifi, vpn), local = "100.100.1.2", remote = "100.100.1.9"))
    }

    @Test
    fun publicMobileAndUnknownPeersAreRefused() {
        val networks = answers(mobile, wifi)
        assertFalse(admits("rmnet_data0", networks, local = "100.64.1.2", remote = "100.64.1.3"))
        assertFalse(admits("wlan0", networks, remote = "8.8.8.8"))
        assertFalse(admits(interfaceName = null, networks = networks))
        assertFalse(admits("wlan0", networks = null))
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { throw SecurityException("denied") },
                networks = { networks },
            ),
        )
        assertFalse(
            IngestNetworkPolicy.isAllowedRtmpPeer(
                local = InetAddress.getByName("192.168.1.50"),
                remote = InetAddress.getByName("192.168.1.99"),
                interfaceNameFor = { "wlan0" },
                networks = { throw SecurityException("denied") },
            ),
        )
    }
}
