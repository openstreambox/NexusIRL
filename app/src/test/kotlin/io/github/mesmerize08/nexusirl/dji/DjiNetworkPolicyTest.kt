package io.github.mesmerize08.nexusirl.dji

import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import io.github.mesmerize08.nexusirl.ingest.DjiServerAddressWarning
import io.github.mesmerize08.nexusirl.ingest.IngestNetworkPolicy
import io.github.mesmerize08.nexusirl.ingest.LocalInterface
import io.github.mesmerize08.nexusirl.ingest.NetworkAnswer
import io.github.mesmerize08.nexusirl.ingest.PublishHost
import io.github.mesmerize08.nexusirl.ingest.PublishHostKind
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DjiNetworkPolicyTest {
    private val mobile = NetworkAnswer(setOf(TRANSPORT_CELLULAR), "rmnet_data0")
    private val wifi = NetworkAnswer(setOf(TRANSPORT_WIFI), "wlan0")
    private val ethernet = NetworkAnswer(setOf(TRANSPORT_ETHERNET), "eth0")
    private val vpn = NetworkAnswer(setOf(TRANSPORT_VPN, TRANSPORT_WIFI), "tun0")

    private fun iface(name: String, vararg ips: String, isUp: Boolean = true, isLoopback: Boolean = false) = LocalInterface(
        name = name,
        isUp = isUp,
        isLoopback = isLoopback,
        isPointToPoint = false,
        addresses = ips.map { InetAddress.getByName(it) },
    )

    @Test
    fun automaticAddressPrefersHotspotOverWifiAndEthernet() {
        val interfaces = listOf(
            iface("rmnet_data0", "10.22.33.44"),
            iface("wlan0", "192.168.1.50"),
            iface("eth0", "10.0.2.15"),
            iface("ap0", "192.168.43.1"),
        )
        val details = IngestNetworkPolicy.publishHostDetails(interfaces, listOf(mobile, wifi, ethernet))
        assertEquals(
            listOf(
                PublishHost("192.168.43.1", PublishHostKind.HOTSPOT),
                PublishHost("192.168.1.50", PublishHostKind.WIFI),
                PublishHost("10.0.2.15", PublishHostKind.ETHERNET),
            ),
            details,
        )
        val (autoHost, warning) = IngestNetworkPolicy.evaluateDjiServerAddress(null, interfaces, listOf(mobile, wifi, ethernet))
        assertEquals("192.168.43.1", autoHost)
        assertNull(warning)
    }

    @Test
    fun reportsIngestPolicyRefusalWhenNetworkClassificationBlocksHotspotOrFixedHost() {
        val hotspotOnly = listOf(
            iface("rmnet_data0", "10.22.33.44"),
            iface("ap0", "192.168.43.1"),
        )
        // Mobile network missing capabilities -> IngestNetworkPolicy fails closed and refuses ap0.
        val halfKnownMobile = NetworkAnswer(transports = null, interfaceName = "rmnet_data0")
        val (host, warning) = IngestNetworkPolicy.evaluateDjiServerAddress(null, hotspotOnly, listOf(halfKnownMobile))
        assertNull(host)
        assertEquals(DjiServerAddressWarning.INGEST_POLICY_REFUSES_NETWORK, warning)

        // Fixed URL pointing to mobile interface is refused by ingest policy.
        val (_, mobileFixedWarning) = IngestNetworkPolicy.evaluateDjiServerAddress(
            "rtmp://10.22.33.44:1935/live/key",
            hotspotOnly,
            listOf(mobile),
        )
        assertEquals(DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST, mobileFixedWarning)

        // Fixed URL pointing to public IP is refused by ingest policy.
        val (_, publicFixedWarning) = IngestNetworkPolicy.evaluateDjiServerAddress(
            "rtmp://203.0.113.5:1935/live/key",
            hotspotOnly,
            listOf(mobile),
        )
        assertEquals(DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST, publicFixedWarning)

        // Fixed URL pointing to loopback cannot be reached by a camera.
        val (_, loopbackWarning) = IngestNetworkPolicy.evaluateDjiServerAddress(
            "rtmp://127.0.0.1:1935/live/key",
            hotspotOnly,
            listOf(mobile),
        )
        assertEquals(DjiServerAddressWarning.FIXED_HOST_UNREACHABLE_BY_CAMERA, loopbackWarning)

        // Fixed URL for an old iPhone hotspot IP not active on this phone warns it is not active.
        val (_, staleWarning) = IngestNetworkPolicy.evaluateDjiServerAddress(
            "rtmp://172.20.10.1:1935/live/key",
            hotspotOnly,
            listOf(mobile),
        )
        assertEquals(DjiServerAddressWarning.FIXED_HOST_NOT_ACTIVE, staleWarning)

        // No local LAN interface at all reports NO_LOCAL_NETWORK.
        val (_, noNetWarning) = IngestNetworkPolicy.evaluateDjiServerAddress(
            null,
            listOf(iface("lo", "127.0.0.1", isLoopback = true)),
            listOf(vpn),
        )
        assertEquals(DjiServerAddressWarning.NO_LOCAL_NETWORK, noNetWarning)
    }
}
