package io.github.mesmerize08.nexusirl.dji

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Runtime Bluetooth LE capability and permission helpers for DJI cameras.
 *
 * - Android 12+ (API 31+): `BLUETOOTH_SCAN` (declared with `neverForLocation`) and `BLUETOOTH_CONNECT`.
 * - Android 10–11 (API 29–30): install-time `BLUETOOTH`/`BLUETOOTH_ADMIN` (with `maxSdkVersion=30`),
 *   plus runtime `ACCESS_FINE_LOCATION` for BLE scanning only.
 *
 * Never called at app start unless a device is already marked started.
 */
object DjiPermissions {
    fun scanPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = if (sdkInt >= Build.VERSION_CODES.S) {
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun connectPermissions(sdkInt: Int = Build.VERSION_CODES.S): List<String> = if (sdkInt >= Build.VERSION_CODES.S) {
        listOf(Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        emptyList()
    }

    fun hasScanPermissions(context: Context): Boolean = scanPermissions().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun hasConnectPermissions(context: Context): Boolean = connectPermissions().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    fun bluetoothAdapter(context: Context): BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter

    fun hasBleHardware(context: Context): Boolean = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
        bluetoothAdapter(context) != null

    fun isBluetoothEnabled(context: Context): Boolean = bluetoothAdapter(context)?.isEnabled == true
}
