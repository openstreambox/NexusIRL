package io.github.mesmerize08.nexusirl.ingest

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.mesmerize08.nexusirl.core.websocket.CleartextPolicy
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Snapshot of one local network interface for pure address filtering tests. */
internal data class LocalInterface(
    val name: String,
    val isUp: Boolean,
    val isLoopback: Boolean,
    val isPointToPoint: Boolean,
    val addresses: List<InetAddress>,
)

/**
 * Interface filtering and peer admission for the local RTMP ingest server:
 * - Displayed publish URLs hide mobile data, VPN and loopback addresses and keep Wi-Fi, hotspot
 *   and Ethernet (Android omits hotspot from [ConnectivityManager.allNetworks], so we exclude
 *   known bad interfaces instead of requiring `TRANSPORT_WIFI`).
 * - Peer admission allows loopback, local network, on-link and Tailscale peers, and fails closed
 *   when the local interface cannot be classified as non-cellular.
 */
internal object IngestNetworkPolicy {
    /**
     * Private IPv4 hosts suitable to show as local RTMP publish URLs. Returns empty when
     * [excludedInterfaces] is null (interface classification unavailable).
     */
    fun publishHosts(interfaces: List<LocalInterface>, excludedInterfaces: Set<String>?): List<String> {
        if (excludedInterfaces == null) {
            return emptyList()
        }
        return interfaces
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.name !in excludedInterfaces }
            .flatMap { it.addresses }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .filter(::isWifiLanIpv4)
            .distinct()
    }

    /**
     * RTMP server peer admission: fails closed when [interfaceNameFor] or [cellularInterfaces]
     * returns null or throws (except strictly loopback connections).
     */
    fun isAllowedRtmpPeer(
        local: InetAddress,
        remote: InetAddress,
        interfaceNameFor: (InetAddress) -> String?,
        cellularInterfaces: () -> Set<String>?,
    ): Boolean {
        if (!CleartextPolicy.isLocalConnection(local, remote)) {
            return false
        }
        if (local.isLoopbackAddress && remote.isLoopbackAddress) {
            return true
        }
        val name = try {
            interfaceNameFor(local)
        } catch (e: Exception) {
            null
        } ?: return false
        val cellular = try {
            cellularInterfaces()
        } catch (e: Exception) {
            null
        } ?: return false
        return name !in cellular
    }

    fun localPublishHosts(context: Context): List<String> {
        val excluded = excludedPublishInterfaces(context) ?: return emptyList()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { iface ->
                LocalInterface(
                    name = iface.name,
                    isUp = iface.isUp,
                    isLoopback = iface.isLoopback,
                    isPointToPoint = iface.isPointToPoint,
                    addresses = iface.inetAddresses.toList(),
                )
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return publishHosts(interfaces, excluded)
    }

    fun isAllowedRtmpPeer(context: Context, local: InetAddress, remote: InetAddress): Boolean = isAllowedRtmpPeer(
        local = local,
        remote = remote,
        interfaceNameFor = { addr -> NetworkInterface.getByInetAddress(addr)?.name },
        cellularInterfaces = { cellularInterfaces(context) },
    )

    private fun cellularInterfaces(context: Context): Set<String>? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return interfacesWithTransports(connectivity, NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private fun excludedPublishInterfaces(context: Context): Set<String>? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return interfacesWithTransports(
            connectivity,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_VPN,
        )
    }

    @Suppress("DEPRECATION")
    private fun interfacesWithTransports(connectivity: ConnectivityManager, vararg transports: Int): Set<String> =
        connectivity.allNetworks.filter { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@filter false
            transports.any { caps.hasTransport(it) }
        }.mapNotNull { connectivity.getLinkProperties(it)?.interfaceName }.toSet()
}
