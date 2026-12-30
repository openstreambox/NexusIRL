package io.github.mesmerize08.nexusirl.dji

import java.util.Locale

/** Discovered GATT characteristic metadata needed for serialized notify/indicate setup. */
internal data class DjiGattCharacteristicInfo(
    val uuid: String,
    val supportsNotify: Boolean = false,
    val supportsIndicate: Boolean = false,
    val hasCccd: Boolean = false,
)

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

    fun onServicesDiscovered(status: Int, characteristics: List<DjiGattCharacteristicInfo>)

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
 * - Retries initial connect GATT status 133 (up to [MAX_STATUS_133_RETRIES]) after invalidating
 *   the closed generation and closing the old GATT.
 * - Requests MTU 517 after connecting before service discovery; splits long writes by `max(mtu - 3, 20)`.
 * - Subscribes serially to every characteristic supporting notify or indicate with the right CCCD
 *   value (`0x01, 0x00` for notify; `0x02, 0x00` for indicate). Only FFF4 is mandatory and decides
 *   readiness; failures on other characteristics are logged and skipped. An optional write that is
 *   never answered keeps the Android GATT busy, so the session reconnects without it.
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
        data class EnableNotify(val characteristicUuid: String, val cccdValue: ByteArray, val mandatory: Boolean) : GattOp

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
    private var discoveredChars: List<DjiGattCharacteristicInfo> = emptyList()
    private val queue = ArrayDeque<GattOp>()
    private var inFlight: GattOp? = null
    private var notifiedReady = false
    private val silentSubscriptions = mutableSetOf<String>()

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
        val byUuid = LinkedHashMap<String, DjiGattCharacteristicInfo>()
        for (info in discoveredChars) {
            byUuid.putIfAbsent(info.uuid.lowercase(Locale.ROOT), info.copy(uuid = info.uuid.lowercase(Locale.ROOT)))
        }
        val fff4 = byUuid[FFF4]
        val hasFff5 = FFF5 in byUuid
        val fff4Subscribable = fff4 != null && (fff4.supportsNotify || fff4.supportsIndicate) && fff4.hasCccd
        if (!fff4Subscribable || !hasFff5) {
            log("dji-gatt: Missing subscribable FFF4 or writable FFF5 characteristic")
            failAndClose(notifyDisconnected = true)
            return
        }
        // Subscribe to optional notify/indicate characteristics first (best-effort), then mandatory
        // FFF4 last so every working subscription is active before FFF4 signals readiness.
        // Each unanswered one costs a reconnect, so after a few only FFF4 is left.
        val optionalSubs = byUuid.values.filter { info ->
            silentSubscriptions.size < MAX_SILENT_SUBSCRIPTIONS &&
                info.uuid !in silentSubscriptions &&
                info.uuid != FFF4 &&
                info.hasCccd &&
                (info.supportsNotify || info.supportsIndicate)
        }
        for (info in optionalSubs) {
            val cccdValue = if (info.supportsNotify) ENABLE_NOTIFICATION_VALUE else ENABLE_INDICATION_VALUE
            enqueue(GattOp.EnableNotify(info.uuid, cccdValue, mandatory = false))
        }
        val fff4Cccd = if (fff4.supportsNotify) ENABLE_NOTIFICATION_VALUE else ENABLE_INDICATION_VALUE
        enqueue(GattOp.EnableNotify(FFF4, fff4Cccd, mandatory = true))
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

            override fun onServicesDiscovered(status: Int, characteristics: List<DjiGattCharacteristicInfo>) {
                postMain { handleServicesDiscovered(owner, status, characteristics) }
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
            reopenGattAfterDelay()
            return
        }
        log("dji-gatt: Disconnected (status=$status)")
        failAndClose(notifyDisconnected = true)
    }

    private fun reopenGattAfterDelay() {
        // closeCurrentGatt increments gattGeneration before closing so late callbacks cannot abort the retry.
        closeCurrentGatt()
        retryTimer?.cancel()
        retryTimer = scheduler.schedule(RECONNECT_DELAY_MILLIS) {
            retryTimer = null
            if (!closed) {
                openGatt()
            }
        }
    }

    private fun reconnectWithoutSubscription(characteristicUuid: String) {
        silentSubscriptions += characteristicUuid
        everConnected = false
        connectRetries = 0
        negotiatedMtu = DEFAULT_MTU
        discoveredChars = emptyList()
        reopenGattAfterDelay()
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

    private fun handleServicesDiscovered(owner: Long, status: Int, characteristics: List<DjiGattCharacteristicInfo>) {
        if (closed || owner != gattGeneration) return
        if (status != GATT_SUCCESS) {
            log("dji-gatt: Service discovery failed (status=$status)")
            failAndClose(notifyDisconnected = true)
            return
        }
        discoveredChars = characteristics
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
            if (current.mandatory) {
                log("dji-gatt: Mandatory CCCD write failed for ${current.characteristicUuid} (status=$status)")
                failAndClose(notifyDisconnected = true)
                return
            }
            log("dji-gatt: Optional CCCD write failed for ${current.characteristicUuid} (status=$status), skipping")
            if (!closed) {
                pumpQueue()
            }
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
        callbacks.onNotification(characteristicUuid.lowercase(Locale.ROOT), value)
    }

    private fun enqueue(op: GattOp) {
        if (closed) return
        queue.addLast(op)
        if (inFlight == null) {
            pumpQueue()
        }
    }

    private fun pumpQueue() {
        while (!closed && inFlight == null) {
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
                        runGattCall { current.writeDescriptor(next.characteristicUuid, CCCD, next.cccdValue) }
                    }
                }
                is GattOp.WriteNoResponse -> runGattCall {
                    current.writeCharacteristicNoResponse(next.characteristicUuid, next.chunk)
                }
            }
            if (closed) return
            if (!started) {
                inFlight = null
                if (next is GattOp.EnableNotify && !next.mandatory) {
                    log("dji-gatt: Optional notification setup failed for ${next.characteristicUuid}, skipping")
                    continue
                }
                log("dji-gatt: Failed to start queued GATT operation")
                failAndClose(notifyDisconnected = true)
                return
            }
            opTimer?.cancel()
            opTimer = scheduler.schedule(OP_TIMEOUT_MILLIS) {
                if (!closed && owner == gattGeneration && inFlight === next) {
                    opTimer = null
                    inFlight = null
                    if (next is GattOp.EnableNotify && !next.mandatory) {
                        log("dji-gatt: Optional CCCD write timed out for ${next.characteristicUuid}, reconnecting without it")
                        reconnectWithoutSubscription(next.characteristicUuid)
                    } else {
                        log("dji-gatt: GATT operation timed out")
                        failAndClose(notifyDisconnected = true)
                    }
                }
            }
            return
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
        gattGeneration += 1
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
        const val RECONNECT_DELAY_MILLIS = 500L
        const val MAX_SILENT_SUBSCRIPTIONS = 2
        const val MTU_TIMEOUT_MILLIS = 5_000L
        const val OP_TIMEOUT_MILLIS = 5_000L

        private const val FFF4 = DjiDevice.FFF4_UUID
        private const val FFF5 = DjiDevice.FFF5_UUID
        private const val CCCD = DjiDevice.CCCD_UUID
        val ENABLE_NOTIFICATION_VALUE = byteArrayOf(0x01, 0x00)
        val ENABLE_INDICATION_VALUE = byteArrayOf(0x02, 0x00)
    }
}
