package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevice
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceUrlType
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DjiRestartCoordinatorTest {
    private val streamId = UUID.fromString("12345678-1234-1234-1234-1234567890AB")
    private val localPeripheral = DjiPeripheralId.fromMacAddress("11:22:33:44:55:66")

    private class Harness(
        initialDevices: List<SettingsDjiDevice>,
        val camera: FakeDjiCamera = FakeDjiCamera(),
        var resolvedUrl: String? = "rtmp://192.168.43.1:1935/live/key",
    ) {
        val scheduler = FakeDjiScheduler()
        var devices = initialDevices.toMutableList()
        val toasts = mutableListOf<String>()
        var runtime: Map<UUID, DjiDeviceRuntimeStatus> = emptyMap()

        val coordinator = DjiStreamCoordinator(
            transport = camera.transport,
            scheduler = scheduler,
            devicesProvider = { devices.toList() },
            resolveStartInputs = { DjiStreamCoordinator.ResolvedInputs("pass", resolvedUrl) },
            setDeviceStarted = { id, started ->
                devices = devices.map { if (it.id == id) it.copy(isStarted = started) else it }.toMutableList()
            },
            onToast = { toasts += it },
            onRuntimeChanged = { runtime = it },
        )
    }

    @Test
    fun noPictureWithin45SecondsRestartsWhenAutoRestartOnAndStopsWhenOff() {
        val d1 = SettingsDjiDevice(
            name = "Cam 1",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        val h1 = Harness(listOf(d1))
        h1.coordinator.startDevice(d1.id)
        assertEquals(1, h1.camera.connectCount)
        assertEquals(DjiDeviceState.STREAMING, h1.runtime[d1.id]?.state)

        h1.scheduler.advanceMillis(44_999L)
        assertEquals(1, h1.camera.connectCount)

        h1.scheduler.advanceMillis(1L)
        assertEquals(2, h1.camera.connectCount)
        assertTrue(h1.devices.single().isStarted)
        assertTrue(h1.toasts.any { "Failed to start live stream from DJI device Cam 1" in it })

        // With autoRestartStream = false, 45 s stops the device instead.
        val d2 = d1.copy(id = UUID.randomUUID(), name = "Cam 2", autoRestartStream = false)
        val h2 = Harness(listOf(d2))
        h2.coordinator.startDevice(d2.id)
        h2.scheduler.advanceMillis(45_000L)
        assertFalse(h2.devices.single().isStarted)
        assertEquals(DjiDeviceState.IDLE, h2.runtime[d2.id]?.state)
        assertEquals(1, h2.camera.connectCount)
    }

    @Test
    fun markDjiIsStreamingCancels45SecondTimerAndLostIngestRestartsAfter5Seconds() {
        val d1 = SettingsDjiDevice(
            name = "Cam 1",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        val h = Harness(listOf(d1))
        h.coordinator.startDevice(d1.id)
        h.scheduler.advanceMillis(20_000L)
        h.coordinator.markDjiIsStreamingIfNeeded(streamId)
        h.scheduler.advanceMillis(60_000L)
        assertEquals(1, h.camera.connectCount, "45 s timer was cancelled by markDjiIsStreamingIfNeeded")

        // Lost ingest restarts after 5 s.
        h.coordinator.onRtmpStreamDisconnected(streamId)
        h.scheduler.advanceMillis(4_999L)
        assertEquals(1, h.camera.connectCount)
        h.scheduler.advanceMillis(1L)
        assertEquals(2, h.camera.connectCount)
    }

    @Test
    fun customUrlStopsTimerOnStreamingAndNeverAutoRestarts() {
        val d1 = SettingsDjiDevice(
            name = "Custom Cam",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM,
            customRtmpUrl = "rtmp://example.com/live/k",
            autoRestartStream = true,
        )
        val h = Harness(listOf(d1), resolvedUrl = "rtmp://example.com/live/k")
        h.coordinator.startDevice(d1.id)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[d1.id]?.state)
        assertTrue(h.toasts.any { "streaming to custom URL" in it })

        h.scheduler.advanceMillis(120_000L)
        assertEquals(1, h.camera.connectCount)
    }

    @Test
    fun unavailableAutomaticUrlRetriesAfter3Seconds() {
        val d1 = SettingsDjiDevice(
            name = "Cam 1",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
        )
        val h = Harness(listOf(d1), resolvedUrl = null)
        h.coordinator.startDevice(d1.id)
        assertEquals(0, h.camera.connectCount)

        h.resolvedUrl = "rtmp://192.168.43.1:1935/live/key"
        h.scheduler.advanceMillis(3_000L)
        assertEquals(1, h.camera.connectCount)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[d1.id]?.state)
    }

    @Test
    fun foreignPeripheralIdAndEmptyListNeverTouchBluetoothOrTimers() {
        val foreign = SettingsDjiDevice(
            name = "iPhone Cam",
            bluetoothPeripheralId = UUID.randomUUID(),
            wifiSsid = "Hotspot",
            isStarted = true,
        )
        val h = Harness(listOf(foreign))
        h.coordinator.autoStartDevices()
        h.coordinator.startDevice(foreign.id)
        assertEquals(0, h.camera.connectCount)
        assertEquals(0, h.scheduler.pendingCount)
        assertFalse(h.coordinator.hasActiveSessions())
    }

    @Test
    fun statusSummaryFormatsNormalAndLowBattery() {
        val d1 = SettingsDjiDevice(name = "OA4", bluetoothPeripheralId = localPeripheral, wifiSsid = "W", serverRtmpStreamId = streamId)
        val h = Harness(listOf(d1))
        assertEquals("", h.coordinator.statusSummary().text)

        h.coordinator.startDevice(d1.id)
        assertEquals("OA4", h.coordinator.statusSummary().text)
        assertTrue(h.coordinator.statusSummary().ok)

        h.camera.sendBatteryStatus(75)
        assertEquals("OA4\uD83D\uDD0B75%", h.coordinator.statusSummary().text)
        assertTrue(h.coordinator.statusSummary().ok)

        h.camera.sendBatteryStatus(10)
        val low = h.coordinator.statusSummary()
        assertEquals("OA4\uD83E\uDEAB10%", low.text)
        assertFalse(low.ok)
        assertEquals(listOf("OA4\uD83E\uDEAB10%"), low.lowBatteryEntries)
    }
}
