package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.core.clock.HostClock

/** Handle to a scheduled single-shot timer. */
fun interface DjiTimerHandle {
    fun cancel()
}

/** Single-shot timer scheduler paired with [HostClock] so tests advance time with no sleeps. */
interface DjiScheduler {
    val clock: HostClock

    fun schedule(delayMillis: Long, action: () -> Unit): DjiTimerHandle
}

/** Active BLE connection to one DJI camera. Every method is called on the state machine's thread. */
interface DjiBleConnection {
    fun connect()

    fun discoverServices()

    fun enableNotifications()

    fun write(data: ByteArray)

    fun disconnect()
}

/** Events delivered by [DjiBleTransport] into [DjiDevice] on its serialized thread. */
interface DjiBleCallbacks {
    /** Bluetooth adapter is powered on and the connection attempt has started. */
    fun onConnecting()

    /** GATT link is established (and MTU negotiated on Android). */
    fun onConnected()

    /** Services and characteristics (FFF4/FFF5) have been discovered. */
    fun onServicesDiscovered()

    /** Notifications on FFF4 are active (CCCD written on Android). */
    fun onNotificationsEnabled()

    /** Raw notification bytes from a subscribed characteristic (e.g. FFF4). */
    fun onNotification(characteristicUuid: String, data: ByteArray)

    /** Link closed or failed (transport has already closed GATT). */
    fun onDisconnected()
}

/** Factory for BLE connections to a DJI camera identified by its Bluetooth address. */
fun interface DjiBleTransport {
    fun create(address: String, callbacks: DjiBleCallbacks): DjiBleConnection?
}
