// Port of Moblin/Integrations/Dji/DjiDevice/DjiDeviceScanner.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** One DJI camera found during BLE scanning. */
data class DjiDiscoveredCamera(val address: String, val peripheralId: UUID, val name: String?, val model: SettingsDjiDeviceModel)

enum class DjiScannerStatus {
    IDLE,
    NO_BLUETOOTH,
    BLUETOOTH_OFF,
    PERMISSION_REQUIRED,
    SCANNING,
    STOPPED,
    ERROR,
}

data class DjiScannerState(val status: DjiScannerStatus = DjiScannerStatus.IDLE, val devices: List<DjiDiscoveredCamera> = emptyList())

/** Minimal active-scan handle so [DjiBleScannerController] can be unit-tested on JVM. */
internal fun interface DjiActiveScan {
    fun stop()
}

/** Platform callbacks into [DjiBleScannerController], delivered from Binder or test threads. */
internal interface DjiScanHandleCallback {
    fun onDiscovered(camera: DjiDiscoveredCamera)

    fun onScanFailed(errorCode: Int)
}

/** Platform abstraction behind [DjiBleScanner]. */
internal interface DjiScannerPlatform {
    fun hasBleHardware(): Boolean

    fun hasScanPermissions(): Boolean

    fun isBluetoothEnabled(): Boolean

    fun startLeScan(callback: DjiScanHandleCallback): DjiActiveScan?

    fun registerBluetoothOffReceiver(onBluetoothOff: () -> Unit)

    fun unregisterBluetoothOffReceiver()
}

/**
 * Pure scanner state machine:
 * - Binds every callback to its scan generation and callback identity so late results or failures
 *   from an older scan never stop or pollute a reopened scan.
 * - Survives the Bluetooth adapter switching off during `startScan` (`IllegalStateException` from
 *   `BluetoothLeUtils.checkAdapterStateOn`).
 * - Stops scanning immediately on timeout, backgrounding, or adapter off.
 */
internal class DjiBleScannerController(
    private val platform: DjiScannerPlatform,
    private val scheduler: DjiScheduler,
    private val postMain: (() -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
) {
    private val mutableState = MutableStateFlow(DjiScannerState())
    val state: StateFlow<DjiScannerState> = mutableState

    private var scanGeneration = 0L
    private var activeScan: DjiActiveScan? = null
    private var activeCallback: DjiScanHandleCallback? = null
    private var timeoutHandle: DjiTimerHandle? = null
    private val discovered = LinkedHashMap<String, DjiDiscoveredCamera>()

    fun startScanning() {
        stopScanning(timedOut = false)
        discovered.clear()
        if (!platform.hasBleHardware()) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.NO_BLUETOOTH)
            return
        }
        if (!platform.hasScanPermissions()) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.PERMISSION_REQUIRED)
            return
        }
        if (!platform.isBluetoothEnabled()) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            return
        }
        scanGeneration += 1
        val owner = scanGeneration
        val callback = object : DjiScanHandleCallback {
            override fun onDiscovered(camera: DjiDiscoveredCamera) {
                postMain {
                    if (owner != scanGeneration || activeCallback !== this) return@postMain
                    val existing = discovered[camera.address]
                    val updated = camera.copy(
                        name = camera.name ?: existing?.name,
                        model = if (camera.model != SettingsDjiDeviceModel.UNKNOWN) camera.model else (existing?.model ?: camera.model),
                    )
                    if (existing != updated) {
                        discovered[camera.address] = updated
                        mutableState.value = mutableState.value.copy(devices = discovered.values.toList())
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                postMain {
                    if (owner != scanGeneration || activeCallback !== this) return@postMain
                    log("BLE scan failed (code=$errorCode)")
                    stopScanning(timedOut = false)
                    mutableState.value = DjiScannerState(
                        status = DjiScannerStatus.ERROR,
                        devices = discovered.values.toList(),
                    )
                }
            }
        }
        val started = try {
            platform.startLeScan(callback)
        } catch (_: SecurityException) {
            log("BLE scan permission denied")
            mutableState.value = DjiScannerState(status = DjiScannerStatus.PERMISSION_REQUIRED)
            return
        } catch (_: IllegalStateException) {
            // Adapter switched off during startScan (BluetoothLeUtils.checkAdapterStateOn).
            log("Bluetooth turned off while starting BLE scan")
            mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            return
        }
        if (started == null) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            return
        }
        activeScan = started
        activeCallback = callback
        platform.registerBluetoothOffReceiver {
            postMain {
                if (owner != scanGeneration || activeCallback !== callback) return@postMain
                stopScanning(timedOut = false)
                mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            }
        }
        mutableState.value = DjiScannerState(status = DjiScannerStatus.SCANNING)
        timeoutHandle = scheduler.schedule(DjiBleScanner.SCAN_TIMEOUT_MILLIS) {
            if (owner == scanGeneration && activeCallback === callback) {
                stopScanning(timedOut = true)
            }
        }
    }

    fun markPermissionRequired() {
        stopScanning(timedOut = false)
        mutableState.value = DjiScannerState(status = DjiScannerStatus.PERMISSION_REQUIRED)
    }

    fun stopScanning(timedOut: Boolean = false) {
        scanGeneration += 1
        timeoutHandle?.cancel()
        timeoutHandle = null
        val scan = activeScan
        activeScan = null
        activeCallback = null
        if (scan != null) {
            try {
                scan.stop()
            } catch (_: SecurityException) {
                // Permission revoked while scanning.
            } catch (_: IllegalStateException) {
                // Adapter already turned off.
            }
        }
        platform.unregisterBluetoothOffReceiver()
        if (timedOut || mutableState.value.status == DjiScannerStatus.SCANNING) {
            mutableState.value = mutableState.value.copy(status = DjiScannerStatus.STOPPED)
        }
    }
}

/**
 * Foreground BLE scanner for DJI cameras. Runs ONLY while the picker screen is visible in the
 * foreground, stops after [SCAN_TIMEOUT_MILLIS], and tears down immediately when backgrounded,
 * leaving the screen, or turning Bluetooth off.
 */
object DjiBleScanner {
    private const val TAG = "DjiBleScanner"
    const val SCAN_TIMEOUT_MILLIS = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scheduler = object : DjiScheduler {
        override val clock: HostClock = HostClock.system

        override fun schedule(delayMillis: Long, action: () -> Unit): DjiTimerHandle {
            val runnable = Runnable(action)
            mainHandler.postDelayed(runnable, delayMillis)
            return DjiTimerHandle { mainHandler.removeCallbacks(runnable) }
        }
    }

    private var appContext: Context? = null
    private var receiverRegistered = false
    private var onBluetoothOffCallback: (() -> Unit)? = null

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                onBluetoothOffCallback?.invoke()
            }
        }
    }

    private val controller = DjiBleScannerController(
        platform = object : DjiScannerPlatform {
            override fun hasBleHardware(): Boolean = appContext?.let(DjiPermissions::hasBleHardware) == true

            override fun hasScanPermissions(): Boolean = appContext?.let(DjiPermissions::hasScanPermissions) == true

            override fun isBluetoothEnabled(): Boolean = appContext?.let(DjiPermissions::isBluetoothEnabled) == true

            @SuppressLint("MissingPermission")
            override fun startLeScan(callback: DjiScanHandleCallback): DjiActiveScan? {
                val context = appContext ?: return null
                val adapter = DjiPermissions.bluetoothAdapter(context) ?: return null
                val scanner = adapter.bluetoothLeScanner ?: return null
                val androidCallback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        toDiscoveredCamera(result)?.let(callback::onDiscovered)
                    }

                    override fun onBatchScanResults(results: List<ScanResult>) {
                        results.mapNotNull(::toDiscoveredCamera).forEach(callback::onDiscovered)
                    }

                    override fun onScanFailed(errorCode: Int) {
                        callback.onScanFailed(errorCode)
                    }
                }
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(null, settings, androidCallback)
                return DjiActiveScan { scanner.stopScan(androidCallback) }
            }

            override fun registerBluetoothOffReceiver(onBluetoothOff: () -> Unit) {
                val context = appContext ?: return
                onBluetoothOffCallback = onBluetoothOff
                if (receiverRegistered) return
                receiverRegistered = true
                val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(bluetoothStateReceiver, filter)
                }
            }

            override fun unregisterBluetoothOffReceiver() {
                onBluetoothOffCallback = null
                if (!receiverRegistered) return
                receiverRegistered = false
                try {
                    appContext?.unregisterReceiver(bluetoothStateReceiver)
                } catch (_: IllegalArgumentException) {
                    // Already unregistered.
                }
            }
        },
        scheduler = scheduler,
        postMain = { task -> mainHandler.post(task) },
        log = { line -> Log.w(TAG, line) },
    )

    val state: StateFlow<DjiScannerState> = controller.state

    fun startScanning(context: Context) {
        appContext = context.applicationContext
        controller.startScanning()
    }

    fun markPermissionRequired() {
        controller.markPermissionRequired()
    }

    fun stopScanning(timedOut: Boolean = false) {
        controller.stopScanning(timedOut = timedOut)
    }

    @SuppressLint("MissingPermission")
    private fun toDiscoveredCamera(result: ScanResult): DjiDiscoveredCamera? {
        val record = result.scanRecord ?: return null
        val manufacturerData = extractDjiManufacturerData(record.manufacturerSpecificData) ?: return null
        val address = result.device?.address ?: return null
        val peripheralId = try {
            DjiPeripheralId.fromMacAddress(address)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val model = djiModelFromManufacturerData(manufacturerData)
        val advertisedName = record.deviceName?.takeIf { it.isNotBlank() }
        val deviceName = advertisedName ?: try {
            result.device.name?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
        return DjiDiscoveredCamera(
            address = address,
            peripheralId = peripheralId,
            name = deviceName,
            model = model,
        )
    }

    private fun extractDjiManufacturerData(sparse: android.util.SparseArray<ByteArray>?): ByteArray? {
        if (sparse == null) return null
        for (i in 0 until sparse.size()) {
            val companyId = sparse.keyAt(i)
            val payload = sparse.valueAt(i) ?: continue
            val full = manufacturerDataWithCompanyId(companyId, payload)
            if (isDjiDevice(full)) {
                return full
            }
        }
        return null
    }
}
