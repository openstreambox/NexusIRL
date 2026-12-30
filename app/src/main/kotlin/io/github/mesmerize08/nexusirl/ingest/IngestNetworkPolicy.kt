package io.github.mesmerize08.nexusirl.ingest

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.mesmerize08.nexusirl.core.websocket.CleartextPolicy
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** One local publish host tagged with how Android classifies its interface. */
internal enum class PublishHostKind { HOTSPOT, WIFI, ETHERNET, OTHER }

internal data class PublishHost(val host: String, val kind: PublishHostKind)

/** Why the RTMP ingest server's network rules would refuse (or cannot offer) a DJI camera address. */
internal enum class DjiServerAddressWarning {
    NO_LOCAL_NETWORK,
    INGEST_POLICY_REFUSES_NETWORK,
    FIXED_HOST_UNREACHABLE_BY_CAMERA,
    INGEST_POLICY_REFUSES_FIXED_HOST,
    FIXED_HOST_NOT_ACTIVE,
}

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

    /**
     * Private IPv4 hosts suitable to show as local RTMP publish URLs, preferring the phone's own
     * hotspot (unlisted by ConnectivityManager) over client Wi-Fi and Ethernet.
     */
    fun publishHostDetails(interfaces: List<LocalInterface>, networks: List<NetworkAnswer>?): List<PublishHost> {
        if (networks == null) {
            return emptyList()
        }
        val candidates = interfaces
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
            .filter { classify(it.name, networks) == InterfaceKind.OTHER }
            .flatMap { iface ->
                val kind = publishHostKind(iface.name, networks)
                iface.addresses
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .filter(::isWifiLanIpv4)
                    .map { PublishHost(it, kind) }
            }
        val order = mapOf(
            PublishHostKind.HOTSPOT to 0,
            PublishHostKind.WIFI to 1,
            PublishHostKind.ETHERNET to 2,
            PublishHostKind.OTHER to 3,
        )
        return candidates
            .sortedBy { order[it.kind] ?: 3 }
            .distinctBy { it.host }
    }

    /**
     * Evaluates whether a DJI camera can publish to this phone's RTMP server using [fixedUrl]
     * (null for automatic IP selection), reporting when the ingest server's network rules would
     * refuse the camera.
     */
    fun evaluateDjiServerAddress(
        fixedUrl: String?,
        interfaces: List<LocalInterface>,
        networks: List<NetworkAnswer>?,
    ): Pair<String?, DjiServerAddressWarning?> {
        val hosts = publishHostDetails(interfaces, networks)
        if (fixedUrl == null) {
            val autoHost = hosts.firstOrNull()?.host
            if (autoHost != null) {
                return autoHost to null
            }
            val hasBlockedLocalLan = interfaces.any { iface ->
                iface.isUp &&
                    !iface.isLoopback &&
                    !iface.isPointToPoint &&
                    iface.addresses.filterIsInstance<Inet4Address>().any { addr -> addr.hostAddress?.let(::isWifiLanIpv4) == true } &&
                    (networks == null || classify(iface.name, networks) != InterfaceKind.OTHER)
            }
            val warning = if (hasBlockedLocalLan || networks == null) {
                DjiServerAddressWarning.INGEST_POLICY_REFUSES_NETWORK
            } else {
                DjiServerAddressWarning.NO_LOCAL_NETWORK
            }
            return null to warning
        }
        val host = extractUrlHost(fixedUrl) ?: return null to DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST
        val address = parseNumericAddress(host)
        if (address != null && address.isLoopbackAddress) {
            return host to DjiServerAddressWarning.FIXED_HOST_UNREACHABLE_BY_CAMERA
        }
        if (hosts.any { it.host == host }) {
            return host to null
        }
        val matchingInterface = if (address != null) {
            interfaces.firstOrNull { iface -> iface.isUp && iface.addresses.any { it == address } }
        } else {
            null
        }
        if (matchingInterface != null) {
            val kind = networks?.let { classify(matchingInterface.name, it) }
            val allowed = kind == InterfaceKind.OTHER || kind == InterfaceKind.VPN
            return if (allowed && CleartextPolicy.isLocalNetwork(host)) {
                host to null
            } else {
                host to DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST
            }
        }
        if (address != null && !CleartextPolicy.isLocalNetwork(host)) {
            return host to DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST
        }
        return host to DjiServerAddressWarning.FIXED_HOST_NOT_ACTIVE
    }

    fun localPublishHostDetails(context: Context): List<PublishHost> {
        val interfaces = readLocalInterfaces() ?: return emptyList()
        return publishHostDetails(interfaces, listedNetworks(context))
    }

    fun evaluateLocalDjiServerAddress(context: Context, fixedUrl: String?): Pair<String?, DjiServerAddressWarning?> {
        val interfaces = readLocalInterfaces() ?: return null to DjiServerAddressWarning.NO_LOCAL_NETWORK
        return evaluateDjiServerAddress(fixedUrl, interfaces, listedNetworks(context))
    }

    private fun readLocalInterfaces(): List<LocalInterface>? = try {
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
        null
    }

    private fun publishHostKind(name: String, networks: List<NetworkAnswer>): PublishHostKind {
        val matchedTransports = networks
            .filter { it.interfaceName?.let(::baseName) == baseName(name) }
            .flatMap { it.transports.orEmpty() }
            .toSet()
        return when {
            NetworkCapabilities.TRANSPORT_WIFI in matchedTransports -> PublishHostKind.WIFI
            NetworkCapabilities.TRANSPORT_ETHERNET in matchedTransports -> PublishHostKind.ETHERNET
            matchedTransports.isEmpty() -> PublishHostKind.HOTSPOT
            else -> PublishHostKind.OTHER
        }
    }

    private fun extractUrlHost(url: String): String? {
        val schemeEnd = url.indexOf("://")
        val afterScheme = if (schemeEnd >= 0) url.substring(schemeEnd + 3) else return null
        val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#', '{')).let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd).substringAfterLast('@')
        if (authority.isEmpty()) return null
        return if (authority.startsWith("[")) {
            val endBracket = authority.indexOf(']')
            if (endBracket > 1) authority.substring(1, endBracket) else null
        } else {
            authority.substringBefore(':').ifEmpty { null }
        }
    }

    private fun parseNumericAddress(host: String): InetAddress? {
        val ipv4 = host.split('.')
        val looksNumeric = (ipv4.size == 4 && ipv4.all { it.toIntOrNull() in 0..255 }) || ':' in host
        if (!looksNumeric) return null
        return try {
            InetAddress.getByName(host)
        } catch (e: Exception) {
            null
        }
    }

    // Interfaces are read before the networks, so an interface that shows up in between is not
    // judged by a list that was made before it existed.
    fun localPublishHosts(context: Context): List<String> {
        val interfaces = readLocalInterfaces() ?: return emptyList()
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
