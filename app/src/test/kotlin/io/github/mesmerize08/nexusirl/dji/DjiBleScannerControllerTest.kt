package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DjiBleScannerControllerTest {
    private class FakeScheduler(override val clock: FakeHostClock = FakeHostClock()) : DjiScheduler {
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

    private class FakeScannerPlatform : DjiScannerPlatform {
        var bleHardware = true
        var scanPermissions = true
        var bluetoothEnabled = true
        var throwIllegalStateOnStart = false
        val callbacks = mutableListOf<DjiScanHandleCallback>()
        var stopCalls = 0
        var receiverRegistered = false
        var onBluetoothOff: (() -> Unit)? = null

        override fun hasBleHardware(): Boolean = bleHardware

        override fun hasScanPermissions(): Boolean = scanPermissions

        override fun isBluetoothEnabled(): Boolean = bluetoothEnabled

        override fun startLeScan(callback: DjiScanHandleCallback): DjiActiveScan {
            if (throwIllegalStateOnStart) {
                throw IllegalStateException("BT Adapter is not turned ON")
            }
            callbacks += callback
            return DjiActiveScan { stopCalls += 1 }
        }

        override fun registerBluetoothOffReceiver(onBluetoothOff: () -> Unit) {
            receiverRegistered = true
            this.onBluetoothOff = onBluetoothOff
        }

        override fun unregisterBluetoothOffReceiver() {
            receiverRegistered = false
            onBluetoothOff = null
        }
    }

    @Test
    fun ignoresStaleCallbacksFromOlderScanSurvivesAdapterShutdownDuringStartAndStopsOnBackground() {
        val scheduler = FakeScheduler()
        val platform = FakeScannerPlatform()
        val controller = DjiBleScannerController(
            platform = platform,
            scheduler = scheduler,
            postMain = { it() },
        )

        // 1. Start scan #1, then stop it (leaving screen / backgrounding) and start scan #2.
        controller.startScanning()
        assertEquals(DjiScannerStatus.SCANNING, controller.state.value.status)
        assertTrue(platform.receiverRegistered)
        val firstCallback = platform.callbacks[0]

        controller.stopScanning()
        assertEquals(1, platform.stopCalls)
        assertFalse(platform.receiverRegistered)
        assertEquals(DjiScannerStatus.STOPPED, controller.state.value.status)

        controller.startScanning()
        assertEquals(DjiScannerStatus.SCANNING, controller.state.value.status)
        val secondCallback = platform.callbacks[1]

        // 2. Late failure and late discovery from scan #1 must NOT stop or pollute scan #2.
        val staleCamera = DjiDiscoveredCamera(
            address = "AA:BB:CC:DD:EE:01",
            peripheralId = DjiPeripheralId.fromMacAddress("AA:BB:CC:DD:EE:01"),
            name = "Stale OA4",
            model = SettingsDjiDeviceModel.OSMO_ACTION_4,
        )
        firstCallback.onDiscovered(staleCamera)
        firstCallback.onScanFailed(errorCode = 2)
        assertEquals(DjiScannerStatus.SCANNING, controller.state.value.status)
        assertTrue(controller.state.value.devices.isEmpty())
        assertEquals(1, platform.stopCalls, "stale scan failure must not stop active scan #2")

        // 3. Real discovery on scan #2 succeeds, and backgrounding stops scan #2 immediately.
        val liveCamera = DjiDiscoveredCamera(
            address = "AA:BB:CC:DD:EE:02",
            peripheralId = DjiPeripheralId.fromMacAddress("AA:BB:CC:DD:EE:02"),
            name = "Live OA6",
            model = SettingsDjiDeviceModel.OSMO_ACTION_6,
        )
        secondCallback.onDiscovered(liveCamera)
        assertEquals(listOf(liveCamera), controller.state.value.devices)

        controller.stopScanning()
        assertEquals(2, platform.stopCalls)
        assertEquals(DjiScannerStatus.STOPPED, controller.state.value.status)

        // 4. Adapter switching off during startScan throws IllegalStateException -> BLUETOOTH_OFF cleanly.
        platform.throwIllegalStateOnStart = true
        controller.startScanning()
        assertEquals(DjiScannerStatus.BLUETOOTH_OFF, controller.state.value.status)
        assertFalse(platform.receiverRegistered)
    }
}
