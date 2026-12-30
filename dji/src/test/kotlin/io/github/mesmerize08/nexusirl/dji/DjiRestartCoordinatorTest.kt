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
        var resolvedWifiPassword: String = "pass",
        var prerequisite: (SettingsDjiDevice) -> DjiStartPrerequisite = { DjiStartPrerequisite.READY },
        transportOverride: DjiBleTransport? = null,
        urlResolver: ((SettingsDjiDevice) -> String?)? = null,
    ) {
        val scheduler = FakeDjiScheduler()
        var devices = initialDevices.toMutableList()
        val toasts = mutableListOf<String>()
        var runtime: Map<UUID, DjiDeviceRuntimeStatus> = emptyMap()

        /** What the app keeps its Bluetooth receiver registered for, as of the last runtime report. */
        var needsReceiver = false

        val coordinator = DjiStreamCoordinator(
            transport = transportOverride ?: camera.transport,
            scheduler = scheduler,
            devicesProvider = { devices.toList() },
            resolveStartInputs = { device ->
                DjiStreamCoordinator.ResolvedInputs(resolvedWifiPassword, urlResolver?.invoke(device) ?: resolvedUrl)
            },
            setDeviceStarted = { id, started ->
                devices = devices.map { if (it.id == id) it.copy(isStarted = started) else it }.toMutableList()
            },
            onToast = { toasts += it },
            onRuntimeChanged = ::onRuntimeChanged,
            checkStartPrerequisite = { device -> prerequisite(device) },
        )

        private fun onRuntimeChanged(statuses: Map<UUID, DjiDeviceRuntimeStatus>) {
            runtime = statuses
            needsReceiver = coordinator.hasActiveOrSuspendedSessions()
        }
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
        assertEquals(0, h.scheduler.pendingCount, "synchronous custom success must leave no armed watchdog timer")

        h.scheduler.advanceMillis(120_000L)
        assertEquals(1, h.camera.connectCount)
        assertFalse(
            h.toasts.any { "Failed to start live stream" in it },
            "synchronous custom success must not emit a delayed error toast: ${h.toasts}",
        )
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

    @Test
    fun reconcileAfterImportStopsRemovedStoppedForeignAndChangedSessionsWithoutProbingWhenIneligible() {
        val camStopped = FakeDjiCamera()
        val camForeign = FakeDjiCamera()
        val camChanged = FakeDjiCamera()
        val camUnchanged = FakeDjiCamera()
        val macStopped = DjiPeripheralId.fromMacAddress("11:22:33:44:55:01")
        val macForeign = DjiPeripheralId.fromMacAddress("11:22:33:44:55:02")
        val macChanged = DjiPeripheralId.fromMacAddress("11:22:33:44:55:03")
        val macUnchanged = DjiPeripheralId.fromMacAddress("11:22:33:44:55:04")
        val byMac = mapOf(
            "11:22:33:44:55:01" to camStopped,
            "11:22:33:44:55:02" to camForeign,
            "11:22:33:44:55:03" to camChanged,
            "11:22:33:44:55:04" to camUnchanged,
        )
        val dStopped =
            SettingsDjiDevice(
                name = "Stopped",
                bluetoothPeripheralId = macStopped,
                wifiSsid = "W",
                serverRtmpStreamId = streamId,
                isStarted = true,
            )
        val dForeign =
            SettingsDjiDevice(
                name = "Foreign",
                bluetoothPeripheralId = macForeign,
                wifiSsid = "W",
                serverRtmpStreamId = streamId,
                isStarted = true,
            )
        val dChanged =
            SettingsDjiDevice(
                name = "Changed",
                bluetoothPeripheralId = macChanged,
                wifiSsid = "W",
                serverRtmpStreamId = streamId,
                isStarted = true,
                bitrate = 6_000_000L,
            )
        val dUnchanged =
            SettingsDjiDevice(
                name = "Unchanged",
                bluetoothPeripheralId = macUnchanged,
                wifiSsid = "W",
                serverRtmpStreamId = streamId,
                isStarted = true,
            )

        val h = Harness(
            initialDevices = listOf(dStopped, dForeign, dChanged, dUnchanged),
            transportOverride = DjiBleTransport { addr, cb -> byMac.getValue(addr).transport.create(addr, cb) },
        )
        h.coordinator.autoStartDevices()
        assertEquals(DjiDeviceState.STREAMING, h.runtime[dStopped.id]?.state)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[dForeign.id]?.state)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[dChanged.id]?.state)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[dUnchanged.id]?.state)

        // Import: same IDs, but dStopped is now stopped, dForeign now has an iOS UUID, dChanged has a new bitrate, dUnchanged unchanged.
        h.devices = mutableListOf(
            dStopped.copy(isStarted = false),
            dForeign.copy(bluetoothPeripheralId = UUID.randomUUID()),
            dChanged.copy(bitrate = 12_000_000L),
            dUnchanged.copy(name = "Renamed Only"),
        )
        var probed = 0
        h.coordinator.reconcileAfterSettingsImport(canAutoStart = {
            probed += 1
            true
        })
        assertEquals(1, probed, "changed eligible camera triggers canAutoStart once")
        assertEquals(DjiDeviceState.IDLE, h.runtime[dStopped.id]?.state, "stopped device must be stopped on import")
        assertEquals(1, camStopped.disconnectCount)
        assertEquals(DjiDeviceState.IDLE, h.runtime[dForeign.id]?.state, "foreign UUID device must be stopped on import")
        assertEquals(1, camForeign.disconnectCount)
        assertEquals(2, camChanged.connectCount, "changed stream settings must stop and restart with new settings")
        assertEquals(1, camChanged.disconnectCount)
        assertEquals(1, camUnchanged.connectCount, "unchanged running camera must stay running undisturbed")
        assertEquals(0, camUnchanged.disconnectCount)

        // Empty import stops remaining cameras and NEVER calls canAutoStart (no Bluetooth probing).
        h.devices = mutableListOf()
        probed = 0
        h.coordinator.reconcileAfterSettingsImport(canAutoStart = {
            probed += 1
            true
        })
        assertEquals(0, probed, "empty import must not probe Bluetooth")
        assertEquals(2, camChanged.disconnectCount)
        assertEquals(1, camUnchanged.disconnectCount)
        assertFalse(h.coordinator.hasActiveOrSuspendedSessions())
    }

    @Test
    fun rtmpServerResumingListeningRestartsStartedServerCameraWithoutPublisher() {
        val streamId2 = UUID.fromString("22222222-3333-4444-5555-666666666666")
        val cam1 = FakeDjiCamera()
        val cam2 = FakeDjiCamera()
        val mac1 = DjiPeripheralId.fromMacAddress("11:22:33:44:55:11")
        val mac2 = DjiPeripheralId.fromMacAddress("11:22:33:44:55:22")
        val d1 = SettingsDjiDevice(
            name = "Cam 1",
            bluetoothPeripheralId = mac1,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
        )
        val d2 = SettingsDjiDevice(
            name = "Cam 2",
            bluetoothPeripheralId = mac2,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId2,
            autoRestartStream = true,
        )
        val h = Harness(
            initialDevices = listOf(d1, d2),
            transportOverride = DjiBleTransport { addr, cb ->
                (if (addr == "11:22:33:44:55:11") cam1 else cam2).transport.create(addr, cb)
            },
        )
        h.coordinator.startDevice(d1.id)
        h.coordinator.startDevice(d2.id)
        // Both publish, cancelling their 45 s watchdogs.
        h.coordinator.markDjiIsStreamingIfNeeded(streamId)
        h.coordinator.markDjiIsStreamingIfNeeded(streamId2)
        assertEquals(0, h.scheduler.pendingCount)

        // App backgrounded (SERVER_STOP ignored), then foregrounded -> RTMP server resumes listening
        // with streamId2 already connected and streamId missing its publisher.
        h.coordinator.onRtmpServerListening(connectedStreamIds = setOf(streamId2))
        h.scheduler.advanceMillis(4_999L)
        assertEquals(1, cam1.connectCount)
        h.scheduler.advanceMillis(1L)
        assertEquals(2, cam1.connectCount, "missing publisher must get a normal 5 s restart when server resumes")
        assertEquals(1, cam2.connectCount, "camera with active publisher must not be restarted")
    }

    @Test
    fun suspendsRetriesWhileBluetoothOffPermissionMissingOrStreamDeletedAndResumesWhenRestored() {
        val d1 = SettingsDjiDevice(
            name = "Away Cam",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
        )
        var currentPrereq = DjiStartPrerequisite.READY
        val awayCamera = FakeDjiCamera(autoConnect = false, silent = true)
        val h = Harness(
            initialDevices = listOf(d1),
            camera = awayCamera,
            prerequisite = { currentPrereq },
        )

        // 1. Camera is away while prerequisites are READY: Moblin's 45 s periodic retry runs.
        h.coordinator.startDevice(d1.id)
        assertEquals(1, awayCamera.connectCount)
        h.scheduler.advanceMillis(45_000L)
        assertEquals(2, awayCamera.connectCount)

        // 2. Bluetooth turns off: retries suspend (no 45 s loop, no extra connects or toasts over 5 minutes).
        h.toasts.clear()
        currentPrereq = DjiStartPrerequisite.BLUETOOTH_UNAVAILABLE
        h.coordinator.onPrerequisitesChanged()
        assertTrue(h.coordinator.isSuspended(d1.id))
        assertEquals(0, h.scheduler.pendingCount)
        h.scheduler.advanceMillis(300_000L)
        assertEquals(2, awayCamera.connectCount)
        assertTrue(h.toasts.isEmpty())

        // 3. Bluetooth returns: resumes automatically.
        currentPrereq = DjiStartPrerequisite.READY
        h.coordinator.onPrerequisitesChanged()
        assertFalse(h.coordinator.isSuspended(d1.id))
        assertEquals(3, awayCamera.connectCount)

        // 4. Permission revoked: suspends without looping; restored -> resumes.
        currentPrereq = DjiStartPrerequisite.PERMISSION_MISSING
        h.coordinator.onPrerequisitesChanged()
        assertTrue(h.coordinator.isSuspended(d1.id))
        assertEquals(0, h.scheduler.pendingCount)
        h.scheduler.advanceMillis(180_000L)
        assertEquals(3, awayCamera.connectCount)

        currentPrereq = DjiStartPrerequisite.READY
        h.coordinator.onPrerequisitesChanged()
        assertEquals(4, awayCamera.connectCount)

        // 5. Chosen RTMP stream deleted (even with resolvedUrl == null): suspends (no 3 s loop); restored -> resumes.
        h.resolvedUrl = null
        currentPrereq = DjiStartPrerequisite.TARGET_STREAM_MISSING
        h.coordinator.onPrerequisitesChanged()
        assertTrue(h.coordinator.isSuspended(d1.id))
        assertEquals(0, h.scheduler.pendingCount)
        h.scheduler.advanceMillis(60_000L)
        assertEquals(4, awayCamera.connectCount)

        h.resolvedUrl = "rtmp://192.168.43.1:1935/live/key"
        currentPrereq = DjiStartPrerequisite.READY
        h.coordinator.onPrerequisitesChanged()
        assertEquals(5, awayCamera.connectCount)
    }

    @Test
    fun oversizedRtmpUrlRefusedBeforeConnectingWithUserToast() {
        val longUrl = "rtmp://ingest.example.com:1935/live/" + "x".repeat(92)
        val d1 = SettingsDjiDevice(
            name = "Action 6",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "Hotspot",
            rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM,
            customRtmpUrl = longUrl,
            model = SettingsDjiDeviceModel.OSMO_ACTION_6,
        )
        val h = Harness(listOf(d1), resolvedUrl = longUrl)
        h.coordinator.startDevice(d1.id)

        assertEquals(0, h.camera.connectCount, "must refuse oversized frame before connecting")
        assertEquals(0, h.scheduler.pendingCount)
        assertFalse(h.devices.single().isStarted)
        assertTrue(h.toasts.any { "too long" in it.lowercase() }, "must tell user address is too long: ${h.toasts}")
    }

    @Test
    fun twoConcurrentCamerasLosingOneLeavesSecondUntouched() {
        val streamId2 = UUID.fromString("99999999-8888-7777-6666-555555555555")
        val cam1 = FakeDjiCamera()
        val cam2 = FakeDjiCamera()
        val mac1 = DjiPeripheralId.fromMacAddress("11:22:33:44:55:A1")
        val mac2 = DjiPeripheralId.fromMacAddress("11:22:33:44:55:A2")
        val d1 = SettingsDjiDevice(
            name = "Cam 1",
            bluetoothPeripheralId = mac1,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId,
            autoRestartStream = true,
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        val d2 = SettingsDjiDevice(
            name = "Cam 2",
            bluetoothPeripheralId = mac2,
            wifiSsid = "Hotspot",
            serverRtmpStreamId = streamId2,
            autoRestartStream = true,
            model = SettingsDjiDeviceModel.OSMO_ACTION_5_PRO,
        )
        val h = Harness(
            initialDevices = listOf(d1, d2),
            transportOverride = DjiBleTransport { addr, cb ->
                (if (addr == "11:22:33:44:55:A1") cam1 else cam2).transport.create(addr, cb)
            },
        )
        h.coordinator.startDevice(d1.id)
        h.coordinator.startDevice(d2.id)
        assertEquals("Cam 1, Cam 2", h.coordinator.statusSummary().text)

        h.coordinator.markDjiIsStreamingIfNeeded(streamId)
        h.coordinator.markDjiIsStreamingIfNeeded(streamId2)
        assertEquals(0, h.scheduler.pendingCount)

        // Stream 1 drops: camera 1 restarts at 5 s and again at 45 s without publish; camera 2 stays untouched.
        h.coordinator.onRtmpStreamDisconnected(streamId)
        h.scheduler.advanceMillis(5_000L)
        assertEquals(2, cam1.connectCount)
        assertEquals(1, cam2.connectCount)
        assertEquals(0, cam2.disconnectCount)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[d2.id]?.state)

        h.scheduler.advanceMillis(45_000L)
        assertEquals(3, cam1.connectCount)
        assertEquals(1, cam2.connectCount)
        assertEquals(0, cam2.disconnectCount)
        assertEquals(DjiDeviceState.STREAMING, h.runtime[d2.id]?.state)

        cam2.sendBatteryStatus(65)
        assertEquals(65, h.runtime[d2.id]?.batteryPercentage)
    }

    @Test
    fun startedCamerasWaitForBluetoothAtAppStartWhateverTheirUrlType() {
        val server = SettingsDjiDevice(
            name = "Server",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "W",
            serverRtmpStreamId = streamId,
            autoRestartStream = false,
            isStarted = true,
        )
        val custom = SettingsDjiDevice(
            name = "Custom",
            bluetoothPeripheralId = DjiPeripheralId.fromMacAddress("11:22:33:44:55:67"),
            wifiSsid = "W",
            rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM,
            customRtmpUrl = "rtmp://example.com/live/k",
            isStarted = true,
        )
        val stopped = custom.copy(id = UUID.randomUUID(), isStarted = false)
        val foreign = server.copy(id = UUID.randomUUID(), bluetoothPeripheralId = UUID.randomUUID())
        for (afterImport in listOf(false, true)) {
            var state = DjiStartPrerequisite.BLUETOOTH_UNAVAILABLE
            val connected = mutableListOf<String>()
            val h = Harness(
                listOf(server, custom, stopped, foreign),
                prerequisite = { state },
                transportOverride = DjiBleTransport { address, callbacks ->
                    connected += address
                    FakeDjiCamera().transport.create(address, callbacks)
                },
            )
            if (afterImport) {
                h.coordinator.reconcileAfterSettingsImport(canAutoStart = { false })
            } else {
                h.coordinator.autoStartDevices()
            }
            h.scheduler.advanceMillis(120_000L)
            assertTrue(connected.isEmpty())
            assertTrue(h.toasts.isEmpty())
            assertEquals(0, h.scheduler.pendingCount)
            assertTrue(h.coordinator.hasActiveOrSuspendedSessions(), "the app must listen for Bluetooth turning on")
            assertTrue(h.coordinator.isSuspended(server.id) && h.coordinator.isSuspended(custom.id))
            assertFalse(h.coordinator.isSuspended(stopped.id) || h.coordinator.isSuspended(foreign.id))

            state = DjiStartPrerequisite.READY
            h.coordinator.onPrerequisitesChanged()
            assertEquals(listOf("11:22:33:44:55:66", "11:22:33:44:55:67"), connected)
            assertEquals(DjiDeviceState.STREAMING, h.runtime[custom.id]?.state)
        }
    }

    @Test
    fun lastExpiredTimerReportsThatNoSessionIsLeft() {
        val custom = SettingsDjiDevice(
            name = "Custom",
            bluetoothPeripheralId = localPeripheral,
            wifiSsid = "W",
            rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM,
            customRtmpUrl = "rtmp://example.com/live/k",
        )
        val h = Harness(listOf(custom), camera = FakeDjiCamera(wifiSucceeds = false))
        h.coordinator.startDevice(custom.id)
        assertEquals(DjiDeviceState.WIFI_SETUP_FAILED, h.runtime[custom.id]?.state)
        assertTrue(h.needsReceiver)

        h.scheduler.advanceMillis(DjiStreamCoordinator.NO_PICTURE_TIMEOUT_MILLIS)
        assertFalse(h.coordinator.hasActiveOrSuspendedSessions())
        assertFalse(h.needsReceiver, "the app must hear about it to release its Bluetooth receiver")
    }
}
