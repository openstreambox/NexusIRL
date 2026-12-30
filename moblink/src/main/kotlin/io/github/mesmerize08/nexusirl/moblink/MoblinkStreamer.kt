// Port of Moblin/Moblink/MoblinkStreamer.swift @6c649424f: the streamer side, which uses other phones
// on the same Wi-Fi as extra SRTLA paths. Adds docs/PORT_PLAN.md §9.6: local interfaces only and a
// wrong-password lockout.
package io.github.mesmerize08.nexusirl.moblink

import io.github.mesmerize08.nexusirl.core.clock.Cancellable
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.core.clock.ThreadSerialExecutor
import io.github.mesmerize08.nexusirl.core.websocket.CleartextPolicy
import io.github.mesmerize08.nexusirl.remotecontrol.LimitedDraft
import io.github.mesmerize08.nexusirl.remotecontrol.PasswordLockout
import io.github.mesmerize08.nexusirl.remotecontrol.REMOTE_CONTROL_API_VERSION
import io.github.mesmerize08.nexusirl.remotecontrol.newChallenge
import io.github.mesmerize08.nexusirl.remotecontrol.remoteControlHashPassword
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.UUID

/** A relay's tunnel: send SRTLA to [host]:[port] (the relay), which forwards over its mobile data. */
data class MoblinkTunnel(val host: String, val port: Int, val relayId: UUID, val relayName: String)

/** A connected relay as shown in the status (upstream `getStatuses`). */
data class MoblinkRelayStatus(val name: String, val batteryPercentage: Int?, val thermalState: MoblinkThermalState?)

/** Upstream `MoblinkStreamerDelegate`. Called on the server's threads. */
interface MoblinkStreamerListener {
    fun tunnelAdded(tunnel: MoblinkTunnel)

    fun tunnelRemoved(tunnel: MoblinkTunnel)

    fun relaysChanged() {}

    /** What happened with relays (not upstream), for the diagnostics. Contains no secrets. */
    fun log(message: String) {}
}

/**
 * The Moblink streamer: a WebSocket server (port 7777, advertised by the app with mDNS) that relays
 * connect to. Relays prove the password with upstream's hash; while streaming with SRTLA,
 * [startTunnels] asks each relay to open a tunnel to the server, and each tunnel becomes an extra
 * bonding path. WebSocket pings every 10 s (upstream ping timer).
 */
class MoblinkStreamer(
    private val port: Int,
    private val password: String,
    private val listener: MoblinkStreamerListener,
    private val acceptLocalAddress: (local: InetAddress, remote: InetAddress?) -> Boolean = CleartextPolicy::isLocalConnection,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The address to listen on; null for all (tests use loopback). */
    private val bindAddress: InetAddress? = null,
    /** Timer executor for StartTunnel timeouts and retries; null creates one stopped on [stop]. */
    private val scheduler: SerialExecutor? = null,
) {
    private val lock = Any()
    private val relays = LinkedHashMap<WebSocket, Relay>()
    private val lockout = PasswordLockout(clock)
    private var server: Server? = null
    private var ownedScheduler: ThreadSerialExecutor? = null
    private var destination: Destination? = null
    private var latestGeneration = 0L

    // Each start has a distinct identity and generation, even when the address and port are reused.
    private class Destination(val address: String, val port: Int, val generation: Long)

    private inner class Relay(val socket: WebSocket) {
        val challenge = newChallenge()
        val salt = newChallenge()
        var identified = false
        var relayId: UUID? = null
        var name = ""
        var batteryPercentage: Int? = null
        var thermalState: MoblinkThermalState? = null
        var tunnel: MoblinkTunnel? = null
        var tunnelRequestId: Int? = null
        var tunnelTimeout: Cancellable? = null
        var tunnelRetry: Cancellable? = null

        /** Which retry is current: a cancelled one may already be waiting for the lock. */
        var tunnelRetryAttempt = 0L
        var nextTunnelRetryDelayNanos: Long = RETRY_INITIAL_DELAY_NANOS
        var nextId = 0
        val requests = HashMap<Int, (MoblinkResult, MoblinkResponse?) -> Unit>()

        fun send(message: MoblinkMessageToRelay) {
            try {
                socket.send(message.toJson())
            } catch (e: Exception) {
                // Closing.
            }
        }

        fun request(data: MoblinkRequest, onResult: (MoblinkResult, MoblinkResponse?) -> Unit): Int {
            val id = ++nextId
            requests[id] = onResult
            send(MoblinkMessageToRelay.Request(id, data))
            return id
        }

        fun cancelTunnelTimers() {
            tunnelTimeout?.cancel()
            tunnelTimeout = null
            tunnelRetry?.cancel()
            tunnelRetry = null
            tunnelRetryAttempt += 1
        }

        fun clearTunnel(resetBackoff: Boolean = true) {
            cancelTunnelTimers()
            tunnelRequestId?.let(requests::remove)
            tunnelRequestId = null
            if (resetBackoff) {
                nextTunnelRetryDelayNanos = RETRY_INITIAL_DELAY_NANOS
            }
            val previous = tunnel
            tunnel = null
            previous?.let(listener::tunnelRemoved)
        }
    }

    private fun activeScheduler(): SerialExecutor? = scheduler ?: ownedScheduler

    fun start() {
        val newServer = Server(InetSocketAddress(bindAddress, port))
        newServer.isReuseAddr = true
        newServer.connectionLostTimeout = 10
        synchronized(lock) {
            if (scheduler == null && ownedScheduler == null) {
                ownedScheduler = SerialExecutor.create("moblink-streamer")
            }
        }
        newServer.start()
        server = newServer
    }

    fun stop() {
        val toShutdown = synchronized(lock) {
            destination = null
            relays.values.forEach { it.clearTunnel() }
            relays.clear()
            ownedScheduler.also { ownedScheduler = null }
        }
        toShutdown?.shutdown()
        try {
            server?.stop(1000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        server = null
    }

    /** Upstream `startTunnels`: called when an SRTLA stream knows its server address. */
    fun startTunnels(address: String, port: Int): Long = synchronized(lock) {
        val generation = ++latestGeneration
        applyStartTunnels(address, port, generation)
        generation
    }

    /** Starts tunnels under a caller-supplied monotonic [generation]; ignores stale calls. */
    fun startTunnels(address: String, port: Int, generation: Long) {
        synchronized(lock) {
            if (generation <= latestGeneration) return
            latestGeneration = generation
            applyStartTunnels(address, port, generation)
        }
    }

    private fun applyStartTunnels(address: String, port: Int, generation: Long) {
        val next = Destination(address, port, generation)
        destination = next
        relays.values.filter { it.identified }.forEach { startTunnel(it, next) }
    }

    /** Upstream `stopTunnels`: the stream ended. Optional [generation] invalidates slower starts. */
    fun stopTunnels(generation: Long? = null) {
        synchronized(lock) {
            if (generation != null) {
                if (generation <= latestGeneration) return
                latestGeneration = generation
            } else {
                latestGeneration += 1
            }
            destination = null
            relays.values.forEach { it.clearTunnel() }
        }
    }

    /**
     * Upstream `restartTunnel`: a relay's SRTLA path failed, ask it for a new tunnel. Does nothing
     * if the relay has another tunnel than the failed one by now (it reconnected meanwhile).
     */
    fun restartTunnel(relayId: UUID, generation: Long, failedHost: String, failedPort: Int) {
        synchronized(lock) {
            val target = destination ?: return
            if (target.generation != generation) return
            val relay = relays.values.firstOrNull { it.identified && it.relayId == relayId } ?: return
            if (relay.tunnel?.let { it.host != failedHost || it.port != failedPort } == true) return
            listener.log("Relay ${relay.name}: restarting tunnel")
            startTunnel(relay, target)
        }
    }

    /** Upstream `updateStatus` + `getStatuses`: asks every relay for battery and thermal state. */
    fun updateStatus() {
        val identified = synchronized(lock) { relays.values.filter { it.identified } }
        for (relay in identified) {
            synchronized(lock) {
                relay.request(MoblinkRequest.Status) { result, data ->
                    val status = data as? MoblinkResponse.Status
                    if (result == MoblinkResult.OK && status != null) {
                        relay.batteryPercentage = status.batteryPercentage
                        relay.thermalState = status.thermalState
                        listener.relaysChanged()
                    }
                }
            }
        }
    }

    fun statuses(): List<MoblinkRelayStatus> = synchronized(lock) {
        relays.values.filter { it.identified }.sortedBy { it.name }.map {
            MoblinkRelayStatus(
                it.name,
                it.batteryPercentage,
                it.thermalState,
            )
        }
    }

    // Call with lock held so replacement, stop and timeouts can invalidate the pending reply.
    private fun startTunnel(relay: Relay, target: Destination, resetBackoff: Boolean = true) {
        if (destination !== target || relays[relay.socket] !== relay) return
        relay.clearTunnel(resetBackoff = resetBackoff)
        // A removal listener can synchronously stop, replace or restart this start.
        if (destination !== target || relays[relay.socket] !== relay || relay.tunnelRequestId != null || relay.tunnelRetry != null) {
            return
        }
        val address = target.address
        val destinationPort = target.port
        val requestId = relay.request(MoblinkRequest.StartTunnel(address, destinationPort)) { result, data ->
            if (destination !== target || relays[relay.socket] !== relay) return@request
            relay.tunnelTimeout?.cancel()
            relay.tunnelTimeout = null
            relay.tunnelRequestId = null
            val tunnelPort = (data as? MoblinkResponse.StartTunnel)?.port?.takeIf { it in 1..65535 }
            val host = relay.socket.remoteSocketAddress?.address?.hostAddress
            if (result != MoblinkResult.OK || tunnelPort == null || host == null) {
                listener.log("Relay ${relay.name}: tunnel to $address:$destinationPort failed ($result)")
                scheduleTunnelRetry(relay, target)
                return@request
            }
            relay.nextTunnelRetryDelayNanos = RETRY_INITIAL_DELAY_NANOS
            // The tunnel is at the relay's address, on the port it answered with.
            val tunnel = MoblinkTunnel(host.substringBefore('%'), tunnelPort, relay.relayId ?: return@request, relay.name)
            relay.tunnel = tunnel
            listener.log("Relay ${relay.name}: tunnel at ${tunnel.host}:${tunnel.port}")
            listener.tunnelAdded(tunnel)
        }
        relay.tunnelRequestId = requestId
        relay.tunnelTimeout = activeScheduler()?.schedule(START_TUNNEL_TIMEOUT_NANOS) {
            synchronized(lock) {
                if (destination !== target || relays[relay.socket] !== relay || relay.tunnelRequestId != requestId) {
                    return@synchronized
                }
                relay.tunnelTimeout = null
                relay.tunnelRequestId = null
                relay.requests.remove(requestId)
                listener.log("Relay ${relay.name}: tunnel to $address:$destinationPort timed out")
                scheduleTunnelRetry(relay, target)
            }
        }
    }

    private fun scheduleTunnelRetry(relay: Relay, target: Destination) {
        if (destination !== target || relays[relay.socket] !== relay) return
        relay.cancelTunnelTimers()
        val attempt = relay.tunnelRetryAttempt
        val delay = relay.nextTunnelRetryDelayNanos
        relay.tunnelRetry = activeScheduler()?.schedule(delay) {
            synchronized(lock) {
                if (destination !== target || relays[relay.socket] !== relay || relay.tunnelRetryAttempt != attempt) {
                    return@synchronized
                }
                relay.tunnelRetry = null
                relay.nextTunnelRetryDelayNanos = (delay * 2).coerceAtMost(RETRY_MAX_DELAY_NANOS)
                startTunnel(relay, target, resetBackoff = false)
            }
        }
    }

    private fun handleIdentify(relay: Relay, message: MoblinkMessageToStreamer.Identify) {
        val host = relay.socket.remoteSocketAddress?.address?.hostAddress.orEmpty()
        val expected = remoteControlHashPassword(relay.challenge, relay.salt, password)
        if (!MessageDigest.isEqual(expected.toByteArray(), message.authentication.toByteArray())) {
            lockout.recordFailure(host)
            listener.log("Relay ${message.name.take(30)} at $host: wrong password")
            relay.send(MoblinkMessageToRelay.Identified(MoblinkResult.WRONG_PASSWORD))
            relay.socket.close()
            return
        }
        // Upstream: a relay that reconnects replaces its old connection.
        val replaced = synchronized(lock) {
            if (relays[relay.socket] !== relay) return
            lockout.recordSuccess(host)
            val previous = relays.values.firstOrNull { it !== relay && it.relayId == message.id }
            previous?.let {
                relays.remove(it.socket)
                it.clearTunnel()
            }
            relay.relayId = message.id
            relay.name = message.name.substringBefore('\n').trim().take(30)
            relay.identified = true
            listener.log("Relay ${relay.name} at $host: connected" + if (destination == null) ", tunnel when live with SRTLA" else "")
            relay.send(MoblinkMessageToRelay.Identified(MoblinkResult.OK))
            destination?.let { startTunnel(relay, it) }
            previous
        }
        replaced?.socket?.close()
        updateStatus()
        listener.relaysChanged()
    }

    private inner class Server(address: InetSocketAddress) : WebSocketServer(address, listOf(LimitedDraft(MAXIMUM_MESSAGE_SIZE))) {
        override fun onStart() = Unit

        override fun onOpen(socket: WebSocket, handshake: ClientHandshake) {
            val local = socket.localSocketAddress?.address
            val remote = socket.remoteSocketAddress?.address
            val host = remote?.hostAddress.orEmpty()
            val refusal = lockout.refusal(local, remote, acceptLocalAddress)
            if (local == null || refusal != null) {
                listener.log("Refused $host on ${local?.hostAddress}: $refusal")
                socket.close()
                return
            }
            listener.log("Connection from $host on ${local.hostAddress}")
            val relay = Relay(socket)
            synchronized(lock) { relays[socket] = relay }
            relay.send(MoblinkMessageToRelay.Hello(REMOTE_CONTROL_API_VERSION, MoblinkAuthentication(relay.challenge, relay.salt)))
        }

        override fun onClose(socket: WebSocket, code: Int, reason: String?, remote: Boolean) {
            val relay = synchronized(lock) { relays.remove(socket)?.also { it.clearTunnel() } } ?: return
            listener.log("Relay ${relay.name.ifEmpty { "(not identified)" }}: disconnected")
            listener.relaysChanged()
        }

        override fun onMessage(socket: WebSocket, message: String) {
            val relay = synchronized(lock) { relays[socket] } ?: return
            val parsed = try {
                MoblinkMessageToStreamer.fromJson(message)
            } catch (e: Exception) {
                // Upstream closes on anything it cannot decode.
                socket.close()
                return
            }
            when (parsed) {
                is MoblinkMessageToStreamer.Identify -> handleIdentify(relay, parsed)
                is MoblinkMessageToStreamer.Response -> {
                    synchronized(lock) {
                        if (relays[socket] === relay && relay.identified) {
                            relay.requests.remove(parsed.id)?.invoke(parsed.result, parsed.data)
                        }
                    }
                }
            }
        }

        override fun onError(socket: WebSocket?, error: Exception) = Unit
    }

    companion object {
        /** The largest message (or frame) a relay may send: real ones are a few hundred bytes. */
        const val MAXIMUM_MESSAGE_SIZE = 64 * 1024
        const val START_TUNNEL_TIMEOUT_NANOS = 5_000_000_000L
        const val RETRY_INITIAL_DELAY_NANOS = 500_000_000L
        const val RETRY_MAX_DELAY_NANOS = 10_000_000_000L
    }
}
