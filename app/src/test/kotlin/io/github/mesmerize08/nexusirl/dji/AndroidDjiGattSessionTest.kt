package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class TestScheduler(override val clock: FakeHostClock = FakeHostClock()) : DjiScheduler {
    private class Entry(val deadline: Long, val seq: Long, val action: () -> Unit, var cancelled: Boolean = false)

    private val entries = mutableListOf<Entry>()
    private var seq = 0L

    override fun schedule(delayMillis: Long, action: () -> Unit): DjiTimerHandle {
        val entry = Entry(clock.nanoTime() + delayMillis * 1_000_000L, seq++, action)
        entries += entry
        return DjiTimerHandle { entry.cancelled = true }
    }

    fun advanceMillis(millis: Long) {
        val target = clock.nanoTime() + millis * 1_000_000L
        while (true) {
            val next = entries
                .filter { !it.cancelled && it.deadline <= target }
                .minWithOrNull(compareBy<Entry> { it.deadline }.thenBy { it.seq })
                ?: break
            next.cancelled = true
            clock.nanos = next.deadline
            next.action()
        }
        clock.nanos = target
    }
}

private class FakeGattClient : DjiGattClient {
    val ops = mutableListOf<String>()
    val writtenChunks = mutableListOf<ByteArray>()
    var inFlightOps = 0
    var maxConcurrentOps = 0
    var disconnectCalls = 0
    var closeCalls = 0
    var throwSecurityOnWrite = false
    var failMtu = false
    var failDescriptor = false

    override fun requestMtu(mtu: Int): Boolean {
        ops += "requestMtu($mtu)"
        return !failMtu
    }

    override fun discoverServices(): Boolean {
        ops += "discoverServices"
        return true
    }

    override fun setCharacteristicNotification(uuid: String, enable: Boolean): Boolean {
        ops += "setNotify($uuid,$enable)"
        return true
    }

    override fun writeDescriptor(characteristicUuid: String, descriptorUuid: String, value: ByteArray): Boolean {
        if (failDescriptor) return false
        inFlightOps += 1
        maxConcurrentOps = maxOf(maxConcurrentOps, inFlightOps)
        ops += "writeDescriptor($characteristicUuid,$descriptorUuid)"
        return true
    }

    override fun writeCharacteristicNoResponse(uuid: String, value: ByteArray): Boolean {
        if (throwSecurityOnWrite) {
            throw SecurityException("BLUETOOTH_CONNECT revoked")
        }
        inFlightOps += 1
        maxConcurrentOps = maxOf(maxConcurrentOps, inFlightOps)
        ops += "writeNoResp($uuid,${value.size})"
        writtenChunks += value.copyOf()
        return true
    }

    override fun disconnect() {
        disconnectCalls += 1
        ops += "disconnect"
    }

    override fun close() {
        closeCalls += 1
        ops += "close"
    }
}

class AndroidDjiGattSessionTest {
    private class RecordingCallbacks : DjiBleCallbacks {
        val events = mutableListOf<String>()
        val notifications = mutableListOf<ByteArray>()

        override fun onConnecting() {
            events += "connecting"
        }

        override fun onConnected() {
            events += "connected"
        }

        override fun onServicesDiscovered() {
            events += "servicesDiscovered"
        }

        override fun onNotificationsEnabled() {
            events += "notificationsEnabled"
        }

        override fun onNotification(data: ByteArray) {
            events += "notification(${data.size})"
            notifications += data
        }

        override fun onDisconnected() {
            events += "disconnected"
        }
    }

    @Test
    fun enforcesStrictSingleGattOpOrderRequestsMtuBeforeServicesAndChunksSmallMtu() {
        val scheduler = TestScheduler()
        val gatt = FakeGattClient()
        lateinit var gattCallback: DjiGattClientCallback
        val callbacks = RecordingCallbacks()
        val session = AndroidDjiGattSession(
            address = "AA:BB:CC:DD:EE:FF",
            callbacks = callbacks,
            opener = { _, cb ->
                gattCallback = cb
                gatt
            },
            scheduler = scheduler,
            postMain = { it() },
        )

        session.connect()
        assertEquals(listOf("connecting"), callbacks.events)

        gattCallback.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        assertEquals(listOf("requestMtu(517)"), gatt.ops)
        assertEquals(listOf("connecting"), callbacks.events, "must wait for MTU before onConnected")

        // Camera only grants a small MTU of 23 (20-byte payload chunks).
        gattCallback.onMtuChanged(23, AndroidDjiGattSession.GATT_SUCCESS)
        assertEquals(listOf("connecting", "connected"), callbacks.events)

        session.discoverServices()
        gattCallback.onServicesDiscovered(
            AndroidDjiGattSession.GATT_SUCCESS,
            setOf(DjiDevice.FFF4_UUID, DjiDevice.FFF5_UUID),
        )
        assertEquals(listOf("connecting", "connected", "servicesDiscovered"), callbacks.events)

        // Queue notification setup and a 45-byte write right after: write must wait for CCCD callback!
        session.enableNotifications()
        val payload = ByteArray(45) { it.toByte() }
        session.write(payload)
        assertEquals(1, gatt.inFlightOps)
        assertEquals(0, gatt.writtenChunks.size, "writes must wait behind CCCD descriptor write")

        gatt.inFlightOps -= 1
        gattCallback.onDescriptorWrite(DjiDevice.FFF4_UUID, DjiDevice.CCCD_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        assertTrue("notificationsEnabled" in callbacks.events)
        assertEquals(1, gatt.writtenChunks.size, "first 20-byte chunk starts only after CCCD completes")
        assertEquals(20, gatt.writtenChunks[0].size)

        gatt.inFlightOps -= 1
        gattCallback.onCharacteristicWrite(DjiDevice.FFF5_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        assertEquals(2, gatt.writtenChunks.size)
        assertEquals(20, gatt.writtenChunks[1].size)

        gatt.inFlightOps -= 1
        gattCallback.onCharacteristicWrite(DjiDevice.FFF5_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        assertEquals(3, gatt.writtenChunks.size)
        assertEquals(5, gatt.writtenChunks[2].size)

        assertEquals(1, gatt.maxConcurrentOps, "at most one GATT operation in flight at any time")
        assertContentEquals(payload, gatt.writtenChunks[0] + gatt.writtenChunks[1] + gatt.writtenChunks[2])

        session.disconnect()
        assertEquals(1, gatt.closeCalls)
    }

    @Test
    fun retriesStatus133ClosingOldGattBeforeRetryAndClosesOnExhaustion() {
        val scheduler = TestScheduler()
        val openedGatts = mutableListOf<FakeGattClient>()
        val gattCallbacks = mutableListOf<DjiGattClientCallback>()
        val callbacks = RecordingCallbacks()
        val session = AndroidDjiGattSession(
            address = "AA:BB:CC:DD:EE:FF",
            callbacks = callbacks,
            opener = { _, cb ->
                val client = FakeGattClient()
                openedGatts += client
                gattCallbacks += cb
                client
            },
            scheduler = scheduler,
            postMain = { it() },
        )

        session.connect()
        assertEquals(1, openedGatts.size)

        // First status 133: closes GATT #1 and schedules retry after 500 ms.
        gattCallbacks[0].onConnectionStateChange(AndroidDjiGattSession.GATT_ERROR_133, connected = false)
        assertEquals(1, openedGatts[0].closeCalls)
        assertEquals(listOf("connecting"), callbacks.events)

        scheduler.advanceMillis(AndroidDjiGattSession.STATUS_133_RETRY_DELAY_MILLIS)
        assertEquals(2, openedGatts.size)

        // Second status 133: closes GATT #2 and schedules retry #2.
        gattCallbacks[1].onConnectionStateChange(AndroidDjiGattSession.GATT_ERROR_133, connected = false)
        assertEquals(1, openedGatts[1].closeCalls)
        scheduler.advanceMillis(AndroidDjiGattSession.STATUS_133_RETRY_DELAY_MILLIS)
        assertEquals(3, openedGatts.size)

        // Third status 133: retries exhausted -> closes GATT #3 and notifies disconnect.
        gattCallbacks[2].onConnectionStateChange(AndroidDjiGattSession.GATT_ERROR_133, connected = false)
        assertEquals(1, openedGatts[2].closeCalls)
        assertEquals(listOf("connecting", "disconnected"), callbacks.events)
    }

    @Test
    fun closesOnEveryFailurePathAndDeliversNoCallbackAfterClose() {
        // 1. Missing FFF4/FFF5 closes GATT and drops late callbacks.
        val scheduler = TestScheduler()
        val gatt1 = FakeGattClient()
        lateinit var cb1: DjiGattClientCallback
        val callbacks1 = RecordingCallbacks()
        val session1 = AndroidDjiGattSession("AA:BB:CC:DD:EE:FF", callbacks1, { _, cb ->
            cb1 = cb
            gatt1
        }, scheduler, { it() })
        session1.connect()
        cb1.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        cb1.onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
        session1.discoverServices()
        cb1.onServicesDiscovered(AndroidDjiGattSession.GATT_SUCCESS, setOf(DjiDevice.FFF4_UUID))
        session1.enableNotifications()
        assertEquals(1, gatt1.closeCalls)
        val eventsAtClose = callbacks1.events.toList()
        assertTrue("disconnected" in eventsAtClose)

        // Late binder callbacks after close must be completely ignored.
        cb1.onCharacteristicChanged(DjiDevice.FFF4_UUID, byteArrayOf(1, 2, 3))
        cb1.onConnectionStateChange(0, connected = false)
        cb1.onMtuChanged(100, 0)
        cb1.onDescriptorWrite(DjiDevice.FFF4_UUID, DjiDevice.CCCD_UUID, 0)
        assertEquals(eventsAtClose, callbacks1.events)
        assertEquals(1, gatt1.closeCalls)

        // 2. SecurityException mid-session closes GATT cleanly.
        val gatt2 = FakeGattClient().apply { throwSecurityOnWrite = true }
        lateinit var cb2: DjiGattClientCallback
        val callbacks2 = RecordingCallbacks()
        val session2 = AndroidDjiGattSession("AA:BB:CC:DD:EE:FF", callbacks2, { _, cb ->
            cb2 = cb
            gatt2
        }, scheduler, { it() })
        session2.connect()
        cb2.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        cb2.onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
        session2.write(byteArrayOf(1, 2, 3))
        assertEquals(1, gatt2.closeCalls)
        assertEquals("disconnected", callbacks2.events.last())

        // 3. Bluetooth turned off mid-session closes GATT cleanly and suppresses late callbacks.
        val gatt3 = FakeGattClient()
        lateinit var cb3: DjiGattClientCallback
        val callbacks3 = RecordingCallbacks()
        val session3 = AndroidDjiGattSession("AA:BB:CC:DD:EE:FF", callbacks3, { _, cb ->
            cb3 = cb
            gatt3
        }, scheduler, { it() })
        session3.connect()
        cb3.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        session3.onBluetoothTurnedOff()
        assertEquals(1, gatt3.closeCalls)
        assertEquals("disconnected", callbacks3.events.last())
        cb3.onMtuChanged(247, 0)
        assertEquals(listOf("connecting", "disconnected"), callbacks3.events)
    }
}
