package io.github.mesmerize08.nexusirl.moblink

import io.github.mesmerize08.nexusirl.core.clock.Cancellable
import io.github.mesmerize08.nexusirl.core.clock.ManualSerialExecutor
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        val changed = LinkedBlockingQueue<Unit>()

        override fun tunnelAdded(tunnel: MoblinkTunnel) {
            added += tunnel
        }

        override fun tunnelRemoved(tunnel: MoblinkTunnel) {
            removed += tunnel
            onRemoved(tunnel)
        }

        override fun relaysChanged() {
            changed += Unit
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
        val gen = streamer.startTunnels("127.0.0.1", 15000)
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

            streamer.restartTunnel(id1, gen, "127.0.0.1", 16001)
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
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            val first = nextStartTunnel(requests)
            // First request has not been answered yet when restartTunnel asks again.
            streamer.restartTunnel(id, gen, "127.0.0.1", 17001)
            val second = nextStartTunnel(requests)

            // Late answer to the first request arrives before the answer to the second.
            replyToTunnel(relay, first, 17001)
            replyToTunnel(relay, second, 17002)
            assertEquals(17002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Another restart where the second request's answer arrives after the third's.
            streamer.restartTunnel(id, gen, "127.0.0.1", 17002)
            assertEquals(17002, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val third = nextStartTunnel(requests)
            streamer.restartTunnel(id, gen, "127.0.0.1", 17002)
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
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 18000)
            val original = assertNotNull(events.added.poll(5, TimeUnit.SECONDS))
            assertEquals(18000, original.port)

            streamer.restartTunnel(id, gen, "127.0.0.1", 18000)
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
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 19000)
            assertEquals(19000, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            // Unknown relay id does nothing, while known relay id restarts.
            streamer.restartTunnel(UUID.randomUUID(), gen, "127.0.0.1", 19000)
            streamer.restartTunnel(id, gen, "127.0.0.1", 19000)
            assertEquals(19000, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            replyToTunnel(relay, nextStartTunnel(requests), 19001)
            assertEquals(19001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            // After stopTunnels, restartTunnel sends nothing.
            streamer.stopTunnels()
            assertEquals(19001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            streamer.restartTunnel(id, gen, "127.0.0.1", 19001)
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
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 20000)
            val tunnel = assertNotNull(events.added.poll(5, TimeUnit.SECONDS))
            requests.clear()

            stopOnRemove = true
            streamer.restartTunnel(id, gen, "127.0.0.1", 20000)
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
            val gen = streamer.startTunnels("127.0.0.1", server.localPort)
            val first = assertNotNull(events.added.poll(10, TimeUnit.SECONDS))

            streamer.restartTunnel(relayId, gen, first.host, first.port)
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

    @Test
    fun restartFromEndedStreamDoesNothingToNewStreamWithSameDestination() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val gen1 = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 21001)
            assertEquals(21001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Stream 1 ends and Stream 2 starts with the exact same address and port.
            streamer.stopTunnels()
            assertEquals(21001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val gen2 = streamer.startTunnels("127.0.0.1", 15000)
            assertTrue(gen2 != gen1)
            replyToTunnel(relay, nextStartTunnel(requests), 21002)
            assertEquals(21002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            // A delayed restart from Stream 1 must not touch Stream 2's tunnel.
            streamer.restartTunnel(id, gen1, "127.0.0.1", 21002)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            assertNull(events.removed.poll(100, TimeUnit.MILLISECONDS))

            // A delayed startTunnels from an older generation after stopTunnels is also ignored.
            streamer.stopTunnels(gen2 + 1)
            assertEquals(21002, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()
            streamer.startTunnels("127.0.0.1", 15000, gen2)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun restartingFromRemovalCallbackSendsSingleRequest() {
        val port = ServerSocket(0).use { it.localPort }
        lateinit var streamer: MoblinkStreamer
        val id = UUID.randomUUID()
        var gen = 0L
        var restartOnRemove = false
        val events = Events {
            if (restartOnRemove) {
                restartOnRemove = false
                streamer.restartTunnel(id, gen, "127.0.0.1", 21500)
            }
        }
        streamer = MoblinkStreamer(port, "1234", events).also { it.start() }
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            replyToTunnel(relay, nextStartTunnel(requests), 21500)
            assertEquals(21500, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            requests.clear()

            restartOnRemove = true
            streamer.restartTunnel(id, gen, "127.0.0.1", 21500)
            assertEquals(21500, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            streamer.updateStatus()

            // Exactly one StartTunnel request must arrive before the Status barrier.
            val seen = ArrayList<MoblinkRequest>()
            while (true) {
                val request = assertNotNull(requests.poll(5, TimeUnit.SECONDS)).data
                seen.add(request)
                if (request == MoblinkRequest.Status) break
            }
            assertEquals(listOf(MoblinkRequest.StartTunnel("127.0.0.1", 15000), MoblinkRequest.Status), seen)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun rejectedOrPortlessStartTunnelRetriesWithBackoffAndResetsOnSuccess() {
        val port = ServerSocket(0).use { it.localPort }
        val scheduler = ManualSerialExecutor()
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events, scheduler = scheduler).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            // 1. Initial StartTunnel rejected -> retries after 500 ms.
            val first = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(first.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)

            val expectedDelays = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 10_000L)
            for ((index, delay) in expectedDelays.withIndex()) {
                scheduler.advanceMillis(delay - 1)
                streamer.updateStatus()
                assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data, "retried early on step $index")

                scheduler.advanceMillis(1)
                val retry = nextStartTunnel(requests)
                when (index) {
                    // Answer OK without port (null data) on try 1, Status response on try 2, error on rest.
                    0 -> relay.send(MoblinkMessageToStreamer.Response(retry.id, MoblinkResult.OK, null).toJson())
                    1 -> relay.send(MoblinkMessageToStreamer.Response(retry.id, MoblinkResult.OK, MoblinkResponse.Status()).toJson())
                    else -> relay.send(MoblinkMessageToStreamer.Response(retry.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
                }
                waitForRequestProcessed(streamer, relay, requests, events)
            }

            // Next retry succeeds -> tunnel added and backoff resets to 500 ms.
            scheduler.advanceMillis(10_000)
            val ok = nextStartTunnel(requests)
            replyToTunnel(relay, ok, 22001)
            assertEquals(22001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Reject after a restart -> waits 500 ms again (not 10 s).
            streamer.restartTunnel(id, gen, "127.0.0.1", 22001)
            assertEquals(22001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val afterRestart = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(afterRestart.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)

            scheduler.advanceMillis(499)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            scheduler.advanceMillis(1)
            val fastRetry = nextStartTunnel(requests)
            replyToTunnel(relay, fastRetry, 22002)
            assertEquals(22002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun unansweredStartTunnelTimesOutAfterFiveSecondsAndIgnoresLateReply() {
        val port = ServerSocket(0).use { it.localPort }
        val scheduler = ManualSerialExecutor()
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events, scheduler = scheduler).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            val first = nextStartTunnel(requests)
            // No answer for 5 s -> times out and schedules retry after 500 ms.
            scheduler.advanceMillis(5_000)
            // Late reply to timed-out request arrives during the 500 ms wait and must not add a tunnel.
            replyToTunnel(relay, first, 23001)
            waitForRequestProcessed(streamer, relay, requests, events)
            assertNull(events.added.poll(100, TimeUnit.MILLISECONDS))

            scheduler.advanceMillis(499)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            scheduler.advanceMillis(1)
            val second = nextStartTunnel(requests)
            assertTrue(second.id != first.id)

            // Second request also unanswered -> 5 s timeout + 1 s wait before third.
            scheduler.advanceMillis(5_999)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            scheduler.advanceMillis(1)
            val third = nextStartTunnel(requests)
            replyToTunnel(relay, third, 23003)
            assertEquals(23003, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    @Test
    fun pendingStartTunnelRetryCancelsOnStopNewStartRestartCloseReplaceAndLeavesNoThread() {
        val port = ServerSocket(0).use { it.localPort }
        val scheduler = ManualSerialExecutor()
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events, scheduler = scheduler).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val gen1 = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        var replacement: WebSocket? = null
        try {
            // Cancel on stopTunnels.
            val req1 = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(req1.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)
            streamer.stopTunnels()
            scheduler.advanceMillis(15_000)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)

            // Cancel on new startTunnels.
            val gen2 = streamer.startTunnels("127.0.0.1", 15001)
            val req2 = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(req2.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)
            val gen3 = streamer.startTunnels("127.0.0.1", 15002)
            assertTrue(gen3 != gen2 && gen2 != gen1)
            val req3 = nextStartTunnel(requests)
            assertEquals(MoblinkRequest.StartTunnel("127.0.0.1", 15002), req3.data)

            // Cancel on restartTunnel (no duplicate request when old retry time elapses).
            relay.send(MoblinkMessageToStreamer.Response(req3.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)
            streamer.restartTunnel(id, gen3, "127.0.0.1", 24000)
            val req4 = nextStartTunnel(requests)
            replyToTunnel(relay, req4, 24001)
            assertEquals(24001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            scheduler.advanceMillis(15_000)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)

            // Cancel when replaced by a reconnecting relay with the same id.
            streamer.restartTunnel(id, gen3, "127.0.0.1", 24001)
            assertEquals(24001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val req5 = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(req5.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)
            val requests2 = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
            replacement = connectRelay(port, id, "Relay", requests2)
            val req6 = nextStartTunnel(requests2)
            replyToTunnel(replacement, req6, 24002)
            assertEquals(24002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)
            scheduler.advanceMillis(15_000)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests2.poll(5, TimeUnit.SECONDS)?.data)

            // Cancel on relay close.
            streamer.restartTunnel(id, gen3, "127.0.0.1", 24002)
            assertEquals(24002, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            val req7 = nextStartTunnel(requests2)
            replacement.send(MoblinkMessageToStreamer.Response(req7.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, replacement, requests2, events)
            replacement.close(1000, null)
            Thread.sleep(200)
            scheduler.advanceMillis(15_000)
            assertNull(events.added.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            replacement?.cancel()
            relay.cancel()
            streamer.stop()
        }

        // Default scheduler thread shuts down cleanly on stop().
        val port2 = ServerSocket(0).use { it.localPort }
        val defaultStreamer = MoblinkStreamer(port2, "1234", Events()).also { it.start() }
        defaultStreamer.startTunnels("127.0.0.1", 15000)
        val reqs = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val ws = connectRelay(port2, UUID.randomUUID(), "Relay", reqs)
        try {
            nextStartTunnel(reqs)
            assertTrue(Thread.getAllStackTraces().keys.any { it.name == "moblink-streamer" && it.isAlive })
        } finally {
            ws.cancel()
            defaultStreamer.stop()
        }
        val deadline = System.currentTimeMillis() + 3_000
        while (
            Thread.getAllStackTraces().keys.any { it.name == "moblink-streamer" && it.isAlive } &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(25)
        }
        assertFalse(Thread.getAllStackTraces().keys.any { it.name == "moblink-streamer" && it.isAlive })
    }

    @Test
    fun lateRestartForTheOldSocketLeavesTheReconnectedRelaysTunnelAlone() {
        val port = ServerSocket(0).use { it.localPort }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events, scheduler = ManualSerialExecutor()).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val old = connectRelay(port, id, "Relay", requests)
        var reconnected: WebSocket? = null
        try {
            replyToTunnel(old, nextStartTunnel(requests), 25001)
            assertEquals(25001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // The relay connects again before its old socket is closed, and gets a healthy tunnel.
            val relay = connectRelay(port, id, "Relay", requests).also { reconnected = it }
            replyToTunnel(relay, nextStartTunnel(requests), 25002)
            assertEquals(25001, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            assertEquals(25002, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // The restart for the old tunnel runs only now.
            streamer.restartTunnel(id, gen, "127.0.0.1", 25001)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            assertNull(events.removed.poll())

            // One for the current tunnel still works.
            streamer.restartTunnel(id, gen, "127.0.0.1", 25002)
            assertEquals(25002, assertNotNull(events.removed.poll(5, TimeUnit.SECONDS)).port)
            assertNotNull(nextStartTunnel(requests))
        } finally {
            old.cancel()
            reconnected?.cancel()
            streamer.stop()
        }
    }

    @Test
    fun cancelledRetryAlreadyWaitingForTheLockDoesNothing() {
        val port = ServerSocket(0).use { it.localPort }
        val manual = ManualSerialExecutor()
        // Cancelling comes too late: the timer has fired and waits for the streamer's lock.
        val scheduler = object : SerialExecutor by manual {
            override fun schedule(delayNanos: Long, task: () -> Unit): Cancellable {
                manual.schedule(delayNanos, task)
                return Cancellable {}
            }
        }
        val events = Events()
        val streamer = MoblinkStreamer(port, "1234", events, scheduler = scheduler).also { it.start() }
        val id = UUID.randomUUID()
        val requests = LinkedBlockingQueue<MoblinkMessageToRelay.Request>()
        val gen = streamer.startTunnels("127.0.0.1", 15000)
        val relay = connectRelay(port, id, "Relay", requests)
        try {
            val rejected = nextStartTunnel(requests)
            relay.send(MoblinkMessageToStreamer.Response(rejected.id, MoblinkResult.UNKNOWN_REQUEST).toJson())
            waitForRequestProcessed(streamer, relay, requests, events)

            streamer.restartTunnel(id, gen, "127.0.0.1", 26000)
            replyToTunnel(relay, nextStartTunnel(requests), 26001)
            assertEquals(26001, assertNotNull(events.added.poll(5, TimeUnit.SECONDS)).port)

            // Past the old retry and both timeouts.
            manual.advanceMillis(6_000)
            streamer.updateStatus()
            assertEquals(MoblinkRequest.Status, requests.poll(5, TimeUnit.SECONDS)?.data)
            assertNull(events.removed.poll())
        } finally {
            relay.cancel()
            streamer.stop()
        }
    }

    /**
     * Round-trips a Status request and reply on the same TCP stream so any preceding client message
     * is guaranteed to have been processed by the streamer before returning.
     */
    private fun waitForRequestProcessed(
        streamer: MoblinkStreamer,
        relay: WebSocket,
        requests: LinkedBlockingQueue<MoblinkMessageToRelay.Request>,
        events: Events,
    ) {
        events.changed.clear()
        streamer.updateStatus()
        val statusReq = generateSequence { assertNotNull(requests.poll(5, TimeUnit.SECONDS)) }
            .first { it.data == MoblinkRequest.Status }
        relay.send(MoblinkMessageToStreamer.Response(statusReq.id, MoblinkResult.OK, MoblinkResponse.Status(50)).toJson())
        assertNotNull(events.changed.poll(5, TimeUnit.SECONDS))
    }
}
