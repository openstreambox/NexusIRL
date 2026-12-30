package io.github.mesmerize08.nexusirl.transport.srt.srtla

import io.github.mesmerize08.nexusirl.core.clock.ManualSerialExecutor
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.transport.srt.SrtlaPacketType
import io.github.mesmerize08.nexusirl.transport.srt.createSrtlaPacket
import io.github.mesmerize08.nexusirl.transport.srt.getSrtControlPacketType
import io.github.mesmerize08.nexusirl.transport.srt.net.BondingInterface
import io.github.mesmerize08.nexusirl.transport.srt.net.InterfaceType
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLink
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkEvent
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkFactory
import io.github.mesmerize08.nexusirl.transport.srt.net.UdpLinkListener
import java.net.DatagramSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the SRT(LA) client does with a network that cannot be used. */
class FailingLinkTest {
    private class Network(override val name: String, override val type: InterfaceType) : BondingInterface {
        override val id = name

        override fun bind(socket: DatagramSocket) = Unit
    }

    /** Links of the networks in [broken] fail at once; the others reach an SRTLA receiver. */
    private class Links : UdpLinkFactory {
        val broken = HashSet<String?>()
        var silent = false
        val opens = ArrayList<String?>()
        val closes = HashMap<String?, Int>()
        val open = ArrayList<String?>()

        fun opens(network: String?) = opens.count { it == network }

        override fun open(
            host: String,
            port: Int,
            bondingInterface: BondingInterface?,
            executor: SerialExecutor,
            listener: UdpLinkListener,
        ): UdpLink {
            val network = bondingInterface?.id
            opens.add(network)
            // Opening again at once would never let the clock move on.
            check(opens.size < 1000) { "opened ${opens.size} links" }
            open.add(network)
            val link = object : UdpLink {
                var closed = false

                fun post(event: UdpLinkEvent) = executor.execute {
                    if (!closed) {
                        listener.onEvent(event)
                    }
                }

                override fun send(packet: ByteArray) {
                    if (silent) {
                        return
                    }
                    val answer = when (getSrtControlPacketType(packet)) {
                        // An unknown group first, then the group is made, then the path joins it.
                        SrtlaPacketType.REG2 ->
                            createSrtlaPacket(if (registered) SrtlaPacketType.REG3 else SrtlaPacketType.REG_NGP, 2)
                        SrtlaPacketType.REG1 -> {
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
                        open.remove(network)
                        closes.merge(network, 1, Int::plus)
                    }
                }
            }
            link.post(if (network in broken) UdpLinkEvent.Failed("Network is unreachable") else UdpLinkEvent.Ready)
            return link
        }

        private var registered = false
    }

    private class Events : SrtlaClientListener {
        var ready = 0
        val errors = ArrayList<String>()

        override fun onReady() {
            ready += 1
        }

        override fun onError(message: String) {
            errors.add(message)
        }

        override fun onPacketFromServer(packet: ByteArray) = Unit
    }

    private val executor = ManualSerialExecutor()
    private val links = Links()
    private val events = Events()
    private val wifi = Network("wlan0", InterfaceType.WIFI)
    private val cellular = Network("rmnet0", InterfaceType.CELLULAR)

    private fun client(passThrough: Boolean, vararg networks: BondingInterface) =
        SrtlaClient(events, passThrough, 7, false, links, executor, executor.clock).apply {
            setInterfaces(networks.toList())
            start("127.0.0.1", 5000, 6.0)
        }

    private fun run(millis: Long) {
        executor.advanceMillis(millis)
    }

    @Test
    fun aFailingLinkIsOpenedTwiceASecondAndTheTimeoutSaysWhy() {
        links.broken.add(null)
        client(passThrough = true)
        run(5_900)
        assertEquals(12, links.opens.size)
        assertEquals(emptyList(), links.open.toList())
        run(200)
        assertEquals(listOf("connect timer expired (Network is unreachable)"), events.errors.toList())
        val opens = links.opens.size
        run(10_000)
        assertEquals(opens, links.opens.size, "opened after the attempt ended")
    }

    @Test
    fun stopCancelsTheWaitingReopen() {
        links.broken.add(null)
        val client = client(passThrough = true)
        run(100)
        client.stop()
        run(10_000)
        assertEquals(1, links.opens.size)
        assertEquals(emptyList(), events.errors.toList())
    }

    @Test
    fun connectsWhenTheNetworkWorksAgain() {
        links.broken.add(null)
        client(passThrough = true)
        run(1_200)
        links.broken.clear()
        run(400)
        assertEquals(1, events.ready)
        run(10_000)
        assertEquals(1, links.open.size)
        assertEquals(emptyList(), events.errors.toList())
    }

    @Test
    fun aNetworkChangeDuringTheWaitOpensNoSecondLink() {
        links.broken.add("wlan0")
        val client = client(passThrough = false, wifi)
        run(100)
        client.setInterfaces(listOf(Network("wlan0", InterfaceType.WIFI), cellular))
        links.broken.clear()
        run(2_000)
        assertEquals(listOf<String?>("rmnet0", "wlan0"), links.open.sortedBy { it })
        assertEquals(2, links.opens("wlan0"))
        // A network that is gone is not opened again.
        links.broken.add("wlan0")
        client.setInterfaces(listOf(cellular))
        run(5_000)
        assertEquals(listOf<String?>("rmnet0"), links.open.toList())
        assertEquals(2, links.opens("wlan0"))
    }

    @Test
    fun aNetworkThatGoesAwayDuringTheWaitIsNotOpenedAgain() {
        links.broken.add("wlan0")
        val client = client(passThrough = false, wifi, cellular)
        run(100)
        assertEquals(1, links.opens("wlan0"))
        client.setInterfaces(listOf(cellular))
        // The second attempt was due at 500 ms.
        run(5_000)
        assertEquals(1, links.opens("wlan0"))
        assertEquals(listOf<String?>("rmnet0"), links.open.toList())
        assertEquals(1, links.opens("rmnet0"))
        assertEquals(null, links.closes["rmnet0"])
        assertEquals(1, events.ready)
        assertEquals(emptyList(), events.errors.toList())
    }

    @Test
    fun aFailingNetworkLeavesTheWorkingOneAlone() {
        links.broken.add("wlan0")
        client(passThrough = false, wifi, cellular).also { client ->
            run(20_000)
            assertEquals(1, events.ready)
            assertEquals(emptyList(), events.errors.toList())
            assertEquals(1, links.opens("rmnet0"))
            assertEquals(null, links.closes["rmnet0"])
            assertTrue(links.opens("wlan0") in 38..41, "${links.opens("wlan0")} opens")
            // It joins the group as soon as it works.
            links.broken.clear()
            run(1_000)
            assertEquals(listOf("Cellular", "WiFi"), client.connectionStatistics().map { it.name })
        }
    }

    @Test
    fun theTimeoutNamesTheNetworkThatFailed() {
        links.broken.add("wlan0")
        client(passThrough = false, wifi)
        run(6_100)
        assertEquals(listOf("connect timer expired (WiFi: Network is unreachable)"), events.errors.toList())
    }

    @Test
    fun aServerThatDoesNotAnswerIsNotBlamedOnAnOldFailure() {
        links.broken.add("wlan0")
        links.silent = true
        client(passThrough = false, wifi)
        run(1_200)
        links.broken.clear()
        run(5_000)
        assertEquals(listOf("connect timer expired"), events.errors.toList())
    }
}
