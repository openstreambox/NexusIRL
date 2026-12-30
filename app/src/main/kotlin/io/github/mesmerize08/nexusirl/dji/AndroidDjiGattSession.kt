package io.github.mesmerize08.nexusirl.dji

import java.util.Locale

/** Minimal GATT handle so [AndroidDjiGattSession] can be unit-tested against a fake GATT on JVM. */
internal interface DjiGattClient {
    fun requestMtu(mtu: Int): Boolean

    fun discoverServices(): Boolean

    fun setCharacteristicNotification(uuid: String, enable: Boolean): Boolean

    fun writeDescriptor(characteristicUuid: String, descriptorUuid: String, value: ByteArray): Boolean

    fun writeCharacteristicNoResponse(uuid: String, value: ByteArray): Boolean

    fun disconnect()

    fun close()
}

/** Binder-thread callbacks from [DjiGattClient] into [AndroidDjiGattSession]. */
internal interface DjiGattClientCallback {
    fun onConnectionStateChange(status: Int, connected: Boolean)

    fun onMtuChanged(mtu: Int, status: Int)

    fun onServicesDiscovered(status: Int, characteristicUuids: Set<String>)

    fun onDescriptorWrite(characteristicUuid: String, descriptorUuid: String, status: Int)

    fun onCharacteristicWrite(characteristicUuid: String, status: Int)

    fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray)
}

/** Opens one GATT connection to [address], delivering binder-thread callbacks to [callback]. */
internal fun interface DjiGattOpener {
    fun open(address: String, callback: DjiGattClientCallback): DjiGattClient?
}

/**
 * Serializes all Android BLE GATT work for one DJI camera:
 * - Marshals binder-thread callbacks onto [postMain].
 * - Retries initial connect GATT status 133 (up to [MAX_STATUS_133_RETRIES]) after closing the old GATT.
 * - Requests MTU 517 after connecting before service discovery; splits long writes by `max(mtu - 3, 20)`.
 * - Runs strictly one GATT operation at a time (CCCD descriptor write, write-without-response chunks).
 * - Calls `close()` on every end path and guarantees no callbacks reach [DjiBleCallbacks] after close.
 */
internal class AndroidDjiGattSession(
    private val address: String,
    private val callbacks: DjiBleCallbacks,
    private val opener: DjiGattOpener,
    private val scheduler: DjiScheduler,
    private val postMain: (() -> Unit) -> Unit,
    private val onClosed: (AndroidDjiGattSession) -> Unit = {},
    private val log: (String) -> Unit = {},
) : DjiBleConnection {
    private sealed interface GattOp {
        data class EnableNotify(val characteristicUuid: String) : GattOp

        data class WriteNoResponse(val characteristicUuid: String, val chunk: ByteArray) : GattOp
    }

    private var closed = false
    private var everConnected = false
    private var connectRetries = 0
    private var negotiatedMtu = DEFAULT_MTU
    private var gatt: DjiGattClient? = null
    private var gattGeneration = 0L
    private var mtuTimer: DjiTimerHandle? = null
    private var retryTimer: DjiTimerHandle? = null
    private var opTimer: DjiTimerHandle? = null
    private var discoveredChars: Set<String> = emptySet()
    private val queue = ArrayDeque<GattOp>()
    private var inFlight: GattOp? = null
    private var notifiedReady = false

    override fun connect() {
        if (closed) return
        callbacks.onConnecting()
        openGatt()
    }

    /** Called when the Android Bluetooth adapter turns off mid-session. */
    fun onBluetoothTurnedOff() {
        postMain {
            if (!closed) {
                log("dji-gatt: Bluetooth turned off, closing session")
                failAndClose(notifyDisconnected = true)
            }
        }
    }

    override fun discoverServices() {
        if (closed) return
        val current = gatt ?: return failAndClose(notifyDisconnected = true)
        val started = runGattCall { current.discoverServices() }
        if (!started) {
            log("dji-gatt: discoverServices failed")
            failAndClose(notifyDisconnected = true)
        }
    }

    override fun enableNotifications() {
        if (closed) return
        val hasFff4 = FFF4 in discoveredChars
        val hasFff5 = FFF5 in discoveredChars
        if (!hasFff4 || !hasFff5) {
            log("dji-gatt: Missing FFF4/FFF5 characteristics")
            failAndClose(notifyDisconnected = true)
            return
        }
        enqueue(GattOp.EnableNotify(FFF4))
    }

    override fun write(data: ByteArray) {
        if (closed || data.isEmpty()) return
        val maxPayload = (negotiatedMtu - ATT_OVERHEAD).coerceAtLeast(MIN_PAYLOAD_SIZE)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + maxPayload, data.size)
            enqueue(GattOp.WriteNoResponse(FFF5, data.copyOfRange(offset, end)))
            offset = end
        }
    }

    override fun disconnect() {
        if (closed) return
        failAndClose(notifyDisconnected = false)
    }

    private fun openGatt(): Boolean {
        if (closed) return false
        closeCurrentGatt()
        gattGeneration += 1
        val owner = gattGeneration
        val clientCallback = object : DjiGattClientCallback {
            override fun onConnectionStateChange(status: Int, connected: Boolean) {
                postMain { handleConnectionStateChange(owner, status, connected) }
            }

            override fun onMtuChanged(mtu: Int, status: Int) {
                postMain { handleMtuChanged(owner, mtu, status) }
            }

            override fun onServicesDiscovered(status: Int, characteristicUuids: Set<String>) {
                postMain { handleServicesDiscovered(owner, status, characteristicUuids) }
            }

            override fun onDescriptorWrite(characteristicUuid: String, descriptorUuid: String, status: Int) {
                postMain { handleDescriptorWrite(owner, characteristicUuid, descriptorUuid, status) }
            }

            override fun onCharacteristicWrite(characteristicUuid: String, status: Int) {
                postMain { handleCharacteristicWrite(owner, characteristicUuid, status) }
            }

            override fun onCharacteristicChanged(characteristicUuid: String, value: ByteArray) {
                // Copy bytes immediately before returning from binder thread.
                val copy = value.copyOf()
                postMain { handleCharacteristicChanged(owner, characteristicUuid, copy) }
            }
        }
        val opened = try {
            opener.open(address, clientCallback)
        } catch (e: SecurityException) {
            log("dji-gatt: Permission denied opening GATT")
            failAndClose(notifyDisconnected = true)
            return false
        }
        if (opened == null) {
            log("dji-gatt: Failed to open GATT")
            failAndClose(notifyDisconnected = true)
            return false
        }
        gatt = opened
        return true
    }

    private fun handleConnectionStateChange(owner: Long, status: Int, connected: Boolean) {
        if (closed || owner != gattGeneration) return
        if (connected && status == GATT_SUCCESS) {
            everConnected = true
            val current = gatt ?: return failAndClose(notifyDisconnected = true)
            val mtuRequested = runGattCall { current.requestMtu(REQUESTED_MTU) }
            if (closed) return
            if (mtuRequested) {
                mtuTimer?.cancel()
                mtuTimer = scheduler.schedule(MTU_TIMEOUT_MILLIS) {
                    if (!closed && owner == gattGeneration) {
                        mtuTimer = null
                        log("dji-gatt: MTU negotiation timed out, using default MTU $DEFAULT_MTU")
                        callbacks.onConnected()
                    }
                }
            } else {
                callbacks.onConnected()
            }
            return
        }
        if (!everConnected && status == GATT_ERROR_133 && connectRetries < MAX_STATUS_133_RETRIES) {
            connectRetries += 1
            log("dji-gatt: Connect status 133, retrying ($connectRetries/$MAX_STATUS_133_RETRIES)")
            closeCurrentGatt()
            retryTimer?.cancel()
            retryTimer = scheduler.schedule(STATUS_133_RETRY_DELAY_MILLIS) {
                retryTimer = null
                if (!closed) {
                    openGatt()
                }
            }
            return
        }
        log("dji-gatt: Disconnected (status=$status)")
        failAndClose(notifyDisconnected = true)
    }

    private fun handleMtuChanged(owner: Long, mtu: Int, status: Int) {
        if (closed || owner != gattGeneration) return
        val wasWaitingForMtu = mtuTimer != null
        mtuTimer?.cancel()
        mtuTimer = null
        if (status == GATT_SUCCESS && mtu >= DEFAULT_MTU) {
            negotiatedMtu = mtu
        }
        if (wasWaitingForMtu) {
            callbacks.onConnected()
        }
    }

    private fun handleServicesDiscovered(owner: Long, status: Int, characteristicUuids: Set<String>) {
        if (closed || owner != gattGeneration) return
        if (status != GATT_SUCCESS) {
            log("dji-gatt: Service discovery failed (status=$status)")
            failAndClose(notifyDisconnected = true)
            return
        }
        discoveredChars = characteristicUuids.map { it.lowercase(Locale.ROOT) }.toSet()
        callbacks.onServicesDiscovered()
    }

    private fun handleDescriptorWrite(owner: Long, characteristicUuid: String, descriptorUuid: String, status: Int) {
        if (closed || owner != gattGeneration) return
        val current = inFlight as? GattOp.EnableNotify ?: return
        if (
            !characteristicUuid.equals(current.characteristicUuid, ignoreCase = true) ||
            !descriptorUuid.equals(CCCD, ignoreCase = true)
        ) {
            return
        }
        opTimer?.cancel()
        opTimer = null
        inFlight = null
        if (status != GATT_SUCCESS) {
            log("dji-gatt: CCCD write failed (status=$status)")
            failAndClose(notifyDisconnected = true)
            return
        }
        if (!notifiedReady && characteristicUuid.equals(FFF4, ignoreCase = true)) {
            notifiedReady = true
            callbacks.onNotificationsEnabled()
        }
        if (!closed) {
            pumpQueue()
        }
    }

    private fun handleCharacteristicWrite(owner: Long, characteristicUuid: String, status: Int) {
        if (closed || owner != gattGeneration) return
        val current = inFlight as? GattOp.WriteNoResponse ?: return
        if (!characteristicUuid.equals(current.characteristicUuid, ignoreCase = true)) {
            return
        }
        opTimer?.cancel()
        opTimer = null
        inFlight = null
        if (status != GATT_SUCCESS) {
            log("dji-gatt: Characteristic write failed (status=$status)")
            failAndClose(notifyDisconnected = true)
            return
        }
        pumpQueue()
    }

    private fun handleCharacteristicChanged(owner: Long, characteristicUuid: String, value: ByteArray) {
        if (closed || owner != gattGeneration) return
        if (!characteristicUuid.equals(FFF4, ignoreCase = true)) return
        callbacks.onNotification(value)
    }

    private fun enqueue(op: GattOp) {
        if (closed) return
        queue.addLast(op)
        if (inFlight == null) {
            pumpQueue()
        }
    }

    private fun pumpQueue() {
        if (closed || inFlight != null) return
        val next = queue.removeFirstOrNull() ?: return
        val current = gatt ?: return failAndClose(notifyDisconnected = true)
        val owner = gattGeneration
        inFlight = next
        val started = when (next) {
            is GattOp.EnableNotify -> {
                val localOk = runGattCall { current.setCharacteristicNotification(next.characteristicUuid, true) }
                if (!localOk || closed) {
                    false
                } else {
                    runGattCall { current.writeDescriptor(next.characteristicUuid, CCCD, ENABLE_NOTIFICATION_VALUE) }
                }
            }
            is GattOp.WriteNoResponse -> runGattCall {
                current.writeCharacteristicNoResponse(next.characteristicUuid, next.chunk)
            }
        }
        if (closed) return
        if (!started) {
            log("dji-gatt: Failed to start queued GATT operation")
            inFlight = null
            failAndClose(notifyDisconnected = true)
            return
        }
        opTimer?.cancel()
        opTimer = scheduler.schedule(OP_TIMEOUT_MILLIS) {
            if (!closed && owner == gattGeneration && inFlight === next) {
                log("dji-gatt: GATT operation timed out")
                failAndClose(notifyDisconnected = true)
            }
        }
    }

    private inline fun runGattCall(block: () -> Boolean): Boolean = try {
        block()
    } catch (e: SecurityException) {
        log("dji-gatt: Bluetooth permission revoked during GATT call")
        failAndClose(notifyDisconnected = true)
        false
    }

    private fun closeCurrentGatt() {
        mtuTimer?.cancel()
        mtuTimer = null
        opTimer?.cancel()
        opTimer = null
        inFlight = null
        queue.clear()
        val old = gatt
        gatt = null
        if (old != null) {
            try {
                old.disconnect()
            } catch (_: SecurityException) {
                // Permission may have been revoked; still close the GATT client below.
            }
            try {
                old.close()
            } catch (_: SecurityException) {
                // Best effort close.
            }
        }
    }

    private fun failAndClose(notifyDisconnected: Boolean) {
        if (closed) return
        closed = true
        retryTimer?.cancel()
        retryTimer = null
        closeCurrentGatt()
        onClosed(this)
        if (notifyDisconnected) {
            callbacks.onDisconnected()
        }
    }

    companion object {
        const val GATT_SUCCESS = 0
        const val GATT_ERROR_133 = 133
        const val DEFAULT_MTU = 23
        const val REQUESTED_MTU = 517
        const val ATT_OVERHEAD = 3
        const val MIN_PAYLOAD_SIZE = 20
        const val MAX_STATUS_133_RETRIES = 2
        const val STATUS_133_RETRY_DELAY_MILLIS = 500L
        const val MTU_TIMEOUT_MILLIS = 5_000L
        const val OP_TIMEOUT_MILLIS = 5_000L

        private const val FFF4 = DjiDevice.FFF4_UUID
        private const val FFF5 = DjiDevice.FFF5_UUID
        private const val CCCD = DjiDevice.CCCD_UUID
        val ENABLE_NOTIFICATION_VALUE = byteArrayOf(0x01, 0x00)
    }
}
