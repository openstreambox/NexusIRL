// Port of Moblin/Various/Model/ModelDjiDevice.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevice
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceUrlType
import java.util.UUID

/** Live runtime view of one configured DJI camera. */
data class DjiDeviceRuntimeStatus(val state: DjiDeviceState = DjiDeviceState.IDLE, val batteryPercentage: Int? = null)

/** Aggregated status for the top-right badge, remote control and chat-bot battery warning. */
data class DjiDevicesStatusSummary(val text: String, val ok: Boolean, val lowBatteryEntries: List<String>)

/**
 * Upstream `formatDeviceStatus` for DJI cameras: `<name>🔋<pct>%` (> 10%), `<name>🪫<pct>%` (<= 10%),
 * or `<name>` when battery is not yet reported.
 */
fun formatDjiDeviceStatus(name: String, batteryPercentage: Int?): Pair<String, Boolean> {
    if (batteryPercentage == null) {
        return name to true
    }
    return if (batteryPercentage <= 10) {
        "$name\uD83E\uDEAB$batteryPercentage%" to false
    } else {
        "$name\uD83D\uDD0B$batteryPercentage%" to true
    }
}

/**
 * Coordinates DJI camera sessions and Moblin's restart rules without Android dependencies:
 * - 45 s without the RTMP server receiving the stream -> error toast + restart (if enabled) or stop.
 * - 3 s retry when the automatic server RTMP URL is temporarily unavailable.
 * - 5 s restart delay after a lost RTMP ingest stream.
 * - Custom URLs: stop the 45 s timer once BLE reaches [DjiDeviceState.STREAMING]; never auto-restart.
 * - [markDjiIsStreamingIfNeeded]: stops the 45 s timer when the target RTMP server stream connects.
 */
class DjiStreamCoordinator(
    private val transport: DjiBleTransport,
    private val scheduler: DjiScheduler,
    private val devicesProvider: () -> List<SettingsDjiDevice>,
    private val resolveStartInputs: (SettingsDjiDevice) -> ResolvedInputs?,
    private val setDeviceStarted: (UUID, Boolean) -> Unit,
    private val onToast: (String) -> Unit,
    private val onRuntimeChanged: (Map<UUID, DjiDeviceRuntimeStatus>) -> Unit,
    private val log: (String) -> Unit = {},
) {
    /** Plain-text credentials resolved in memory only; never persisted or logged. */
    data class ResolvedInputs(val wifiPassword: String, val rtmpUrl: String?)

    private val devices = LinkedHashMap<UUID, DjiDevice>()
    private val restartTimers = HashMap<UUID, DjiTimerHandle>()
    private val statuses = LinkedHashMap<UUID, DjiDeviceRuntimeStatus>()

    private val delegate = object : DjiDeviceDelegate {
        override fun onStateChanged(device: DjiDevice, state: DjiDeviceState) {
            val id = deviceIdFor(device) ?: return
            val settings = findSettings(id)
            updateStatus(id, state, device.batteryPercentage)
            if (settings == null) {
                return
            }
            when (state) {
                DjiDeviceState.CONNECTING -> {
                    startNoPictureTimer(id)
                    onToast("Connecting to DJI device ${settings.name}")
                }
                DjiDeviceState.STREAMING -> {
                    if (settings.rtmpUrlType == SettingsDjiDeviceUrlType.CUSTOM) {
                        cancelRestartTimer(id)
                        onToast("DJI device ${settings.name} streaming to custom URL")
                    }
                }
                DjiDeviceState.WIFI_SETUP_FAILED -> {
                    onToast("WiFi setup failed for DJI device ${settings.name}. Please check the WiFi settings")
                }
                else -> Unit
            }
        }

        override fun onBatteryChanged(device: DjiDevice, batteryPercentage: Int?) {
            val id = deviceIdFor(device) ?: return
            updateStatus(id, device.state, batteryPercentage)
        }
    }

    fun startDevice(deviceId: UUID) {
        val settings = findSettings(deviceId) ?: return
        if (DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) == null) {
            return
        }
        val djiDevice = devices.getOrPut(deviceId) {
            DjiDevice(transport, scheduler, log).also { it.delegate = delegate }
        }
        setDeviceStarted(deviceId, true)
        startInternal(djiDevice, settings.copy(isStarted = true))
    }

    fun stopDevice(deviceId: UUID) {
        setDeviceStarted(deviceId, false)
        cancelRestartTimer(deviceId)
        devices[deviceId]?.stopLiveStream()
    }

    fun removeDevice(deviceId: UUID) {
        cancelRestartTimer(deviceId)
        devices.remove(deviceId)?.stopLiveStream()
        if (statuses.remove(deviceId) != null) {
            publishRuntime()
        }
    }

    /** Stops every active session (e.g. Bluetooth disabled or device removed on settings import). */
    fun stopAllWithoutChangingSettings() {
        for (id in restartTimers.keys.toList()) {
            cancelRestartTimer(id)
        }
        for (device in devices.values.toList()) {
            device.stopLiveStream()
        }
    }

    /** Upstream `reloadDjiDevicesAfterSettingsImport`: stop removed devices, then auto-start if permitted. */
    fun reconcileAfterSettingsImport(canAutoStart: Boolean) {
        val currentIds = devicesProvider().map { it.id }.toSet()
        for (id in devices.keys.toList()) {
            if (id !in currentIds) {
                removeDevice(id)
            }
        }
        if (canAutoStart) {
            autoStartDevices()
        }
    }

    /** Upstream `autoStartDjiDevices`: only starts devices already marked started and paired on Android. */
    fun autoStartDevices() {
        for (settings in devicesProvider()) {
            if (settings.isStarted && DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) != null) {
                startDevice(settings.id)
            }
        }
    }

    /** Upstream `markDjiIsStreamingIfNeeded`: stops the 45 s timer once the RTMP server receives video. */
    fun markDjiIsStreamingIfNeeded(rtmpServerStreamId: UUID) {
        for (settings in devicesProvider()) {
            if (settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER && settings.serverRtmpStreamId == rtmpServerStreamId) {
                cancelRestartTimer(settings.id)
            }
        }
    }

    /** Upstream `stopRtmpServerStream` -> `restartDjiLiveStreamIfNeededAfterDelay` (5 s). */
    fun onRtmpStreamDisconnected(rtmpServerStreamId: UUID) {
        for (settings in devicesProvider()) {
            if (
                settings.isStarted &&
                settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER &&
                settings.serverRtmpStreamId == rtmpServerStreamId
            ) {
                startRestartTimer(settings.id, LOST_INGEST_RESTART_MILLIS)
            }
        }
    }

    /** True if any device is actively running (connecting, streaming, stopping, or waiting to restart). */
    fun hasActiveSessions(): Boolean =
        devices.values.any { it.state != DjiDeviceState.IDLE && it.state != DjiDeviceState.WIFI_SETUP_FAILED } ||
            restartTimers.isNotEmpty()

    /** Aggregated status of all currently streaming DJI devices (upstream `updateDjiDevicesStatus`). */
    fun statusSummary(): DjiDevicesStatusSummary {
        val parts = mutableListOf<String>()
        val lowBattery = mutableListOf<String>()
        var allOk = true
        for (settings in devicesProvider()) {
            val djiDevice = devices[settings.id] ?: continue
            if (djiDevice.state != DjiDeviceState.STREAMING) {
                continue
            }
            val (formatted, ok) = formatDjiDeviceStatus(settings.name, djiDevice.batteryPercentage)
            parts += formatted
            if (!ok) {
                allOk = false
                lowBattery += formatted
            }
        }
        return DjiDevicesStatusSummary(
            text = parts.joinToString(", "),
            ok = allOk,
            lowBatteryEntries = lowBattery,
        )
    }

    fun runtimeStatus(deviceId: UUID): DjiDeviceRuntimeStatus = statuses[deviceId] ?: DjiDeviceRuntimeStatus()

    private fun startInternal(djiDevice: DjiDevice, settings: SettingsDjiDevice) {
        val address = DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) ?: return
        val inputs = resolveStartInputs(settings) ?: return
        val rtmpUrl = inputs.rtmpUrl?.takeIf { it.isNotEmpty() }
        if (rtmpUrl != null) {
            djiDevice.startLiveStream(
                DjiStartConfig(
                    wifiSsid = settings.wifiSsid,
                    wifiPassword = inputs.wifiPassword,
                    rtmpUrl = rtmpUrl,
                    resolution = settings.resolution,
                    fps = settings.fps,
                    bitrate = settings.bitrate,
                    videoCodec = settings.videoCodec,
                    imageStabilization = settings.imageStabilization,
                    address = address,
                    model = settings.model,
                ),
            )
            startNoPictureTimer(settings.id)
        } else {
            startRestartTimer(settings.id, RETRY_NO_URL_MILLIS)
        }
    }

    private fun startNoPictureTimer(deviceId: UUID) {
        cancelRestartTimer(deviceId)
        restartTimers[deviceId] = scheduler.schedule(NO_PICTURE_TIMEOUT_MILLIS) {
            restartTimers.remove(deviceId)
            val settings = findSettings(deviceId) ?: return@schedule
            onToast("Failed to start live stream from DJI device ${settings.name}")
            restartIfNeeded(deviceId)
        }
    }

    private fun startRestartTimer(deviceId: UUID, delayMillis: Long) {
        cancelRestartTimer(deviceId)
        restartTimers[deviceId] = scheduler.schedule(delayMillis) {
            restartTimers.remove(deviceId)
            restartIfNeeded(deviceId)
        }
    }

    private fun cancelRestartTimer(deviceId: UUID) {
        restartTimers.remove(deviceId)?.cancel()
    }

    private fun restartIfNeeded(deviceId: UUID) {
        val settings = findSettings(deviceId) ?: return
        when (settings.rtmpUrlType) {
            SettingsDjiDeviceUrlType.SERVER -> {
                if (!settings.autoRestartStream) {
                    stopDevice(deviceId)
                    return
                }
            }
            SettingsDjiDeviceUrlType.CUSTOM -> return
        }
        val djiDevice = devices[deviceId] ?: return
        if (!settings.isStarted) {
            return
        }
        startInternal(djiDevice, settings)
    }

    private fun findSettings(deviceId: UUID): SettingsDjiDevice? = devicesProvider().firstOrNull { it.id == deviceId }

    private fun deviceIdFor(device: DjiDevice): UUID? = devices.entries.firstOrNull { it.value === device }?.key

    private fun updateStatus(deviceId: UUID, state: DjiDeviceState, batteryPercentage: Int?) {
        val next = DjiDeviceRuntimeStatus(state = state, batteryPercentage = batteryPercentage)
        if (statuses[deviceId] != next) {
            statuses[deviceId] = next
            publishRuntime()
        }
    }

    private fun publishRuntime() {
        onRuntimeChanged(statuses.toMap())
    }

    companion object {
        const val NO_PICTURE_TIMEOUT_MILLIS = 45_000L
        const val LOST_INGEST_RESTART_MILLIS = 5_000L
        const val RETRY_NO_URL_MILLIS = 3_000L
    }
}
