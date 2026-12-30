package io.github.mesmerize08.nexusirl.transport.srt.net

import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DatagramUdpLinkTest {
    private open class RecordingSocket : DatagramSocket() {
        val closes = CountDownLatch(1)

        override fun close() {
            super.close()
            closes.countDown()
        }
    }

    private class Failing(override val name: String = "wlan0") : BondingInterface {
        override val id = name
        override val type = InterfaceType.WIFI

        override fun bind(socket: DatagramSocket): Unit = throw SocketException("Machine is not on the network")
    }

    private fun reasonAndClose(socket: RecordingSocket, bondingInterface: BondingInterface? = null): String {
        val executor = SerialExecutor.create("udp-link-test")
        val reasons = LinkedBlockingQueue<String>()
        val link = DatagramUdpLinkFactory(DnsLookupStrategy.SYSTEM) { socket }.open("127.0.0.1", 9, bondingInterface, executor) {
            if (it is UdpLinkEvent.Failed) {
                reasons.add(it.reason)
            }
        }
        try {
            assertTrue(socket.closes.await(5, TimeUnit.SECONDS), "the failed socket stays open")
            return assertNotNull(reasons.poll(5, TimeUnit.SECONDS))
        } finally {
            link.close()
            executor.shutdown()
        }
    }

    @Test
    fun aFailedBindClosesTheSocket() {
        assertEquals("Machine is not on the network", reasonAndClose(RecordingSocket(), Failing()))
    }

    @Test
    fun aFailedConnectClosesTheSocketAndNamesTheCause() {
        val socket = object : RecordingSocket() {
            override fun connect(address: SocketAddress): Unit =
                throw SocketException("connect failed").apply { initCause(Exception("Network is unreachable")) }
        }
        assertEquals("Network is unreachable", reasonAndClose(socket))
    }

    @Test
    fun aFailedReceiveClosesTheSocketAndNamesTheCause() {
        val socket = object : RecordingSocket() {
            override fun receive(packet: DatagramPacket): Unit =
                throw SocketException("Pending connect failure").apply { initCause(SocketException("Network is unreachable")) }
        }
        assertEquals("Network is unreachable", reasonAndClose(socket))
    }
}
