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
    val descriptorWrites = mutableListOf<Triple<String, String, ByteArray>>()
    val writtenChunks = mutableListOf<ByteArray>()
    var inFlightOps = 0
    var maxConcurrentOps = 0
    var disconnectCalls = 0
    var closeCalls = 0
    var throwSecurityOnWrite = false
    var failMtu = false
    var failDescriptor = false
    val failSyncDescriptorFor = mutableSetOf<String>()
    var refuseWhileBusy = false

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
        if (failDescriptor || characteristicUuid in failSyncDescriptorFor) return false
        if (refuseWhileBusy && inFlightOps > 0) return false
        inFlightOps += 1
        maxConcurrentOps = maxOf(maxConcurrentOps, inFlightOps)
        ops += "writeDescriptor($characteristicUuid,$descriptorUuid)"
        descriptorWrites += Triple(characteristicUuid, descriptorUuid, value.copyOf())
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
        val notifications = mutableListOf<Pair<String, ByteArray>>()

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

        override fun onNotification(characteristicUuid: String, data: ByteArray) {
            events += "notification($characteristicUuid,${data.size})"
            notifications += characteristicUuid to data
        }

        override fun onDisconnected() {
            events += "disconnected"
        }
    }

    private fun fff4AndFff5Chars() = listOf(
        DjiGattCharacteristicInfo(DjiDevice.FFF4_UUID, supportsNotify = true, hasCccd = true),
        DjiGattCharacteristicInfo(DjiDevice.FFF5_UUID),
    )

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
            fff4AndFff5Chars(),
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

        scheduler.advanceMillis(AndroidDjiGattSession.RECONNECT_DELAY_MILLIS)
        assertEquals(2, openedGatts.size)

        // Second status 133: closes GATT #2 and schedules retry #2.
        gattCallbacks[1].onConnectionStateChange(AndroidDjiGattSession.GATT_ERROR_133, connected = false)
        assertEquals(1, openedGatts[1].closeCalls)
        scheduler.advanceMillis(AndroidDjiGattSession.RECONNECT_DELAY_MILLIS)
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
        cb1.onServicesDiscovered(
            AndroidDjiGattSession.GATT_SUCCESS,
            listOf(DjiGattCharacteristicInfo(DjiDevice.FFF4_UUID, supportsNotify = true, hasCccd = true)),
        )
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

    @Test
    fun lateDisconnectFromClosedGattDuringStatus133RetryDoesNotCancelRecovery() {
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
        // GATT #1 fails with status 133 -> closed and 500 ms retry scheduled.
        gattCallbacks[0].onConnectionStateChange(AndroidDjiGattSession.GATT_ERROR_133, connected = false)
        assertEquals(1, openedGatts[0].closeCalls)

        // Late disconnect callback from the closed GATT #1 arrives during the 500 ms retry window!
        scheduler.advanceMillis(100L)
        gattCallbacks[0].onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = false)
        assertEquals(listOf("connecting"), callbacks.events, "late callback from closed GATT must not abort retry")

        // Retry fires at 500 ms and connects cleanly on GATT #2.
        scheduler.advanceMillis(400L)
        assertEquals(2, openedGatts.size)
        gattCallbacks[1].onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        gattCallbacks[1].onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
        assertEquals(listOf("connecting", "connected"), callbacks.events)
    }

    @Test
    fun subscribesSeriallyToNotifyAndIndicateCharacteristicsSkipsOptionalFailureAndRequiresFff4() {
        val scheduler = TestScheduler()
        val gatt = FakeGattClient()
        val fff3 = "0000fff3-0000-1000-8000-00805f9b34fb"
        val fff2 = "0000fff2-0000-1000-8000-00805f9b34fb"
        val fff1 = "0000fff1-0000-1000-8000-00805f9b34fb"
        val fff0 = "0000fff0-0000-1000-8000-00805f9b34fb"
        val fff6 = "0000fff6-0000-1000-8000-00805f9b34fb"
        gatt.failSyncDescriptorFor += fff0

        lateinit var gattCallback: DjiGattClientCallback
        val callbacks = RecordingCallbacks()
        val logs = mutableListOf<String>()
        val session = AndroidDjiGattSession(
            address = "AA:BB:CC:DD:EE:FF",
            callbacks = callbacks,
            opener = { _, cb ->
                gattCallback = cb
                gatt
            },
            scheduler = scheduler,
            postMain = { it() },
            log = { logs += it },
        )

        session.connect()
        gattCallback.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        gattCallback.onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
        session.discoverServices()
        gattCallback.onServicesDiscovered(
            AndroidDjiGattSession.GATT_SUCCESS,
            listOf(
                DjiGattCharacteristicInfo(fff3, supportsIndicate = true, hasCccd = true),
                DjiGattCharacteristicInfo(fff2, supportsNotify = true, hasCccd = true),
                DjiGattCharacteristicInfo(fff1, supportsNotify = true, hasCccd = true),
                DjiGattCharacteristicInfo(fff0, supportsNotify = true, hasCccd = true),
                DjiGattCharacteristicInfo(fff6, supportsNotify = false, supportsIndicate = false, hasCccd = false),
                DjiGattCharacteristicInfo(DjiDevice.FFF4_UUID, supportsNotify = true, hasCccd = true),
                DjiGattCharacteristicInfo(DjiDevice.FFF5_UUID),
            ),
        )
        session.enableNotifications()

        // 1. FFF3 (indicate-only) runs first with ENABLE_INDICATION_VALUE (0x02, 0x00).
        assertEquals(1, gatt.descriptorWrites.size)
        assertEquals(fff3, gatt.descriptorWrites[0].first)
        assertContentEquals(AndroidDjiGattSession.ENABLE_INDICATION_VALUE, gatt.descriptorWrites[0].third)
        assertTrue("notificationsEnabled" !in callbacks.events, "only FFF4 decides readiness")

        gatt.inFlightOps -= 1
        gattCallback.onDescriptorWrite(fff3, DjiDevice.CCCD_UUID, AndroidDjiGattSession.GATT_SUCCESS)

        // 2. FFF2 (notify) runs second with ENABLE_NOTIFICATION_VALUE (0x01, 0x00), fails with status 5 -> logged and skipped.
        assertEquals(2, gatt.descriptorWrites.size)
        assertEquals(fff2, gatt.descriptorWrites[1].first)
        assertContentEquals(AndroidDjiGattSession.ENABLE_NOTIFICATION_VALUE, gatt.descriptorWrites[1].third)
        gatt.inFlightOps -= 1
        gattCallback.onDescriptorWrite(fff2, DjiDevice.CCCD_UUID, status = 5)
        assertTrue(logs.any { fff2 in it && "skipping" in it })

        // 3. FFF1 (notify) succeeds; FFF0 fails synchronously -> logged and skipped; FFF4 starts next!
        assertEquals(3, gatt.descriptorWrites.size)
        assertEquals(fff1, gatt.descriptorWrites[2].first)
        gatt.inFlightOps -= 1
        gattCallback.onDescriptorWrite(fff1, DjiDevice.CCCD_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        assertTrue(logs.any { fff0 in it && "skipping" in it })

        // 4. FFF4 (mandatory) now runs; completing it signals readiness.
        assertEquals(4, gatt.descriptorWrites.size)
        assertEquals(DjiDevice.FFF4_UUID, gatt.descriptorWrites[3].first)
        assertContentEquals(AndroidDjiGattSession.ENABLE_NOTIFICATION_VALUE, gatt.descriptorWrites[3].third)
        assertEquals(1, gatt.maxConcurrentOps, "subscriptions must be strictly serialized")
        gatt.inFlightOps -= 1
        gattCallback.onDescriptorWrite(DjiDevice.FFF4_UUID, DjiDevice.CCCD_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        assertTrue("notificationsEnabled" in callbacks.events)

        // 5. Notifications from BOTH FFF3 and FFF4 are accepted and tagged with their characteristic UUID.
        gattCallback.onCharacteristicChanged(fff3, byteArrayOf(1, 2))
        gattCallback.onCharacteristicChanged(DjiDevice.FFF4_UUID, byteArrayOf(3, 4))
        assertEquals(2, callbacks.notifications.size)
        assertEquals(fff3, callbacks.notifications[0].first)
        assertEquals(DjiDevice.FFF4_UUID, callbacks.notifications[1].first)

        // 6. Mandatory FFF4 CCCD failure closes the session.
        val gattFail = FakeGattClient()
        lateinit var failCb: DjiGattClientCallback
        val failEvents = RecordingCallbacks()
        val failSession = AndroidDjiGattSession("AA:BB:CC:DD:EE:FF", failEvents, { _, cb ->
            failCb = cb
            gattFail
        }, scheduler, { it() })
        failSession.connect()
        failCb.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
        failCb.onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
        failSession.discoverServices()
        failCb.onServicesDiscovered(AndroidDjiGattSession.GATT_SUCCESS, fff4AndFff5Chars())
        failSession.enableNotifications()
        gattFail.inFlightOps -= 1
        failCb.onDescriptorWrite(DjiDevice.FFF4_UUID, DjiDevice.CCCD_UUID, status = 5)
        assertEquals(1, gattFail.closeCalls)
        assertEquals("disconnected", failEvents.events.last())
        assertTrue("notificationsEnabled" !in failEvents.events)
    }

    /** Android refuses every GATT operation until the unanswered one is done, which only closing ends. */
    private fun runWithSilentCharacteristics(optional: List<String>, silent: Set<String>): Triple<List<FakeGattClient>, List<String>, Int> {
        val scheduler = TestScheduler()
        val gatts = mutableListOf<FakeGattClient>()
        val gattCallbacks = mutableListOf<DjiGattClientCallback>()
        val events = mutableListOf<String>()
        lateinit var session: AndroidDjiGattSession
        val callbacks = object : DjiBleCallbacks {
            override fun onConnecting() = Unit

            override fun onConnected() = session.discoverServices()

            override fun onServicesDiscovered() = session.enableNotifications()

            override fun onNotificationsEnabled() {
                events += "ready"
            }

            override fun onNotification(characteristicUuid: String, data: ByteArray) = Unit

            override fun onDisconnected() {
                events += "disconnected"
            }
        }
        session = AndroidDjiGattSession(
            address = "AA:BB:CC:DD:EE:FF",
            callbacks = callbacks,
            opener = { _, cb ->
                gattCallbacks += cb
                FakeGattClient().also {
                    it.refuseWhileBusy = true
                    gatts += it
                }
            },
            scheduler = scheduler,
            postMain = { it() },
        )
        session.connect()
        var opened = 0
        while (opened < gatts.size) {
            val gatt = gatts[opened]
            val callback = gattCallbacks[opened]
            opened += 1
            callback.onConnectionStateChange(AndroidDjiGattSession.GATT_SUCCESS, connected = true)
            callback.onMtuChanged(247, AndroidDjiGattSession.GATT_SUCCESS)
            callback.onServicesDiscovered(
                AndroidDjiGattSession.GATT_SUCCESS,
                optional.map { DjiGattCharacteristicInfo(it, supportsNotify = true, hasCccd = true) } + fff4AndFff5Chars(),
            )
            var answered = 0
            while (answered < gatt.descriptorWrites.size && gatt.descriptorWrites[answered].first !in silent) {
                gatt.inFlightOps -= 1
                callback.onDescriptorWrite(
                    gatt.descriptorWrites[answered++].first,
                    DjiDevice.CCCD_UUID,
                    AndroidDjiGattSession.GATT_SUCCESS,
                )
            }
            scheduler.advanceMillis(AndroidDjiGattSession.OP_TIMEOUT_MILLIS + AndroidDjiGattSession.RECONNECT_DELAY_MILLIS)
            // A late answer from the closed connection must not disturb the new one.
            callback.onDescriptorWrite(silent.first(), DjiDevice.CCCD_UUID, AndroidDjiGattSession.GATT_SUCCESS)
        }
        val closedBefore = gatts.sumOf { it.closeCalls }
        session.disconnect()
        return Triple(gatts, events, closedBefore)
    }

    @Test
    fun unansweredOptionalSubscriptionReconnectsWithoutItAndStillReachesFff4() {
        val fff1 = "0000fff1-0000-1000-8000-00805f9b34fb"
        val fff3 = "0000fff3-0000-1000-8000-00805f9b34fb"
        val (gatts, events, closed) = runWithSilentCharacteristics(listOf(fff1, fff3), silent = setOf(fff1))
        assertEquals(listOf("ready"), events)
        assertEquals(2, gatts.size)
        assertEquals(1, closed, "the busy connection is closed, the new one stays open")
        assertEquals(listOf(fff1), gatts[0].descriptorWrites.map { it.first })
        assertEquals(listOf(fff3, DjiDevice.FFF4_UUID), gatts[1].descriptorWrites.map { it.first })
    }

    @Test
    fun manyUnansweredOptionalSubscriptionsLeaveOnlyFff4() {
        val optional = listOf("0", "1", "2", "3").map { "0000fff$it-0000-1000-8000-00805f9b34fb" }
        val (gatts, events, _) = runWithSilentCharacteristics(optional, silent = optional.toSet())
        assertEquals(listOf("ready"), events)
        assertEquals(AndroidDjiGattSession.MAX_SILENT_SUBSCRIPTIONS + 1, gatts.size)
        assertEquals(listOf(DjiDevice.FFF4_UUID), gatts.last().descriptorWrites.map { it.first })
    }
}
