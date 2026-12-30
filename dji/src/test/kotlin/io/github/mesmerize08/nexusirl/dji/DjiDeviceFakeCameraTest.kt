package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceImageStabilization
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceResolution
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceVideoCodec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deterministic fake-clock scheduler for DJI unit tests (no sleeps). */
internal class FakeDjiScheduler(override val clock: FakeHostClock = FakeHostClock()) : DjiScheduler {
    private class Entry(val deadlineNanos: Long, val seq: Long, val action: () -> Unit, var cancelled: Boolean = false)

    private val entries = mutableListOf<Entry>()
    private var nextSeq = 0L

    val pendingCount: Int get() = entries.count { !it.cancelled }

    override fun schedule(delayMillis: Long, action: () -> Unit): DjiTimerHandle {
        val entry = Entry(clock.nanoTime() + delayMillis * 1_000_000L, nextSeq++, action)
        entries += entry
        return DjiTimerHandle { entry.cancelled = true }
    }

    fun advanceMillis(millis: Long) {
        val target = clock.nanoTime() + millis * 1_000_000L
        while (true) {
            val next = entries
                .filter { !it.cancelled && it.deadlineNanos <= target }
                .minWithOrNull(compareBy<Entry> { it.deadlineNanos }.thenBy { it.seq })
                ?: break
            next.cancelled = true
            clock.nanos = next.deadlineNanos
            next.action()
        }
        clock.nanos = target
    }
}

/**
 * Fake DJI camera answering the BLE DUML protocol in memory, with knobs to simulate:
 * unpaired cameras, Wi-Fi rejection, silent cameras, small MTU fragmentation, and disconnects.
 */
internal class FakeDjiCamera(
    var alreadyPaired: Boolean = true,
    var wifiSucceeds: Boolean = true,
    var silent: Boolean = false,
    var silentOnStop: Boolean = false,
    var mtu: Int = 247,
    var autoConnect: Boolean = true,
) {
    val receivedMessages = mutableListOf<DjiMessage>()
    var connectCount = 0
    var disconnectCount = 0
    private var activeCallbacks: DjiBleCallbacks? = null
    private var activeConnection: FakeConnection? = null
    private val inboundAssembler = DjiFrameAssembler()

    val transport = DjiBleTransport { _, callbacks ->
        inboundAssembler.reset()
        FakeConnection(callbacks)
    }

    fun emitConnecting() = activeCallbacks?.onConnecting()

    fun emitConnected() = activeCallbacks?.onConnected()

    fun emitDisconnect() {
        val cb = activeCallbacks
        activeCallbacks = null
        activeConnection = null
        cb?.onDisconnected()
    }

    fun emitRawNotification(bytes: ByteArray, characteristicUuid: String = DjiDevice.FFF4_UUID) {
        activeCallbacks?.onNotification(characteristicUuid, bytes)
    }

    fun emitNotification(message: DjiMessage, characteristicUuid: String = DjiDevice.FFF4_UUID) {
        val bytes = message.encode()
        val chunkSize = (mtu - 3).coerceAtLeast(20)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + chunkSize, bytes.size)
            activeCallbacks?.onNotification(characteristicUuid, bytes.copyOfRange(offset, end))
            offset = end
        }
    }

    fun confirmPairingOnCamera() {
        emitNotification(
            DjiMessage(
                target = DjiDevice.PAIR_TARGET,
                id = DjiDevice.PAIR_TRANSACTION_ID,
                type = DjiDevice.PAIR_TYPE,
                payload = byteArrayOf(0x00, 0x01),
            ),
        )
    }

    fun sendBatteryStatus(percent: Int) {
        val payload = ByteArray(21).also { it[20] = (percent and 0xFF).toByte() }
        emitNotification(DjiMessage(target = 0x0102, id = 0x1111, type = DjiDevice.STATUS_TYPE, payload = payload))
    }

    private inner class FakeConnection(private val callbacks: DjiBleCallbacks) : DjiBleConnection {
        var disconnected = false

        override fun connect() {
            if (disconnected) return
            connectCount += 1
            activeCallbacks = callbacks
            activeConnection = this
            if (autoConnect) {
                callbacks.onConnecting()
                callbacks.onConnected()
            }
        }

        override fun discoverServices() {
            if (!disconnected && autoConnect) {
                callbacks.onServicesDiscovered()
            }
        }

        override fun enableNotifications() {
            if (!disconnected && autoConnect) {
                callbacks.onNotificationsEnabled()
            }
        }

        override fun write(data: ByteArray) {
            if (disconnected) return
            // Simulate small-MTU chunking on the wire.
            val chunkSize = (mtu - 3).coerceAtLeast(20)
            var offset = 0
            while (offset < data.size) {
                val end = minOf(offset + chunkSize, data.size)
                val messages = inboundAssembler.feed(data.copyOfRange(offset, end))
                for (msg in messages) {
                    handleCommand(msg)
                }
                offset = end
            }
        }

        override fun disconnect() {
            if (!disconnected) {
                disconnected = true
                disconnectCount += 1
                if (activeConnection === this) {
                    activeConnection = null
                    activeCallbacks = null
                }
            }
        }

        private fun handleCommand(msg: DjiMessage) {
            receivedMessages += msg
            if (silent) return
            when (msg.id) {
                DjiDevice.PAIR_TRANSACTION_ID -> {
                    val reply = if (alreadyPaired) byteArrayOf(0x00, 0x01) else byteArrayOf(0x00, 0x00)
                    emitNotification(DjiMessage(msg.target, msg.id, msg.type, reply))
                }
                DjiDevice.STOP_STREAMING_TRANSACTION_ID -> {
                    if (msg.payload.contentEquals(DjiConfirmStartStreamingMessagePayload.PAYLOAD)) {
                        return
                    }
                    if (!silentOnStop) {
                        emitNotification(DjiMessage(msg.target, msg.id, msg.type, byteArrayOf(0x00)))
                    }
                }
                DjiDevice.PREPARING_TO_LIVESTREAM_TRANSACTION_ID -> {
                    emitNotification(DjiMessage(msg.target, msg.id, msg.type, byteArrayOf(0x00)))
                }
                DjiDevice.SETUP_WIFI_TRANSACTION_ID -> {
                    val reply = if (wifiSucceeds) byteArrayOf(0x00, 0x00) else byteArrayOf(0x00, 0x01)
                    emitNotification(DjiMessage(msg.target, msg.id, msg.type, reply))
                }
                DjiDevice.CONFIGURE_TRANSACTION_ID -> {
                    emitNotification(DjiMessage(msg.target, msg.id, msg.type, byteArrayOf(0x00)))
                }
                DjiDevice.START_STREAMING_TRANSACTION_ID -> {
                    emitNotification(DjiMessage(msg.target, msg.id, msg.type, byteArrayOf(0x00)))
                }
            }
        }
    }
}

class DjiDeviceFakeCameraTest {
    private fun baseConfig(
        model: SettingsDjiDeviceModel = SettingsDjiDeviceModel.OSMO_ACTION_4,
        stabilization: SettingsDjiDeviceImageStabilization = SettingsDjiDeviceImageStabilization.ROCK_STEADY_PLUS,
        codec: SettingsDjiDeviceVideoCodec = SettingsDjiDeviceVideoCodec.H265_HEVC,
        fps: Int = 30,
    ) = DjiStartConfig(
        wifiSsid = "PhoneHotspot",
        wifiPassword = "wifi-password-123",
        rtmpUrl = "rtmp://192.168.43.1:1935/live/secret-key",
        resolution = SettingsDjiDeviceResolution.R1080P,
        fps = fps,
        bitrate = 6_000_000L,
        videoCodec = codec,
        imageStabilization = stabilization,
        address = "AA:BB:CC:DD:EE:FF",
        model = model,
    )

    @Test
    fun fullStartToStreamingForEveryModelBranch() {
        for (model in SettingsDjiDeviceModel.entries) {
            val scheduler = FakeDjiScheduler()
            val camera = FakeDjiCamera()
            val states = mutableListOf<DjiDeviceState>()
            val logs = mutableListOf<String>()
            val device = DjiDevice(camera.transport, scheduler, logs::add).apply {
                delegate = object : DjiDeviceDelegate {
                    override fun onStateChanged(device: DjiDevice, state: DjiDeviceState) {
                        states += state
                    }
                }
            }
            device.startLiveStream(baseConfig(model = model, fps = 25, codec = SettingsDjiDeviceVideoCodec.H264_AVC))
            assertEquals(DjiDeviceState.STREAMING, device.state, "model $model")
            assertEquals(0, scheduler.pendingCount, "start timer stopped on streaming for $model")

            val configureMsg = camera.receivedMessages.firstOrNull { it.id == DjiDevice.CONFIGURE_TRANSACTION_ID }
            when (model) {
                SettingsDjiDeviceModel.OSMO_ACTION_4, SettingsDjiDeviceModel.OSMO_ACTION_6 -> {
                    assertContentEquals(byteArrayOf(0x01, 0x01, 0x08, 0x00, 0x01, 0x03), configureMsg?.payload)
                }
                SettingsDjiDeviceModel.OSMO_ACTION_5_PRO, SettingsDjiDeviceModel.OSMO_360 -> {
                    assertContentEquals(byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, 0x03), configureMsg?.payload)
                }
                else -> assertNull(configureMsg, "no configure message for $model")
            }

            val startMsg = camera.receivedMessages.single { it.id == DjiDevice.START_STREAMING_TRANSACTION_ID }
            when (model) {
                SettingsDjiDeviceModel.OSMO_ACTION_6 -> {
                    assertEquals(0x01, startMsg.payload[0].toInt() and 0xFF)
                    assertContentEquals(DjiStartStreamingMessagePayload2.OSMO_ACTION_6_MIDDLE, startMsg.payload.copyOfRange(6, 8))
                }
                SettingsDjiDeviceModel.OSMO_POCKET_4, SettingsDjiDeviceModel.OSMO_POCKET_4_PRO -> {
                    assertEquals(0x01, startMsg.payload[0].toInt() and 0xFF)
                    assertContentEquals(DjiStartStreamingMessagePayload2.OSMO_POCKET_4_MIDDLE, startMsg.payload.copyOfRange(6, 8))
                }
                else -> assertEquals(0x00, startMsg.payload[0].toInt() and 0xFF)
            }

            val confirmCount = camera.receivedMessages.count {
                it.id == DjiDevice.STOP_STREAMING_TRANSACTION_ID &&
                    it.payload.contentEquals(DjiConfirmStartStreamingMessagePayload.PAYLOAD)
            }
            assertEquals(if (model.hasNewProtocol()) 1 else 0, confirmCount, "confirm message for $model")

            camera.sendBatteryStatus(84)
            assertEquals(84, device.batteryPercentage)

            // No secret leaked into logs.
            val combinedLogs = logs.joinToString("\n")
            assertFalse("wifi-password-123" in combinedLogs)
            assertFalse("secret-key" in combinedLogs)
        }
    }

    @Test
    fun wifiRefusedResetsAndTransitionsToWifiSetupFailed() {
        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera(wifiSucceeds = false)
        val states = mutableListOf<DjiDeviceState>()
        val device = DjiDevice(camera.transport, scheduler).apply {
            delegate = object : DjiDeviceDelegate {
                override fun onStateChanged(device: DjiDevice, state: DjiDeviceState) {
                    states += state
                }
            }
        }
        device.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.WIFI_SETUP_FAILED, device.state)
        assertEquals(1, camera.disconnectCount)
        assertEquals(0, scheduler.pendingCount)
        assertTrue(DjiDeviceState.SETTING_UP_WIFI in states)
    }

    @Test
    fun unpairedCameraWaitsInPairingUntilConfirmedThenStreams() {
        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera(alreadyPaired = false)
        val device = DjiDevice(camera.transport, scheduler)

        device.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.PAIRING, device.state)

        camera.confirmPairingOnCamera()
        assertEquals(DjiDeviceState.STREAMING, device.state)
    }

    @Test
    fun silentCameraTimesOutAfter60Seconds() {
        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera(silent = true)
        val device = DjiDevice(camera.transport, scheduler)

        device.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.CHECKING_IF_PAIRED, device.state)

        scheduler.advanceMillis(59_999L)
        assertEquals(DjiDeviceState.CHECKING_IF_PAIRED, device.state)

        scheduler.advanceMillis(1L)
        assertEquals(DjiDeviceState.IDLE, device.state)
        assertEquals(1, camera.disconnectCount)
    }

    @Test
    fun disconnectInEveryStateResetsCleanly() {
        val targetStates = listOf(
            DjiDeviceState.DISCOVERING,
            DjiDeviceState.CONNECTING,
            DjiDeviceState.CHECKING_IF_PAIRED,
            DjiDeviceState.PAIRING,
            DjiDeviceState.CLEANING_UP,
            DjiDeviceState.PREPARING_STREAM,
            DjiDeviceState.SETTING_UP_WIFI,
            DjiDeviceState.CONFIGURING,
            DjiDeviceState.STARTING_STREAM,
            DjiDeviceState.STREAMING,
            DjiDeviceState.STOPPING_STREAM,
        )
        for (target in targetStates) {
            val scheduler = FakeDjiScheduler()
            val camera = FakeDjiCamera(autoConnect = false, silent = true)
            val device = DjiDevice(camera.transport, scheduler)
            device.startLiveStream(baseConfig(model = SettingsDjiDeviceModel.OSMO_ACTION_4))

            if (target != DjiDeviceState.DISCOVERING) {
                camera.emitConnecting()
            }
            if (target != DjiDeviceState.DISCOVERING && target != DjiDeviceState.CONNECTING) {
                camera.emitConnected()
                // Manually drive services & notifications since autoConnect = false.
                camera.autoConnect = true
                camera.emitConnected()
            }
            if (target == DjiDeviceState.PAIRING) {
                camera.emitNotification(
                    DjiMessage(DjiDevice.PAIR_TARGET, DjiDevice.PAIR_TRANSACTION_ID, DjiDevice.PAIR_TYPE, byteArrayOf(0, 0)),
                )
            }
            if (target in listOf(
                    DjiDeviceState.CLEANING_UP,
                    DjiDeviceState.PREPARING_STREAM,
                    DjiDeviceState.SETTING_UP_WIFI,
                    DjiDeviceState.CONFIGURING,
                    DjiDeviceState.STARTING_STREAM,
                    DjiDeviceState.STREAMING,
                    DjiDeviceState.STOPPING_STREAM,
                )
            ) {
                camera.emitNotification(
                    DjiMessage(DjiDevice.PAIR_TARGET, DjiDevice.PAIR_TRANSACTION_ID, DjiDevice.PAIR_TYPE, byteArrayOf(0, 1)),
                )
            }
            if (target in listOf(
                    DjiDeviceState.PREPARING_STREAM,
                    DjiDeviceState.SETTING_UP_WIFI,
                    DjiDeviceState.CONFIGURING,
                    DjiDeviceState.STARTING_STREAM,
                    DjiDeviceState.STREAMING,
                    DjiDeviceState.STOPPING_STREAM,
                )
            ) {
                camera.emitNotification(
                    DjiMessage(
                        DjiDevice.STOP_STREAMING_TARGET,
                        DjiDevice.STOP_STREAMING_TRANSACTION_ID,
                        DjiDevice.STOP_STREAMING_TYPE,
                        byteArrayOf(0),
                    ),
                )
            }
            if (target in listOf(
                    DjiDeviceState.SETTING_UP_WIFI,
                    DjiDeviceState.CONFIGURING,
                    DjiDeviceState.STARTING_STREAM,
                    DjiDeviceState.STREAMING,
                    DjiDeviceState.STOPPING_STREAM,
                )
            ) {
                camera.emitNotification(
                    DjiMessage(
                        DjiDevice.PREPARING_TO_LIVESTREAM_TARGET,
                        DjiDevice.PREPARING_TO_LIVESTREAM_TRANSACTION_ID,
                        DjiDevice.PREPARING_TO_LIVESTREAM_TYPE,
                        byteArrayOf(0),
                    ),
                )
            }
            if (target in listOf(
                    DjiDeviceState.CONFIGURING,
                    DjiDeviceState.STARTING_STREAM,
                    DjiDeviceState.STREAMING,
                    DjiDeviceState.STOPPING_STREAM,
                )
            ) {
                camera.emitNotification(
                    DjiMessage(
                        DjiDevice.SETUP_WIFI_TARGET,
                        DjiDevice.SETUP_WIFI_TRANSACTION_ID,
                        DjiDevice.SETUP_WIFI_TYPE,
                        byteArrayOf(0, 0),
                    ),
                )
            }
            if (target in listOf(DjiDeviceState.STARTING_STREAM, DjiDeviceState.STREAMING, DjiDeviceState.STOPPING_STREAM)) {
                camera.emitNotification(
                    DjiMessage(
                        DjiDevice.CONFIGURE_TARGET,
                        DjiDevice.CONFIGURE_TRANSACTION_ID,
                        DjiDevice.CONFIGURE_TYPE,
                        byteArrayOf(0),
                    ),
                )
            }
            if (target in listOf(DjiDeviceState.STREAMING, DjiDeviceState.STOPPING_STREAM)) {
                camera.emitNotification(
                    DjiMessage(
                        DjiDevice.START_STREAMING_TARGET,
                        DjiDevice.START_STREAMING_TRANSACTION_ID,
                        DjiDevice.START_STREAMING_TYPE,
                        byteArrayOf(0),
                    ),
                )
                camera.sendBatteryStatus(55)
            }
            if (target == DjiDeviceState.STOPPING_STREAM) {
                device.stopLiveStream()
            }

            assertEquals(target, device.state, "failed to reach $target")
            camera.emitDisconnect()
            assertEquals(DjiDeviceState.IDLE, device.state, "disconnect from $target")
            assertNull(device.batteryPercentage)
            assertEquals(0, scheduler.pendingCount, "timers cancelled after disconnect from $target")
        }
    }

    @Test
    fun stopDuringStartAndStartDuringStop() {
        // 1. Stop during early connecting resets immediately.
        val scheduler1 = FakeDjiScheduler()
        val camera1 = FakeDjiCamera(autoConnect = false)
        val device1 = DjiDevice(camera1.transport, scheduler1)
        device1.startLiveStream(baseConfig())
        camera1.emitConnecting()
        assertEquals(DjiDeviceState.CONNECTING, device1.state)
        device1.stopLiveStream()
        assertEquals(DjiDeviceState.IDLE, device1.state)
        assertEquals(1, camera1.disconnectCount)

        // 2. Stop during active protocol sends stop command and resets after 10 s if camera is silent.
        val scheduler2 = FakeDjiScheduler()
        val camera2 = FakeDjiCamera(silent = true)
        val device2 = DjiDevice(camera2.transport, scheduler2)
        device2.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.CHECKING_IF_PAIRED, device2.state)
        device2.stopLiveStream()
        assertEquals(DjiDeviceState.STOPPING_STREAM, device2.state)
        scheduler2.advanceMillis(9_999L)
        assertEquals(DjiDeviceState.STOPPING_STREAM, device2.state)
        scheduler2.advanceMillis(1L)
        assertEquals(DjiDeviceState.IDLE, device2.state)

        // 3. Start during stop cancels stop timer, closes old connection, and completes new start.
        val scheduler3 = FakeDjiScheduler()
        val camera3 = FakeDjiCamera()
        val device3 = DjiDevice(camera3.transport, scheduler3)
        device3.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.STREAMING, device3.state)
        camera3.silentOnStop = true
        device3.stopLiveStream()
        assertEquals(DjiDeviceState.STOPPING_STREAM, device3.state)
        camera3.silentOnStop = false
        device3.startLiveStream(baseConfig())
        assertEquals(DjiDeviceState.STREAMING, device3.state)
        assertEquals(2, camera3.connectCount)
        assertEquals(1, camera3.disconnectCount)
        // Advancing past the old 10 s stop timer does NOT reset the new streaming session.
        scheduler3.advanceMillis(15_000L)
        assertEquals(DjiDeviceState.STREAMING, device3.state)
    }

    @Test
    fun lateOrCorruptFramesAndSmallMtu() {
        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera(mtu = 23, silent = true)
        val device = DjiDevice(camera.transport, scheduler)

        device.startLiveStream(baseConfig(model = SettingsDjiDeviceModel.OSMO_ACTION_6))
        assertEquals(DjiDeviceState.CHECKING_IF_PAIRED, device.state)

        // Corrupt frame and wrong transaction ID are ignored.
        camera.emitRawNotification(byteArrayOf(0x55, 0x0E, 0x04, 0x00, 0x01, 0x02))
        camera.emitNotification(DjiMessage(DjiDevice.PAIR_TARGET, 0x9999, DjiDevice.PAIR_TYPE, byteArrayOf(0x00, 0x01)))
        assertEquals(DjiDeviceState.CHECKING_IF_PAIRED, device.state)

        // Now turn camera responses on and complete the entire OA6 169-byte JSON start over 23-byte MTU.
        camera.silent = false
        camera.emitNotification(
            DjiMessage(DjiDevice.PAIR_TARGET, DjiDevice.PAIR_TRANSACTION_ID, DjiDevice.PAIR_TYPE, byteArrayOf(0x00, 0x01)),
        )
        assertEquals(DjiDeviceState.STREAMING, device.state)

        // Late stop ack while streaming is ignored.
        camera.emitNotification(
            DjiMessage(
                DjiDevice.STOP_STREAMING_TARGET,
                DjiDevice.STOP_STREAMING_TRANSACTION_ID,
                DjiDevice.STOP_STREAMING_TYPE,
                byteArrayOf(0),
            ),
        )
        assertEquals(DjiDeviceState.STREAMING, device.state)
    }

    @Test
    fun oversizedFrameRefusedBeforeEncodingOrSending() {
        // 1. DjiMessage.encode refuses frames over 255 bytes instead of wrapping length modulo 256.
        val oversized = DjiMessage(target = 0x0802, id = 0x8C2C, type = 0x780840, payload = ByteArray(243))
        assertFailsWith<DjiMessageException> { oversized.encode() }

        // 2. A 128-byte RTMP URL on Osmo Action 6 exceeds 255 bytes in the JSON start frame: refused before BLE connect.
        val longUrl = "rtmp://ingest.example.com:1935/live/" + "a".repeat(92)
        assertEquals(128, longUrl.length)
        val oa6Config = baseConfig(model = SettingsDjiDeviceModel.OSMO_ACTION_6).copy(rtmpUrl = longUrl)
        assertEquals(DjiStartConfigError.START_STREAM_FRAME_TOO_LONG, DjiDevice.validateStartConfig(oa6Config))

        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera()
        val device = DjiDevice(camera.transport, scheduler)
        device.startLiveStream(oa6Config)
        assertEquals(DjiDeviceState.IDLE, device.state)
        assertEquals(0, camera.connectCount, "must not connect or send when start frame exceeds 255 bytes")
        assertTrue(camera.receivedMessages.isEmpty())
        assertEquals(0, scheduler.pendingCount)

        // 3. Oversized Wi-Fi credentials are also refused before connecting.
        val longWifiConfig = baseConfig().copy(wifiSsid = "s".repeat(130), wifiPassword = "p".repeat(130))
        assertEquals(DjiStartConfigError.WIFI_FRAME_TOO_LONG, DjiDevice.validateStartConfig(longWifiConfig))
        device.startLiveStream(longWifiConfig)
        assertEquals(0, camera.connectCount)
    }

    @Test
    fun interleavedFragmentedMessagesAcrossMultipleCharacteristicsDecodeIndependently() {
        val scheduler = FakeDjiScheduler()
        val camera = FakeDjiCamera(silent = true)
        val device = DjiDevice(camera.transport, scheduler)
        val fff3 = "0000fff3-0000-1000-8000-00805f9b34fb"

        device.startLiveStream(baseConfig(model = SettingsDjiDeviceModel.OSMO_ACTION_4))
        // Walk up to STREAMING first so battery status frames are processed.
        camera.silent = false
        camera.emitNotification(
            DjiMessage(DjiDevice.PAIR_TARGET, DjiDevice.PAIR_TRANSACTION_ID, DjiDevice.PAIR_TYPE, byteArrayOf(0x00, 0x01)),
        )
        assertEquals(DjiDeviceState.STREAMING, device.state)

        // Build two distinct frames: battery 77% on FFF3, battery 42% on FFF4, split into interleaved halves.
        val status77 = DjiMessage(
            target = 0x0102,
            id = 0x2222,
            type = DjiDevice.STATUS_TYPE,
            payload = ByteArray(21).also { it[20] = 77 },
        ).encode()
        val status42 = DjiMessage(
            target = 0x0102,
            id = 0x3333,
            type = DjiDevice.STATUS_TYPE,
            payload = ByteArray(21).also { it[20] = 42 },
        ).encode()

        val splitA = status77.size / 2
        val splitB = status42.size / 2

        // Interleave chunks: FFF3 part 1, FFF4 part 1, FFF3 part 2 (completes 77%), FFF4 part 2 (completes 42%).
        camera.emitRawNotification(status77.copyOfRange(0, splitA), characteristicUuid = fff3)
        camera.emitRawNotification(status42.copyOfRange(0, splitB), characteristicUuid = DjiDevice.FFF4_UUID)
        assertNull(device.batteryPercentage)

        camera.emitRawNotification(status77.copyOfRange(splitA, status77.size), characteristicUuid = fff3)
        assertEquals(77, device.batteryPercentage, "FFF3 fragmented frame must assemble independently of FFF4")

        camera.emitRawNotification(status42.copyOfRange(splitB, status42.size), characteristicUuid = DjiDevice.FFF4_UUID)
        assertEquals(42, device.batteryPercentage, "FFF4 fragmented frame must remain intact after FFF3 chunks")
    }
}
