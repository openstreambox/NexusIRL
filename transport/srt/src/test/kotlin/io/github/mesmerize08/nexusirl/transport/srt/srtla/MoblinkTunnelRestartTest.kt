package io.github.mesmerize08.nexusirl.transport.srt.srtla

import io.github.mesmerize08.nexusirl.core.clock.ManualSerialExecutor
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.transport.srt.SrtStream
import io.github.mesmerize08.nexusirl.transport.srt.SrtStreamConfig
import io.github.mesmerize08.nexusirl.transport.srt.SrtlaPacketType
import io.github.mesmerize08.nexusirl.transport.srt.createSrtlaPacket
import io.github.mesmerize08.nexusirl.transport.srt.getSrtControlPacketType
import io.github.mesmerize08.nexusirl.transport.srt.getSrtSequenceNumber
import io.github.mesmerize08.nexusirl.transport.srt.isSrtDataPacket
import io.github.mesmerize08.nexusirl.transport.srt.net.BondingInterface
import io.github.mesmerize08.nexusirl.transport.srt.net.InterfaceType
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLink
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkEvent
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkFactory
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkListener
import io.github.mesmerize08.nexusirl.transport.srt.setUInt32Be
import java.net.DatagramSocket
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Recovery and backoff of failed Moblink relay paths in SRTLA. */
class MoblinkTunnelRestartTest {
    private class Network(override val name: String, override val type: InterfaceType) : BondingInterface {
        override val id = name

        override fun bind(socket: DatagramSocket) = Unit
    }

    /** Tracks UDP links by `host:port` (relays) or interface id (local paths). */
    private class Links : UdpLinkFactory {
        val brokenEndpoints = HashSet<String>()
        val silentEndpoints = HashSet<String>()
        val opens = ArrayList<String>()
        val closes = HashMap<String, Int>()
        val open = ArrayList<String>()
        val dataReceived = HashMap<String, Int>()
        var reg1Count = 0
        private var registered = false

        fun opens(key: String) = opens.count { it == key }

        fun openCount(key: String) = open.count { it == key }

        override fun open(
            host: String,
            port: Int,
            bondingInterface: BondingInterface?,
            executor: SerialExecutor,
            listener: UdpLinkListener,
        ): UdpLink {
            val endpoint = "$host:$port"
            val key = if (host == SERVER_HOST && port == SERVER_PORT) bondingInterface?.id ?: endpoint else endpoint
            opens.add(key)
            check(opens.size < 1000) { "opened ${opens.size} links" }
            open.add(key)
            val link = object : UdpLink {
                var closed = false

                fun post(event: UdpLinkEvent) = executor.execute {
                    if (!closed) {
                        listener.onEvent(event)
                    }
                }

                override fun send(packet: ByteArray) {
                    if (key in silentEndpoints) {
                        return
                    }
                    if (isSrtDataPacket(packet)) {
                        dataReceived.merge(key, 1, Int::plus)
                        val ack = createSrtlaPacket(SrtlaPacketType.ACK, 8)
                        ack.setUInt32Be(getSrtSequenceNumber(packet), 4)
                        post(UdpLinkEvent.Packet(ack))
                        return
                    }
                    val answer = when (getSrtControlPacketType(packet)) {
                        SrtlaPacketType.REG2 ->
                            createSrtlaPacket(if (registered) SrtlaPacketType.REG3 else SrtlaPacketType.REG_NGP, 2)
                        SrtlaPacketType.REG1 -> {
                            reg1Count += 1
                            registered = true
                            createSrtlaPacket(SrtlaPacketType.REG2, 258).also { packet.copyInto(it, 2, 2) }
                        }
                        SrtlaPacketType.KEEPALIVE -> packet
                        else -> return
                    }
                    post(UdpLinkEvent.Packet(answer))
                }

                override fun close() {
                    if (!closed) {
                        closed = true
                        open.remove(key)
                        closes.merge(key, 1, Int::plus)
                    }
                }
            }
            link.post(if (key in brokenEndpoints) UdpLinkEvent.Failed("Network is unreachable") else UdpLinkEvent.Ready)
            return link
        }
    }

    private class Events : SrtlaClientListener {
        var ready = 0
        val errors = ArrayList<String>()
        val restarts = ArrayList<UUID>()
        val failedEndpoints = ArrayList<String>()
        val destinations = ArrayList<String>()

        override fun onReady() {
            ready += 1
        }

        override fun onError(message: String) {
            errors.add(message)
        }

        override fun onPacketFromServer(packet: ByteArray) = Unit

        override fun onMoblinkDestinationAddress(address: String, port: Int) {
            destinations.add("$address:$port")
        }

        override fun onMoblinkRestartTunnel(relayId: UUID, failedHost: String, failedPort: Int) {
            restarts.add(relayId)
            failedEndpoints.add("$failedHost:$failedPort")
        }
    }

    private val executor = ManualSerialExecutor()
    private val links = Links()
    private val events = Events()
    private val wifi = Network("wlan0", InterfaceType.WIFI)
    private val relay1 = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val relay2 = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private var nextSn = 1L

    private fun startClient(vararg networks: BondingInterface): SrtlaClient =
        SrtlaClient(events, false, 7, false, links, executor, executor.clock).apply {
            setInterfaces(networks.toList())
            start(SERVER_HOST, SERVER_PORT, 6.0)
            executor.advanceMillis(100)
        }

    private fun sendData(client: SrtlaClient, count: Int) {
        // Send a burst before flushing so packets are in flight on both Wi-Fi and the relay.
        executor.execute {
            repeat(count) {
                val packet = ByteArray(16 + 188)
                packet.setUInt32Be(nextSn++, 0)
                client.handleLocalPacket(packet)
            }
        }
        executor.advanceMillis(20)
        // One more packet after 20 ms triggers SrtlaClient's periodic flush for any buffered packets.
        executor.execute {
            val packet = ByteArray(16 + 188)
            packet.setUInt32Be(nextSn++, 0)
            client.handleLocalPacket(packet)
        }
        executor.runPending()
    }

    @Test
    fun failedRelayWaitsBeforeRestartAndLeavesWifiAndGroupUntouched() {
        val client = startClient(wifi)
        client.addMoblink("192.168.1.10", 40001, relay1, "Relay-1", wifi)
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertEquals(1, links.reg1Count)

        // Cut only Relay-1's path; keepalive times out after 5 s (next tick at 6 s).
        links.silentEndpoints.add("192.168.1.10:40001")
        executor.advanceMillis(6_000)
        // Dead path is stopped right away (no repeat calls), waiting 500 ms before asking the relay.
        assertEquals(emptyList(), events.restarts.toList())
        assertEquals(1, links.closes["192.168.1.10:40001"])
        assertEquals(listOf("WiFi"), client.connectionStatistics().map { it.name })

        executor.advanceMillis(500)
        assertEquals(listOf(relay1), events.restarts.toList())
        assertEquals(listOf("192.168.1.10:40001"), events.failedEndpoints.toList())
        // Waiting for the relay to answer does not trigger repeated requests.
        executor.advanceMillis(5_000)
        assertEquals(listOf(relay1), events.restarts.toList())

        // Relay opens a new tunnel on a new port; it joins the existing group and carries data.
        client.removeMoblink("192.168.1.10", 40001, relay1)
        client.addMoblink("192.168.1.10", 40002, relay1, "Relay-1", wifi)
        executor.advanceMillis(100)
        sendData(client, 30)

        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertTrue((links.dataReceived["192.168.1.10:40002"] ?: 0) > 0)
        assertEquals(1, links.opens("wlan0"))
        assertEquals(null, links.closes["wlan0"])
        assertEquals(1, links.reg1Count)
        assertEquals(1, events.ready)
        assertEquals(emptyList(), events.errors.toList())
    }

    @Test
    fun backoffGrowsUpToCapAndResetsOnlyAfterPathCarriesData() {
        val client = startClient(wifi)
        val expectedDelays = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 10_000L)
        var port = 41000

        for ((index, delay) in expectedDelays.withIndex()) {
            val currentPort = port++
            val endpoint = "192.168.1.10:$currentPort"
            links.brokenEndpoints.add(endpoint)
            client.addMoblink("192.168.1.10", currentPort, relay1, "Relay-1", wifi)
            executor.advanceMillis(delay - 1)
            assertEquals(index, events.restarts.size, "fired early on try ${index + 1}")
            executor.advanceMillis(1)
            assertEquals(index + 1, events.restarts.size, "did not fire at ${delay}ms on try ${index + 1}")
            client.removeMoblink("192.168.1.10", currentPort, relay1)
        }

        // Registering (REG3) without carrying data does NOT reset the 10 s backoff.
        val noDataPort = port++
        client.addMoblink("192.168.1.10", noDataPort, relay1, "Relay-1", wifi)
        executor.runPending()
        links.silentEndpoints.add("192.168.1.10:$noDataPort")
        executor.advanceMillis(6_000)
        val beforeNoData = events.restarts.size
        executor.advanceMillis(9_999)
        assertEquals(beforeNoData, events.restarts.size)
        executor.advanceMillis(1)
        assertEquals(beforeNoData + 1, events.restarts.size)
        client.removeMoblink("192.168.1.10", noDataPort, relay1)

        // Now the relay comes back and carries data -> backoff resets to 500 ms.
        val workingPort = port++
        client.addMoblink("192.168.1.10", workingPort, relay1, "Relay-1", wifi)
        executor.runPending()
        sendData(client, 40)
        assertTrue((links.dataReceived["192.168.1.10:$workingPort"] ?: 0) > 0)

        links.silentEndpoints.add("192.168.1.10:$workingPort")
        // Advance to the next keepalive timeout tick (5 s after last packet).
        executor.advanceMillis(6_000)
        val beforeResetCheck = events.restarts.size
        // The timeout fired within the last 1 s window; the reset 500 ms retry fires within 500 ms
        // (well before the 10 s capped wait would).
        executor.advanceMillis(500)
        assertEquals(beforeResetCheck + 1, events.restarts.size)
    }

    @Test
    fun relayGoingAwayWhileWaitingCancelsRestart() {
        val client = startClient(wifi)
        links.brokenEndpoints.add("192.168.1.10:42001")
        client.addMoblink("192.168.1.10", 42001, relay1, "Relay-1", wifi)
        executor.advanceMillis(200)
        assertEquals(emptyList(), events.restarts.toList())

        // Relay disconnects during the 500 ms wait.
        client.removeMoblink("192.168.1.10", 42001, relay1)
        executor.advanceMillis(15_000)
        assertEquals(emptyList(), events.restarts.toList())
    }

    @Test
    fun relaySwitchedOffByUserCancelsWaitingRestartAndResumesWhenEnabled() {
        val client = startClient(wifi)
        links.brokenEndpoints.add("192.168.1.10:43001")
        client.addMoblink("192.168.1.10", 43001, relay1, "Relay-1", wifi)
        executor.advanceMillis(200)
        assertEquals(emptyList(), events.restarts.toList())

        // User switches Relay-1 off while the try is waiting.
        client.setConnectionPriorities(
            ConnectionPriorities(
                enabled = true,
                priorities = listOf(
                    ConnectionPriority("WiFi", 1, enabled = true),
                    ConnectionPriority("Relay-1", 1, enabled = false, relayId = relay1),
                ),
            ),
        )
        executor.advanceMillis(15_000)
        assertEquals(emptyList(), events.restarts.toList())

        // Switching it back on resumes restarting it.
        client.setConnectionPriorities(
            ConnectionPriorities(
                enabled = true,
                priorities = listOf(
                    ConnectionPriority("WiFi", 1, enabled = true),
                    ConnectionPriority("Relay-1", 1, enabled = true, relayId = relay1),
                ),
            ),
        )
        executor.advanceMillis(499)
        assertEquals(emptyList(), events.restarts.toList())
        executor.advanceMillis(1)
        assertEquals(listOf(relay1), events.restarts.toList())
    }

    @Test
    fun relayAlreadySwitchedOffDoesNotRestartWhenItFails() {
        val client = startClient(wifi)
        client.setConnectionPriorities(
            ConnectionPriorities(
                enabled = true,
                priorities = listOf(
                    ConnectionPriority("WiFi", 1, enabled = true),
                    ConnectionPriority("Relay-1", 1, enabled = false, relayId = relay1),
                ),
            ),
        )
        links.brokenEndpoints.add("192.168.1.10:43002")
        client.addMoblink("192.168.1.10", 43002, relay1, "Relay-1", wifi)
        executor.advanceMillis(15_000)
        assertEquals(emptyList(), events.restarts.toList())
    }

    @Test
    fun streamStoppingWhileWaitingCancelsRestart() {
        val client = startClient(wifi)
        links.brokenEndpoints.add("192.168.1.10:44001")
        client.addMoblink("192.168.1.10", 44001, relay1, "Relay-1", wifi)
        executor.advanceMillis(200)
        client.stop()
        executor.advanceMillis(15_000)
        assertEquals(emptyList(), events.restarts.toList())
    }

    @Test
    fun twoRelaysOnlyTheFailedOneRestarts() {
        val client = startClient(wifi)
        client.addMoblink("192.168.1.10", 45001, relay1, "Relay-1", wifi)
        client.addMoblink("192.168.1.11", 45002, relay2, "Relay-2", wifi)
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1", "Relay-2"), client.connectionStatistics().map { it.name })

        links.silentEndpoints.add("192.168.1.10:45001")
        executor.advanceMillis(6_000)
        assertEquals(emptyList(), events.restarts.toList())
        assertEquals(listOf("WiFi", "Relay-2"), client.connectionStatistics().map { it.name })

        executor.advanceMillis(500)
        assertEquals(listOf(relay1), events.restarts.toList())
        assertEquals(1, links.opens("192.168.1.11:45002"))
        assertEquals(null, links.closes["192.168.1.11:45002"])
        assertEquals(1, links.opens("wlan0"))
        assertEquals(null, links.closes["wlan0"])
        assertEquals(1, links.reg1Count)
        assertEquals(1, events.ready)
    }

    @Test
    fun newTunnelWithSameAddressAndPortRecoversWithoutDuplicates() {
        val client = startClient(wifi)
        val endpoint = "192.168.1.10:46001"
        client.addMoblink("192.168.1.10", 46001, relay1, "Relay-1", wifi)
        executor.advanceMillis(100)

        links.silentEndpoints.add(endpoint)
        executor.advanceMillis(6_500)
        assertEquals(listOf(relay1), events.restarts.toList())

        // Relay recovers and hands out the exact same host and port.
        links.silentEndpoints.remove(endpoint)
        client.removeMoblink("192.168.1.10", 46001, relay1)
        client.addMoblink("192.168.1.10", 46001, relay1, "Relay-1", wifi)
        executor.advanceMillis(100)
        sendData(client, 30)

        assertEquals(2, links.opens(endpoint))
        assertEquals(1, links.openCount(endpoint))
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertTrue((links.dataReceived[endpoint] ?: 0) > 0)

        // Direct replacement on the same host and port (without prior removeMoblink) leaves one open link.
        client.addMoblink("192.168.1.10", 46001, relay1, "Relay-1", wifi)
        executor.advanceMillis(100)
        assertEquals(3, links.opens(endpoint))
        assertEquals(1, links.openCount(endpoint))
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
    }

    @Test
    fun srtStreamForwardsMoblinkRestartTunnel() {
        val restarted = ArrayList<UUID>()
        val stream = SrtStream(
            SrtStreamConfig("srtla://$SERVER_HOST:$SERVER_PORT"),
            links,
            executor,
            executor.clock,
            object : SrtStream.Listener {
                override fun onConnected() = Unit

                override fun onDisconnected(message: String) = Unit

                override fun onMoblinkRestartTunnel(relayId: UUID, failedHost: String, failedPort: Int) {
                    restarted.add(relayId)
                }
            },
        )
        stream.setInterfaces(listOf(wifi))
        stream.start()
        executor.advanceMillis(100)
        links.brokenEndpoints.add("192.168.1.10:47001")
        stream.addMoblink("192.168.1.10", 47001, relay1, "Relay-1", wifi)
        executor.advanceMillis(500)
        assertEquals(listOf(relay1), restarted.toList())
        stream.stop()
    }

    @Test
    fun plainSrtDoesNotAnnounceDestinationOrAcceptMoblink() {
        val client = SrtlaClient(events, passThrough = true, 7, false, links, executor, executor.clock)
        client.start(SERVER_HOST, SERVER_PORT, 6.0)
        executor.advanceMillis(100)
        assertEquals(emptyList(), events.destinations.toList())

        client.addMoblink("192.168.1.10", 48001, relay1, "Relay-1", wifi)
        executor.advanceMillis(10_000)
        assertEquals(0, links.opens("192.168.1.10:48001"))
        assertEquals(emptyList(), events.restarts.toList())
        client.stop()
    }

    @Test
    fun removeMoblinkMatchesRelayIdAndLeavesOtherRelayAndDirectPathAlone() {
        val client = startClient(wifi)
        // Two relays sharing the direct server endpoint, plus two relays sharing another endpoint.
        client.addMoblink(SERVER_HOST, SERVER_PORT, relay1, "Relay-1", via = null)
        client.addMoblink(SERVER_HOST, SERVER_PORT, relay2, "Relay-2", via = null)
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1", "Relay-2"), client.connectionStatistics().map { it.name })

        // Removing relay2 must leave both WiFi (direct path) and relay1 untouched.
        client.removeMoblink(SERVER_HOST, SERVER_PORT, relay2)
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertEquals(null, links.closes["wlan0"])

        // Removing an unrelated relay id removes nothing.
        client.removeMoblink(SERVER_HOST, SERVER_PORT, UUID.randomUUID())
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertEquals(null, links.closes["wlan0"])

        // Two relays sharing a relay endpoint: removing relay2 leaves relay1 active.
        client.removeMoblink(SERVER_HOST, SERVER_PORT, relay1)
        client.addMoblink("192.168.1.10", 49001, relay1, "Relay-1", wifi)
        client.addMoblink("192.168.1.10", 49001, relay2, "Relay-2", wifi)
        executor.advanceMillis(100)
        client.removeMoblink("192.168.1.10", 49001, relay2)
        executor.advanceMillis(100)
        assertEquals(listOf("WiFi", "Relay-1"), client.connectionStatistics().map { it.name })
        assertEquals(1, links.openCount("192.168.1.10:49001"))
    }

    @Test
    fun switchingOffAllPrioritiesReEnablesAndRestartsRelay() {
        val client = startClient(wifi)
        links.brokenEndpoints.add("192.168.1.10:49101")
        client.addMoblink("192.168.1.10", 49101, relay1, "Relay-1", wifi)
        executor.advanceMillis(200)

        // Switching off Relay-1 while Wi-Fi stays enabled defers its restart.
        client.setConnectionPriorities(
            ConnectionPriorities(
                enabled = true,
                priorities = listOf(
                    ConnectionPriority("WiFi", 1, enabled = true),
                    ConnectionPriority("Relay-1", 1, enabled = false, relayId = relay1),
                ),
            ),
        )
        executor.advanceMillis(15_000)
        assertEquals(emptyList(), events.restarts.toList())

        // Upstream Moblin rule: switching off the last enabled entry turns every path on again.
        client.setConnectionPriorities(
            ConnectionPriorities(
                enabled = true,
                priorities = listOf(
                    ConnectionPriority("WiFi", 1, enabled = false),
                    ConnectionPriority("Relay-1", 1, enabled = false, relayId = relay1),
                ),
            ),
        )
        executor.advanceMillis(500)
        assertEquals(listOf(relay1), events.restarts.toList())
    }

    companion object {
        private const val SERVER_HOST = "127.0.0.1"
        private const val SERVER_PORT = 5000
    }
}
