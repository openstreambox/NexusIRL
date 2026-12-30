// Port of Moblin/Integrations/Dji/DjiDevice/DjiDeviceScanner.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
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

/**
 * Foreground BLE scanner for DJI cameras. Runs ONLY while the picker screen is open, stops after
 * [SCAN_TIMEOUT_MILLIS], and tears down immediately when leaving the screen or turning Bluetooth off.
 */
object DjiBleScanner {
    private const val TAG = "DjiBleScanner"
    const val SCAN_TIMEOUT_MILLIS = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutableState = MutableStateFlow(DjiScannerState())
    val state: StateFlow<DjiScannerState> = mutableState

    private var appContext: Context? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var activeCallback: ScanCallback? = null
    private var receiverRegistered = false
    private val discovered = LinkedHashMap<String, DjiDiscoveredCamera>()

    private val stopTimeout = Runnable { stopScanning(timedOut = true) }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                stopScanning(timedOut = false)
                mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            }
        }
    }

    @SuppressLint("MissingPermission") // Checked explicitly via DjiPermissions.hasScanPermissions.
    fun startScanning(context: Context) {
        stopScanning(timedOut = false)
        val app = context.applicationContext
        appContext = app
        discovered.clear()
        if (!DjiPermissions.hasBleHardware(app)) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.NO_BLUETOOTH)
            return
        }
        if (!DjiPermissions.hasScanPermissions(app)) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.PERMISSION_REQUIRED)
            return
        }
        val adapter = DjiPermissions.bluetoothAdapter(app)
        if (adapter == null) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.NO_BLUETOOTH)
            return
        }
        if (!adapter.isEnabled) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            mutableState.value = DjiScannerState(status = DjiScannerStatus.BLUETOOTH_OFF)
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                mainHandler.post { handleScanResult(result) }
            }

            override fun onBatchScanResults(results: List<ScanResult>) {
                mainHandler.post { results.forEach(::handleScanResult) }
            }

            override fun onScanFailed(errorCode: Int) {
                mainHandler.post {
                    Log.w(TAG, "BLE scan failed (code=$errorCode)")
                    stopScanning(timedOut = false)
                    mutableState.value = DjiScannerState(status = DjiScannerStatus.ERROR, devices = discovered.values.toList())
                }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, callback)
        } catch (e: SecurityException) {
            Log.w(TAG, "BLE scan permission denied")
            mutableState.value = DjiScannerState(status = DjiScannerStatus.PERMISSION_REQUIRED)
            return
        }
        activeScanner = scanner
        activeCallback = callback
        registerReceiver(app)
        mutableState.value = DjiScannerState(status = DjiScannerStatus.SCANNING)
        mainHandler.postDelayed(stopTimeout, SCAN_TIMEOUT_MILLIS)
    }

    @SuppressLint("MissingPermission")
    fun stopScanning(timedOut: Boolean = false) {
        mainHandler.removeCallbacks(stopTimeout)
        val scanner = activeScanner
        val callback = activeCallback
        activeScanner = null
        activeCallback = null
        if (scanner != null && callback != null) {
            try {
                scanner.stopScan(callback)
            } catch (_: SecurityException) {
                // Permission revoked while scanning.
            } catch (_: IllegalStateException) {
                // Adapter already turned off.
            }
        }
        unregisterReceiver()
        if (timedOut) {
            mutableState.value = mutableState.value.copy(status = DjiScannerStatus.STOPPED)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        if (activeCallback == null) return
        val record = result.scanRecord ?: return
        val manufacturerData = extractDjiManufacturerData(record.manufacturerSpecificData) ?: return
        val address = result.device?.address ?: return
        val peripheralId = try {
            DjiPeripheralId.fromMacAddress(address)
        } catch (_: IllegalArgumentException) {
            return
        }
        val model = djiModelFromManufacturerData(manufacturerData)
        val advertisedName = record.deviceName?.takeIf { it.isNotBlank() }
        val deviceName = advertisedName ?: try {
            result.device.name?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
        val existing = discovered[address]
        val updated = DjiDiscoveredCamera(
            address = address,
            peripheralId = peripheralId,
            name = deviceName ?: existing?.name,
            model = if (model != SettingsDjiDeviceModel.UNKNOWN) model else (existing?.model ?: model),
        )
        if (existing != updated) {
            discovered[address] = updated
            mutableState.value = mutableState.value.copy(devices = discovered.values.toList())
        }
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

    private fun registerReceiver(context: Context) {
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

    private fun unregisterReceiver() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            appContext?.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }
}
