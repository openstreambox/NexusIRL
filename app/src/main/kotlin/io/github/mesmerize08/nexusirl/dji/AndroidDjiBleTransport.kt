package io.github.mesmerize08.nexusirl.dji

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.util.Log
import java.util.UUID

/** Real Android BLE transport behind [DjiBleTransport], backed by [AndroidDjiGattSession]. */
class AndroidDjiBleTransport(private val context: Context, private val mainHandler: Handler, private val scheduler: DjiScheduler) :
    DjiBleTransport {
    private val activeSessions = mutableSetOf<AndroidDjiGattSession>()
    private var receiverRegistered = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                for (session in activeSessions.toList()) {
                    session.onBluetoothTurnedOff()
                }
            }
        }
    }

    override fun create(address: String, callbacks: DjiBleCallbacks): DjiBleConnection? {
        if (!DjiPermissions.hasBleHardware(context) || !DjiPermissions.hasConnectPermissions(context)) {
            return null
        }
        val adapter = DjiPermissions.bluetoothAdapter(context) ?: return null
        if (!adapter.isEnabled) {
            return null
        }
        val session = AndroidDjiGattSession(
            address = address,
            callbacks = callbacks,
            opener = { targetAddress, gattCallback -> openRealGatt(adapter, targetAddress, gattCallback) },
            scheduler = scheduler,
            postMain = { task -> mainHandler.post(task) },
            onClosed = ::onSessionClosed,
            log = { line -> Log.d(TAG, line) },
        )
        activeSessions += session
        registerBluetoothReceiverIfNeeded()
        return session
    }

    private fun onSessionClosed(session: AndroidDjiGattSession) {
        activeSessions.remove(session)
        if (activeSessions.isEmpty()) {
            unregisterBluetoothReceiverIfNeeded()
        }
    }

    private fun registerBluetoothReceiverIfNeeded() {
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

    private fun unregisterBluetoothReceiverIfNeeded() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            context.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered.
        }
    }

    @SuppressLint("MissingPermission") // Checked in connect() and wrapped in SecurityException handling.
    private fun openRealGatt(
        adapter: BluetoothAdapter,
        address: String,
        callback: DjiGattClientCallback,
    ): DjiGattClient? {
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val androidCallback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                callback.onConnectionStateChange(status, newState == BluetoothProfile.STATE_CONNECTED)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                callback.onMtuChanged(mtu, status)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val cccdUuid = UUID.fromString(DjiDevice.CCCD_UUID)
                val chars = gatt.services.orEmpty()
                    .flatMap { it.characteristics.orEmpty() }
                    .map { characteristic ->
                        val props = characteristic.properties
                        DjiGattCharacteristicInfo(
                            uuid = characteristic.uuid.toString(),
                            supportsNotify = (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0,
                            supportsIndicate = (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0,
                            hasCccd = characteristic.getDescriptor(cccdUuid) != null,
                        )
                    }
                callback.onServicesDiscovered(status, chars)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                callback.onDescriptorWrite(
                    characteristicUuid = descriptor.characteristic.uuid.toString(),
                    descriptorUuid = descriptor.uuid.toString(),
                    status = status,
                )
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                callback.onCharacteristicWrite(characteristic.uuid.toString(), status)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value ?: return
                    callback.onCharacteristicChanged(characteristic.uuid.toString(), bytes)
                }
            }

            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                callback.onCharacteristicChanged(characteristic.uuid.toString(), value)
            }
        }
        val gatt = device.connectGatt(
            context,
            false,
            androidCallback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
        ) ?: return null
        return RealDjiGattClient(gatt)
    }

    @SuppressLint("MissingPermission")
    private class RealDjiGattClient(private val gatt: BluetoothGatt) : DjiGattClient {
        override fun requestMtu(mtu: Int): Boolean = gatt.requestMtu(mtu)

        override fun discoverServices(): Boolean = gatt.discoverServices()

        override fun setCharacteristicNotification(uuid: String, enable: Boolean): Boolean {
            val characteristic = findCharacteristic(uuid) ?: return false
            return gatt.setCharacteristicNotification(characteristic, enable)
        }

        override fun writeDescriptor(characteristicUuid: String, descriptorUuid: String, value: ByteArray): Boolean {
            val characteristic = findCharacteristic(characteristicUuid) ?: return false
            val descriptor = characteristic.getDescriptor(UUID.fromString(descriptorUuid)) ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }

        override fun writeCharacteristicNoResponse(uuid: String, value: ByteArray): Boolean {
            val characteristic = findCharacteristic(uuid) ?: return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                characteristic.value = value
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }

        override fun disconnect() = gatt.disconnect()

        override fun close() = gatt.close()

        private fun findCharacteristic(uuidString: String): BluetoothGattCharacteristic? {
            val target = UUID.fromString(uuidString)
            for (service in gatt.services.orEmpty()) {
                service.getCharacteristic(target)?.let { return it }
            }
            return null
        }
    }

    companion object {
        private const val TAG = "DjiBleTransport"
    }
}
