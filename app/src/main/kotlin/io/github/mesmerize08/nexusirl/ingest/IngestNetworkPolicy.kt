package io.github.mesmerize08.nexusirl.ingest

import android.annotation.SuppressLint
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
 * What Android answers about one listed network. Either half is null while the network is still
 * coming up, is going away, or may not be read.
 */
internal data class NetworkAnswer(val transports: Set<Int>?, val interfaceName: String?)

/**
 * Interface filtering and peer admission for the local RTMP ingest server:
 * - Displayed publish URLs hide mobile data, VPN and loopback addresses and keep Wi-Fi, hotspot
 *   and Ethernet.
 * - Peer admission allows loopback, local network, on-link and Tailscale peers, and never lets a
 *   peer in over mobile data.
 *
 * Android does not list the hotspot as a network, so an interface that belongs to no listed
 * network is accepted, but only while every listed network could be classified: otherwise that
 * interface may be the mobile data one. An interface known as Wi-Fi or Ethernet stays usable.
 */
internal object IngestNetworkPolicy {
    private enum class InterfaceKind { MOBILE, VPN, OTHER }

    private const val IPV4_OVER_IPV6_PREFIX = "v4-"

    // A network with none of these, such as one of a future kind, counts as not classified.
    @SuppressLint("InlinedApi")
    private val KNOWN_TRANSPORTS = listOf(
        NetworkCapabilities.TRANSPORT_CELLULAR,
        NetworkCapabilities.TRANSPORT_WIFI,
        NetworkCapabilities.TRANSPORT_BLUETOOTH,
        NetworkCapabilities.TRANSPORT_ETHERNET,
        NetworkCapabilities.TRANSPORT_VPN,
        NetworkCapabilities.TRANSPORT_WIFI_AWARE,
        NetworkCapabilities.TRANSPORT_LOWPAN,
        NetworkCapabilities.TRANSPORT_USB,
    )

    /**
     * Private IPv4 hosts suitable to show as local RTMP publish URLs. [networks] null means that
     * the networks could not be listed.
     */
    fun publishHosts(interfaces: List<LocalInterface>, networks: List<NetworkAnswer>?): List<String> {
        if (networks == null) {
            return emptyList()
        }
        return interfaces
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .filter { classify(it.name, networks) == InterfaceKind.OTHER }
            .flatMap { it.addresses }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
            .filter(::isWifiLanIpv4)
            .distinct()
    }

    /**
     * RTMP server peer admission: fails closed when [interfaceNameFor] or [networks] returns null
     * or throws (except strictly loopback connections).
     */
    fun isAllowedRtmpPeer(
        local: InetAddress,
        remote: InetAddress,
        interfaceNameFor: (InetAddress) -> String?,
        networks: () -> List<NetworkAnswer>?,
    ): Boolean {
        if (!CleartextPolicy.isLocalConnection(local, remote)) {
            return false
        }
        if (local.isLoopbackAddress && remote.isLoopbackAddress) {
            return true
        }
        val name = orNull { interfaceNameFor(local) } ?: return false
        val answers = orNull(networks) ?: return false
        return when (classify(name, answers)) {
            InterfaceKind.OTHER, InterfaceKind.VPN -> true
            InterfaceKind.MOBILE, null -> false
        }
    }

    /** One answer per listed network; a refused or missing answer stays in the list as null. */
    fun <N> readNetworks(networks: List<N>, transports: (N) -> Set<Int>?, interfaceName: (N) -> String?): List<NetworkAnswer> =
        networks.map { network ->
            NetworkAnswer(orNull { transports(network) }, orNull { interfaceName(network) })
        }

    // Interfaces are read before the networks, so an interface that shows up in between is not
    // judged by a list that was made before it existed.
    fun localPublishHosts(context: Context): List<String> {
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
        return publishHosts(interfaces, listedNetworks(context))
    }

    fun isAllowedRtmpPeer(context: Context, local: InetAddress, remote: InetAddress): Boolean = isAllowedRtmpPeer(
        local = local,
        remote = remote,
        interfaceNameFor = { addr -> NetworkInterface.getByInetAddress(addr)?.name },
        networks = { listedNetworks(context) },
    )

    /** Null when it is unknown whether [name] belongs to mobile data. */
    private fun classify(name: String, networks: List<NetworkAnswer>): InterfaceKind? {
        val kinds = networks.filter { it.interfaceName?.let(::baseName) == baseName(name) }.mapNotNull(::kindOf)
        return when {
            InterfaceKind.MOBILE in kinds -> InterfaceKind.MOBILE
            InterfaceKind.VPN in kinds -> InterfaceKind.VPN
            InterfaceKind.OTHER in kinds -> InterfaceKind.OTHER
            networks.all { it.interfaceName != null && kindOf(it) != null } -> InterfaceKind.OTHER
            else -> null
        }
    }

    private fun kindOf(network: NetworkAnswer): InterfaceKind? {
        val transports = network.transports ?: return null
        return when {
            NetworkCapabilities.TRANSPORT_CELLULAR in transports -> InterfaceKind.MOBILE
            NetworkCapabilities.TRANSPORT_VPN in transports -> InterfaceKind.VPN
            transports.any { it in KNOWN_TRANSPORTS } -> InterfaceKind.OTHER
            else -> null
        }
    }

    /** IPv6-only mobile data carries IPv4 on a second interface named after the first one. */
    private fun baseName(name: String) = name.removePrefix(IPV4_OVER_IPV6_PREFIX)

    @Suppress("DEPRECATION")
    private fun listedNetworks(context: Context): List<NetworkAnswer>? = orNull {
        context.getSystemService(ConnectivityManager::class.java)?.let { connectivity ->
            readNetworks(
                networks = connectivity.allNetworks.toList(),
                transports = { network ->
                    connectivity.getNetworkCapabilities(network)?.let { capabilities ->
                        KNOWN_TRANSPORTS.filter(capabilities::hasTransport).toSet()
                    }
                },
                interfaceName = { network -> connectivity.getLinkProperties(network)?.interfaceName },
            )
        }
    }

    private inline fun <T> orNull(read: () -> T?): T? = try {
        read()
    } catch (e: Exception) {
        null
    }
}
