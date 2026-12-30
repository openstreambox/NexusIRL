package io.github.mesmerize08.nexusirl.moblink

import io.github.mesmerize08.nexusirl.core.websocket.ReconnectingWebSocket
import io.github.mesmerize08.nexusirl.remotecontrol.remoteControlHashPassword
import io.github.mesmerize08.nexusirl.transport.srt.net.BondingInterface
import io.github.mesmerize08.nexusirl.transport.srt.net.InterfaceType
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Per-relay tunnel restart on [MoblinkStreamer]. */
class MoblinkStreamerRestartTest {
    private class Cellular : BondingInterface {
        override val id = "cellular"
        override val type = InterfaceType.CELLULAR
        override val name = "rmnet0"

        override fun bind(socket: DatagramSocket) = Unit
    }

    private class Events(private val onRemoved: (MoblinkTunnel) -> Unit = {}) : MoblinkStreamerListener {
        val added = LinkedBlockingQueue<MoblinkTunnel>()
        val removed = LinkedBlockingQueue<MoblinkTunnel>()

        override fun tunnelAdded(tunnel: MoblinkTunnel) {
            added += tunnel
        }

        override fun tunnelRemoved(tunnel: MoblinkTunnel) {
            removed += tunnel
            onRemoved(tunnel)
        }
    }

    private fun connectRelay(
        port: Int,
        relayId: UUID,
        name: String,
        requests: LinkedBlockingQueue<MoblinkMessageToRelay.Request>,
    ): WebSocket {
        Thread.sleep(200)
        return ReconnectingWebSocket.LOCAL_NETWORK_CLIENT.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:$port").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val message = MoblinkMessageToRelay.fromJson(text)) {
                        is MoblinkMessageToRelay.Hello -> {
                            val auth = message.authentication
                            val hash = remoteControlHashPassword(auth.challenge, auth.salt, "1234")
                            webSocket.send(MoblinkMessageToStreamer.Identify(relayId, name, hash).toJson())
                        }
                        is MoblinkMessageToRelay.Request -> requests += message
                        else -> Unit
                    }
                }
            },
        )
    }

    private fun nextStartTunnel(requests: LinkedBlockingQueue<MoblinkMessageToRelay.Request>): MoblinkMessageToRelay.Request {
        while (true) {
            val request = assertNotNull(requests.poll(5, TimeUnit.SECONDS))
            if (request.data is MoblinkRequest.StartTunnel) return request
        }
    }

    private fun replyToTunnel(relay: WebSocket, request: MoblinkMessageToRelay.Request, port: Int) {
        relay.send(MoblinkMessageToStreamer.Response(request.id, MoblinkResult.OK, MoblinkResponse.StartTunnel(port)).toJson())
    }

    @Test
    fun restartTunnelAffectsOnlyTheRequestedRelay() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id1 = UUID.randomUUID()
        val id2 = UUID.randomUUID()
        val requests1 = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val requests2 = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay1 = connectRelay(port, id1, "Relay-1", requests1)
        val relay2 = connectRelay(port, id2, "Relay-2", requests2)
        try {
            val initial1 = nextStartTunnel(requests1)
            val initial2 = nextStartTunnel(requests2)
            replyToTunnel(relay1, initial1, 16001)
            replyToTunnel(relay2, initial2, 16002)
            val firstTwo = setOf(
                assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port,
                assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port,
            )
            assertEquals(setOf(16001, 16002), firstTwo)
            requests1.clear()
            requests2.clear()

            streamer.restartTunnel(id1)
            assertEquals(16001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val restarted = nextStartTunnel(requests1)
            assertEquals(MoblinkRequest.StartTunnel("127.0.0.1", 15000), restarted.data)
            replyToTunnel(relay1, restarted, 16011)
            assertEquals(16011, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Relay-2 never received a restart request or tunnel removal.
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests2.poll(5, TimeUnit.SECONDS)?.data)
            assertNull(events.removed.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            relay1.cancel()
            relay2.cancel()
            streamer.stop()
        }
    }

    @Test
    fun oldStartTunnelReplyArrivingAfterRestartIsIgnored() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            val first = nextStartTunnel(requests)
            // First request has not been answered yet when restartTunnel asks again.
            streamer.restartTunnel(id)
            val second = nextStartTunnel(requests)

            // Late answer to the first request arrives before the answer to the second.
            replyToTunnel(relay, first, 17001)
            replyToTunnel(relay, second, 17002)
            assertEquals(17002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Another restart where the second request's answer arrives after the third's.
            streamer.restartTunnel(id)
            assertEquals(17002, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val third = nextStartTunnel(requests)
            streamer.restartTunnel(id)
            val fourth = nextStartTunnel(requests)
            replyToTunnel(relay, fourth, 17004)
            replyToTunnel(relay, third, 17003)
            assertEquals(17004, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            assertNull(events.added.poll(200, TimeUnit.MILLISECONDS))
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun restartTunnelWithSamePortRemovesThenAdds() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 18000)
            val original = assertNotNull(events.added.poll(5, TimeUnit.SECONDS))
            assertEquals(18000, original.port)

            streamer.restartTunnel(id)
            assertEquals(original, events.removed.poll(5, TimeUnit.SECONDS))
            replyToTunnel(relay, nextStartTunnel(requests), 18000)
            val replacement = assertNotNull(events.added.poll(5, TimeUnit.SECONDS))
            assertEquals(original, replacement)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun restartTunnelDoesNothingAfterStopTunnelsOrForUnknownRelay() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 19000)
            assertEquals(19000, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            // Unknown relay id does nothing, while known relay id restarts.
            streamer.restartTunnel(UUID.randomUUID())
            streamer.restartTunnel(id)
            assertEquals(19000, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            replyToTunnel(relay, nextStartTunnel(requests), 19001)
            assertEquals(19001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            // After stopTunnels, restartTunnel sends nothing.
            streamer.stopTunnels()
            assertEquals(19001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            streamer.restartTunnel(id)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun stoppingFromRemovalCallbackDuringRestartCancelsNewRequest() {
        val port = ServerSocket(0).use { it.localPort }
        lateinit var streamer: MoblinkStreamer
        var stopOnRemove = false
        val events = Events {
            if (stopOnRemove) {
                streamer.stopTunnels()
            }
        }
        streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 20000)
            val tunnel = assertNotNull(events.added.poll(5, TimeUnit.SECONDS))
            requests.clear()

            stopOnRemove = true
            streamer.restartTunnel(id)
            assertEquals(tunnel, events.removed.poll(5, TimeUnit.SECONDS))
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun restartTunnelEndToEndWithMoblinkRelay() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val server = DatagramSocket(0).apply { soTimeout = 5000 }
        val relayId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A99")
        val relay = MoblinkRelay(
            relayId,
            "Pixel",
            "ws://127.0.0.1:$port",
            "1234",
            { MoblinkResponse.Status(80, MoblinkThermalState.WHITE) },
            ReconnectingWebSocket.LOCAL_NETWORK_CLIENT,
        ) {}
        try {
            Thread.sleep(300)
            relay.setInterfaces(listOf(Cellular()))
            streamer.startTunnels("127.0.0.1", server.localPort)
            val first = assertNotNull(events.added.poll(10, TimeUnit.SECONDS))

            streamer.restartTunnel(relayId)
            assertEquals(first, events.removed.poll(5, TimeUnit.SECONDS))
            val second = assertNotNull(events.added.poll(10, TimeUnit.SECONDS))
            assertEquals(relayId, second.relayId)

            DatagramSocket(0).use { media ->
                media.soTimeout = 5000
                media.send(DatagramPacket("after-restart".toByteArray(), 13, InetSocketAddress(second.host, second.port)))
                val received = DatagramPacket(ByteArray(100), 100)
                server.receive(received)
                assertEquals("after-restart", String(received.data, 0, received.length))
            }
        } finally {
            relay.stop()
            streamer.stop()
            server.close()
        }
    }
}
