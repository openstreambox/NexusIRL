// Port of Moblin/Integrations/Dji/DjiDevice/DjiDevice.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceImageStabilization
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceResolution
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceVideoCodec

/** Upstream `DjiDeviceState`. */
enum class DjiDeviceState {
    IDLE,
    DISCOVERING,
    CONNECTING,
    CHECKING_IF_PAIRED,
    PAIRING,
    CLEANING_UP,
    PREPARING_STREAM,
    SETTING_UP_WIFI,
    WIFI_SETUP_FAILED,
    CONFIGURING,
    STARTING_STREAM,
    STREAMING,
    STOPPING_STREAM,
}

interface DjiDeviceDelegate {
    fun onStateChanged(device: DjiDevice, state: DjiDeviceState)

    fun onBatteryChanged(device: DjiDevice, batteryPercentage: Int?) {}
}

/** Reason a [DjiStartConfig] cannot be encoded into a valid DJI BLE frame (max 255 bytes). */
enum class DjiStartConfigError {
    WIFI_FRAME_TOO_LONG,
    START_STREAM_FRAME_TOO_LONG,
}

/** Parameters needed to start a DJI camera live stream over BLE. */
data class DjiStartConfig(
    val wifiSsid: String,
    val wifiPassword: String,
    val rtmpUrl: String,
    val resolution: SettingsDjiDeviceResolution,
    val fps: Int,
    val bitrate: Long,
    val videoCodec: SettingsDjiDeviceVideoCodec,
    val imageStabilization: SettingsDjiDeviceImageStabilization,
    val address: String,
    val model: SettingsDjiDeviceModel,
)

/**
 * Pure state machine for controlling a DJI camera over BLE, talking only to [DjiBleTransport] and
 * [DjiScheduler]. Never logs Wi-Fi credentials, RTMP URLs or raw frame payloads.
 *
 * Call all methods and deliver all [DjiBleCallbacks] on one serialized thread (main looper on Android).
 */
class DjiDevice(private val transport: DjiBleTransport, private val scheduler: DjiScheduler, private val log: (String) -> Unit = {}) {
    private var config: DjiStartConfig? = null
    private var connection: DjiBleConnection? = null
    private var readyForWrites = false
    private var generation = 0L
    private var startStreamingTimer: DjiTimerHandle? = null
    private var stopStreamingTimer: DjiTimerHandle? = null
    private val assemblers = HashMap<String, DjiFrameAssembler>()

    var state: DjiDeviceState = DjiDeviceState.IDLE
        private set

    var batteryPercentage: Int? = null
        private set

    var delegate: DjiDeviceDelegate? = null

    fun startLiveStream(config: DjiStartConfig) {
        val configError = validateStartConfig(config)
        if (configError != null) {
            log("dji-device: Refusing start for ${config.model.rawValue}: $configError")
            reset()
            return
        }
        log("dji-device: Start live stream for ${config.model.rawValue}")
        this.config = config
        reset()
        startStartStreamingTimer()
        setState(DjiDeviceState.DISCOVERING)
        val owner = generation
        val callbacks = object : DjiBleCallbacks {
            override fun onConnecting() {
                if (owner != generation) return
                startStartStreamingTimer()
                setState(DjiDeviceState.CONNECTING)
            }

            override fun onConnected() {
                if (owner != generation) return
                // The transport may have reconnected; bytes of the old link must not reach the new one.
                assemblers.clear()
                connection?.discoverServices()
            }

            override fun onServicesDiscovered() {
                if (owner != generation) return
                connection?.enableNotifications()
            }

            override fun onNotificationsEnabled() {
                if (owner != generation || state != DjiDeviceState.CONNECTING) return
                readyForWrites = true
                val payload = DjiPairMessagePayload(PAIR_PIN_CODE)
                setState(DjiDeviceState.CHECKING_IF_PAIRED)
                writeMessage(
                    DjiMessage(
                        target = PAIR_TARGET,
                        id = PAIR_TRANSACTION_ID,
                        type = PAIR_TYPE,
                        payload = payload.encode(),
                    ),
                )
            }

            override fun onNotification(characteristicUuid: String, data: ByteArray) {
                if (owner != generation) return
                val assembler = assemblers.getOrPut(characteristicUuid) { DjiFrameAssembler() }
                val messages = assembler.feed(data)
                for (message in messages) {
                    handleMessage(message)
                    if (owner != generation) return
                }
            }

            override fun onDisconnected() {
                if (owner != generation) return
                reset()
            }
        }
        val created = transport.create(config.address, callbacks)
        if (created == null) {
            reset()
            return
        }
        connection = created
        created.connect()
    }

    fun stopLiveStream() {
        if (state == DjiDeviceState.IDLE) {
            return
        }
        log("dji-device: Stop live stream")
        stopStartStreamingTimer()
        if (!readyForWrites || connection == null) {
            reset()
            return
        }
        startStopStreamingTimer()
        setState(DjiDeviceState.STOPPING_STREAM)
        sendStopStream()
    }

    private fun reset() {
        generation += 1
        stopStartStreamingTimer()
        stopStopStreamingTimer()
        val oldConnection = connection
        connection = null
        readyForWrites = false
        assemblers.clear()
        oldConnection?.disconnect()
        if (batteryPercentage != null) {
            batteryPercentage = null
            delegate?.onBatteryChanged(this, null)
        }
        setState(DjiDeviceState.IDLE)
    }

    private fun startStartStreamingTimer() {
        stopStartStreamingTimer()
        val owner = generation
        startStreamingTimer = scheduler.schedule(START_STREAMING_TIMEOUT_MILLIS) {
            if (owner == generation) {
                reset()
            }
        }
    }

    private fun stopStartStreamingTimer() {
        startStreamingTimer?.cancel()
        startStreamingTimer = null
    }

    private fun startStopStreamingTimer() {
        stopStopStreamingTimer()
        val owner = generation
        stopStreamingTimer = scheduler.schedule(STOP_STREAMING_TIMEOUT_MILLIS) {
            if (owner == generation) {
                reset()
            }
        }
    }

    private fun stopStopStreamingTimer() {
        stopStreamingTimer?.cancel()
        stopStreamingTimer = null
    }

    private fun setState(newState: DjiDeviceState) {
        if (newState == state) {
            return
        }
        log("dji-device: State change $state -> $newState")
        state = newState
        delegate?.onStateChanged(this, newState)
    }

    private fun handleMessage(message: DjiMessage) {
        when (state) {
            DjiDeviceState.CHECKING_IF_PAIRED -> processCheckingIfPaired(message)
            DjiDeviceState.PAIRING -> processPairing()
            DjiDeviceState.CLEANING_UP -> processCleaningUp(message)
            DjiDeviceState.PREPARING_STREAM -> processPreparingStream(message)
            DjiDeviceState.SETTING_UP_WIFI -> processSettingUpWifi(message)
            DjiDeviceState.CONFIGURING -> processConfiguring(message)
            DjiDeviceState.STARTING_STREAM -> processStartingStream(message)
            DjiDeviceState.STREAMING -> processStreaming(message)
            DjiDeviceState.STOPPING_STREAM -> processStoppingStream(message)
            DjiDeviceState.CONNECTING -> Unit
            else -> log("dji-device: Received message in unexpected state $state")
        }
    }

    private fun sendStopStream() {
        writeMessage(
            DjiMessage(
                target = STOP_STREAMING_TARGET,
                id = STOP_STREAMING_TRANSACTION_ID,
                type = STOP_STREAMING_TYPE,
                payload = DjiStopStreamingMessagePayload().encode(),
            ),
        )
    }

    private fun processCheckingIfPaired(response: DjiMessage) {
        if (response.id != PAIR_TRANSACTION_ID) {
            return
        }
        if (response.payload.contentEquals(ALREADY_PAIRED_PAYLOAD)) {
            processPairing()
        } else {
            setState(DjiDeviceState.PAIRING)
        }
    }

    private fun processPairing() {
        setState(DjiDeviceState.CLEANING_UP)
        sendStopStream()
    }

    private fun processCleaningUp(response: DjiMessage) {
        if (response.id != STOP_STREAMING_TRANSACTION_ID) {
            return
        }
        setState(DjiDeviceState.PREPARING_STREAM)
        writeMessage(
            DjiMessage(
                target = PREPARING_TO_LIVESTREAM_TARGET,
                id = PREPARING_TO_LIVESTREAM_TRANSACTION_ID,
                type = PREPARING_TO_LIVESTREAM_TYPE,
                payload = DjiPreparingToLivestreamMessagePayload().encode(),
            ),
        )
    }

    private fun processPreparingStream(response: DjiMessage) {
        val current = config ?: return
        if (response.id != PREPARING_TO_LIVESTREAM_TRANSACTION_ID) {
            return
        }
        val payload = DjiSetupWifiMessagePayload(current.wifiSsid, current.wifiPassword)
        setState(DjiDeviceState.SETTING_UP_WIFI)
        writeMessage(
            DjiMessage(
                target = SETUP_WIFI_TARGET,
                id = SETUP_WIFI_TRANSACTION_ID,
                type = SETUP_WIFI_TYPE,
                payload = payload.encode(),
            ),
        )
    }

    private fun processSettingUpWifi(response: DjiMessage) {
        val current = config ?: return
        if (response.id != SETUP_WIFI_TRANSACTION_ID) {
            return
        }
        if (!response.payload.contentEquals(WIFI_OK_PAYLOAD)) {
            reset()
            setState(DjiDeviceState.WIFI_SETUP_FAILED)
            return
        }
        when (current.model) {
            SettingsDjiDeviceModel.OSMO_ACTION_2,
            SettingsDjiDeviceModel.OSMO_ACTION_3,
            SettingsDjiDeviceModel.OSMO_POCKET_3,
            SettingsDjiDeviceModel.OSMO_POCKET_4,
            SettingsDjiDeviceModel.OSMO_POCKET_4_PRO,
            SettingsDjiDeviceModel.UNKNOWN,
            -> sendStartStreaming(current)
            SettingsDjiDeviceModel.OSMO_ACTION_4,
            SettingsDjiDeviceModel.OSMO_ACTION_6,
            -> {
                val payload = DjiConfigureMessagePayload(current.imageStabilization, oa5 = false)
                setState(DjiDeviceState.CONFIGURING)
                writeMessage(
                    DjiMessage(
                        target = CONFIGURE_TARGET,
                        id = CONFIGURE_TRANSACTION_ID,
                        type = CONFIGURE_TYPE,
                        payload = payload.encode(),
                    ),
                )
            }
            SettingsDjiDeviceModel.OSMO_ACTION_5_PRO,
            SettingsDjiDeviceModel.OSMO_360,
            -> {
                val payload = DjiConfigureMessagePayload(current.imageStabilization, oa5 = true)
                setState(DjiDeviceState.CONFIGURING)
                writeMessage(
                    DjiMessage(
                        target = CONFIGURE_TARGET,
                        id = CONFIGURE_TRANSACTION_ID,
                        type = CONFIGURE_TYPE,
                        payload = payload.encode(),
                    ),
                )
            }
        }
    }

    private fun processConfiguring(response: DjiMessage) {
        val current = config ?: return
        if (response.id != CONFIGURE_TRANSACTION_ID) {
            return
        }
        sendStartStreaming(current)
    }

    private fun sendStartStreaming(current: DjiStartConfig) {
        val payload = buildStartStreamingPayload(current)
        setState(DjiDeviceState.STARTING_STREAM)
        writeMessage(
            DjiMessage(
                target = START_STREAMING_TARGET,
                id = START_STREAMING_TRANSACTION_ID,
                type = START_STREAMING_TYPE,
                payload = payload,
            ),
        )
        if (current.model.hasNewProtocol()) {
            writeMessage(
                DjiMessage(
                    target = STOP_STREAMING_TARGET,
                    id = STOP_STREAMING_TRANSACTION_ID,
                    type = STOP_STREAMING_TYPE,
                    payload = DjiConfirmStartStreamingMessagePayload().encode(),
                ),
            )
        }
    }

    private fun processStartingStream(response: DjiMessage) {
        if (response.id != START_STREAMING_TRANSACTION_ID) {
            return
        }
        setState(DjiDeviceState.STREAMING)
        stopStartStreamingTimer()
    }

    private fun processStreaming(message: DjiMessage) {
        if (message.type == STATUS_TYPE) {
            DjiStatusMessagePayload.decode(message.payload)?.let { status ->
                if (batteryPercentage != status.batteryPercentage) {
                    batteryPercentage = status.batteryPercentage
                    delegate?.onBatteryChanged(this, status.batteryPercentage)
                }
            }
        }
    }

    private fun processStoppingStream(response: DjiMessage) {
        if (response.id != STOP_STREAMING_TRANSACTION_ID) {
            return
        }
        reset()
    }

    private fun writeMessage(message: DjiMessage) {
        if (!readyForWrites) {
            return
        }
        connection?.write(message.encode())
    }

    companion object {
        const val START_STREAMING_TIMEOUT_MILLIS = 60_000L
        const val STOP_STREAMING_TIMEOUT_MILLIS = 10_000L

        const val PAIR_TRANSACTION_ID = 0x8092
        const val STOP_STREAMING_TRANSACTION_ID = 0xEAC8
        const val PREPARING_TO_LIVESTREAM_TRANSACTION_ID = 0x8C12
        const val SETUP_WIFI_TRANSACTION_ID = 0x8C19
        const val START_STREAMING_TRANSACTION_ID = 0x8C2C
        const val CONFIGURE_TRANSACTION_ID = 0x8C2D

        const val PAIR_TARGET = 0x0702
        const val STOP_STREAMING_TARGET = 0x0802
        const val PREPARING_TO_LIVESTREAM_TARGET = 0x0802
        const val SETUP_WIFI_TARGET = 0x0702
        const val CONFIGURE_TARGET = 0x0102
        const val START_STREAMING_TARGET = 0x0802

        const val PAIR_TYPE = 0x450740
        const val STOP_STREAMING_TYPE = 0x8E0240
        const val PREPARING_TO_LIVESTREAM_TYPE = 0xE10240
        const val SETUP_WIFI_TYPE = 0x470740
        const val CONFIGURE_TYPE = 0x8E0240
        const val START_STREAMING_TYPE = 0x780840
        const val STATUS_TYPE = 0x020D00

        const val PAIR_PIN_CODE = "mbln"
        const val FFF4_UUID = "0000fff4-0000-1000-8000-00805f9b34fb"
        const val FFF5_UUID = "0000fff5-0000-1000-8000-00805f9b34fb"
        const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

        private val ALREADY_PAIRED_PAYLOAD = byteArrayOf(0x00, 0x01)
        private val WIFI_OK_PAYLOAD = byteArrayOf(0x00, 0x00)

        /**
         * Verifies that the variable-length Wi-Fi setup and start-streaming frames fit within the
         * 255-byte DJI DUML 1-byte length header. Returns null when valid.
         */
        fun validateStartConfig(config: DjiStartConfig): DjiStartConfigError? {
            if (isWifiTooLong(config.wifiSsid, config.wifiPassword)) {
                return DjiStartConfigError.WIFI_FRAME_TOO_LONG
            }
            val startSize = try {
                DjiMessage.MIN_LENGTH + buildStartStreamingPayload(config).size
            } catch (_: DjiMessageException) {
                return DjiStartConfigError.START_STREAM_FRAME_TOO_LONG
            }
            if (startSize > DjiMessage.MAX_LENGTH) {
                return DjiStartConfigError.START_STREAM_FRAME_TOO_LONG
            }
            return null
        }

        fun isWifiTooLong(wifiSsid: String, wifiPassword: String): Boolean {
            val size = try {
                DjiMessage.MIN_LENGTH + DjiSetupWifiMessagePayload(wifiSsid, wifiPassword).encode().size
            } catch (_: DjiMessageException) {
                return true
            }
            return size > DjiMessage.MAX_LENGTH
        }

        fun isStartUrlTooLong(model: SettingsDjiDeviceModel, videoCodec: SettingsDjiDeviceVideoCodec, rtmpUrl: String): Boolean {
            val dummy = DjiStartConfig(
                wifiSsid = "",
                wifiPassword = "",
                rtmpUrl = rtmpUrl,
                resolution = SettingsDjiDeviceResolution.R1080P,
                fps = 30,
                bitrate = 6_000_000L,
                videoCodec = videoCodec,
                imageStabilization = SettingsDjiDeviceImageStabilization.OFF,
                address = "",
                model = model,
            )
            val size = try {
                DjiMessage.MIN_LENGTH + buildStartStreamingPayload(dummy).size
            } catch (_: DjiMessageException) {
                return true
            }
            return size > DjiMessage.MAX_LENGTH
        }

        private fun buildStartStreamingPayload(current: DjiStartConfig): ByteArray {
            val bitrateKbps = ((current.bitrate / 1000L) and 0xFFFFL).toInt()
            return when (current.model) {
                SettingsDjiDeviceModel.OSMO_POCKET_4,
                SettingsDjiDeviceModel.OSMO_POCKET_4_PRO,
                -> DjiStartStreamingMessagePayload2(
                    rtmpUrl = current.rtmpUrl,
                    resolution = current.resolution,
                    fps = current.fps,
                    bitrateKbps = bitrateKbps,
                    codec = current.videoCodec.toDjiCodec(),
                    enhancedRtmp = current.videoCodec.toDjiEnhancedRtmp(),
                    middle = DjiStartStreamingMessagePayload2.OSMO_POCKET_4_MIDDLE,
                ).encode()
                SettingsDjiDeviceModel.OSMO_ACTION_6 -> DjiStartStreamingMessagePayload2(
                    rtmpUrl = current.rtmpUrl,
                    resolution = current.resolution,
                    fps = current.fps,
                    bitrateKbps = bitrateKbps,
                    codec = current.videoCodec.toDjiCodec(),
                    enhancedRtmp = current.videoCodec.toDjiEnhancedRtmp(),
                    middle = DjiStartStreamingMessagePayload2.OSMO_ACTION_6_MIDDLE,
                ).encode()
                else -> DjiStartStreamingMessagePayload(
                    rtmpUrl = current.rtmpUrl,
                    resolution = current.resolution,
                    fps = current.fps,
                    bitrateKbps = bitrateKbps,
                ).encode()
            }
        }
    }
}
