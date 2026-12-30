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

/** Prerequisites needed to attempt a DJI BLE start or retry. */
enum class DjiStartPrerequisite {
    READY,
    BLUETOOTH_UNAVAILABLE,
    PERMISSION_MISSING,
    TARGET_STREAM_MISSING,
}

/**
 * Coordinates DJI camera sessions and Moblin's restart rules without Android dependencies:
 * - 45 s without the RTMP server receiving the stream -> error toast + restart (if enabled) or stop.
 * - 3 s retry when the automatic server RTMP URL is temporarily unavailable (while the chosen
 *   server stream exists).
 * - 5 s restart delay after a lost RTMP ingest stream or when the RTMP server resumes listening
 *   without a publisher for a started server camera.
 * - Retries suspend while Bluetooth is off, connect permission is missing or the chosen RTMP stream
 *   no longer exists, and resume when those prerequisites return.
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
    private val checkStartPrerequisite: (SettingsDjiDevice) -> DjiStartPrerequisite = { DjiStartPrerequisite.READY },
    private val log: (String) -> Unit = {},
) {
    /** Plain-text credentials resolved in memory only; never persisted or logged. */
    data class ResolvedInputs(val wifiPassword: String, val rtmpUrl: String?)

    private data class ActiveSessionSnapshot(
        val config: DjiStartConfig,
        val rtmpUrlType: SettingsDjiDeviceUrlType,
        val serverRtmpStreamId: UUID?,
    )

    private val devices = LinkedHashMap<UUID, DjiDevice>()
    private val restartTimers = HashMap<UUID, DjiTimerHandle>()
    private val statuses = LinkedHashMap<UUID, DjiDeviceRuntimeStatus>()
    private val activeSnapshots = HashMap<UUID, ActiveSessionSnapshot>()
    private val suspendedDevices = LinkedHashSet<UUID>()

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
        suspendedDevices.remove(deviceId)
        val djiDevice = devices.getOrPut(deviceId) {
            DjiDevice(transport, scheduler, log).also { it.delegate = delegate }
        }
        setDeviceStarted(deviceId, true)
        startInternal(djiDevice, settings.copy(isStarted = true))
    }

    fun stopDevice(deviceId: UUID) {
        setDeviceStarted(deviceId, false)
        stopTrackedSession(deviceId)
    }

    fun removeDevice(deviceId: UUID) {
        cancelRestartTimer(deviceId)
        suspendedDevices.remove(deviceId)
        activeSnapshots.remove(deviceId)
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
        suspendedDevices.clear()
        activeSnapshots.clear()
        for (device in devices.values.toList()) {
            device.stopLiveStream()
        }
    }

    /**
     * Reconciles live sessions after a settings import: stops and cancels any session whose
     * settings were removed, stopped, are no longer pairable on Android, or changed in a way that
     * affects the running stream. Evaluates [canAutoStart] lazily only if at least one imported
     * device is eligible to start or restart.
     */
    fun reconcileAfterSettingsImport(canAutoStart: () -> Boolean) {
        val currentById = devicesProvider().associateBy { it.id }
        val trackedIds = (devices.keys + restartTimers.keys + suspendedDevices + activeSnapshots.keys).toSet()
        val toRestart = LinkedHashSet<UUID>()
        for (id in trackedIds) {
            val updated = currentById[id]
            if (updated == null) {
                removeDevice(id)
                continue
            }
            val pairable = DjiPeripheralId.toMacAddress(updated.bluetoothPeripheralId) != null
            if (!updated.isStarted || !pairable) {
                stopTrackedSession(id)
                continue
            }
            val currentSnapshot = activeSnapshots[id]
            val desiredSnapshot = buildDesiredSnapshot(updated)
            val isRunning = devices[id]?.let { it.state != DjiDeviceState.IDLE && it.state != DjiDeviceState.STOPPING_STREAM } == true
            val changed = currentSnapshot == null || desiredSnapshot == null || currentSnapshot != desiredSnapshot
            if (changed) {
                stopTrackedSession(id)
                toRestart += id
            } else if (!isRunning && id !in restartTimers && id !in suspendedDevices) {
                toRestart += id
            }
        }
        val eligibleToStart = currentById.values.filter { settings ->
            settings.isStarted &&
                DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) != null &&
                (
                    settings.id in toRestart ||
                        (settings.id !in activeSnapshots && settings.id !in restartTimers && settings.id !in suspendedDevices)
                    )
        }
        if (eligibleToStart.isEmpty()) {
            return
        }
        if (!canAutoStart()) {
            eligibleToStart.forEach { suspendedDevices += it.id }
            return
        }
        for (settings in eligibleToStart) {
            startDevice(settings.id)
        }
    }

    /**
     * Upstream `autoStartDjiDevices`: only starts devices already marked started and paired on Android.
     * As upstream's connection waits for Bluetooth to turn on, a device whose prerequisites are
     * missing (whatever its URL type) waits for them in [onPrerequisitesChanged].
     */
    fun autoStartDevices() {
        for (settings in devicesProvider()) {
            if (!settings.isStarted || DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) == null) {
                continue
            }
            if (checkStartPrerequisite(settings) == DjiStartPrerequisite.READY) {
                startDevice(settings.id)
            } else {
                suspendedDevices += settings.id
            }
        }
    }

    /** Upstream `markDjiIsStreamingIfNeeded`: stops the 45 s timer once the RTMP server receives video. */
    fun markDjiIsStreamingIfNeeded(rtmpServerStreamId: UUID) {
        for (settings in devicesProvider()) {
            if (settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER && settings.serverRtmpStreamId == rtmpServerStreamId) {
                cancelRestartTimer(settings.id)
                suspendedDevices.remove(settings.id)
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
                if (checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
                    suspendIfAutoRestart(settings.id, settings)
                } else {
                    startRestartTimer(settings.id, LOST_INGEST_RESTART_MILLIS)
                }
            }
        }
    }

    /**
     * Called when the local RTMP server starts or resumes listening (for example after returning
     * from background). Started server-mode cameras without an active publisher get a normal 5 s
     * restart.
     */
    fun onRtmpServerListening(connectedStreamIds: Set<UUID>) {
        for (settings in devicesProvider()) {
            if (
                !settings.isStarted ||
                settings.rtmpUrlType != SettingsDjiDeviceUrlType.SERVER ||
                DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) == null ||
                settings.serverRtmpStreamId in connectedStreamIds ||
                settings.id in restartTimers
            ) {
                continue
            }
            val device = devices[settings.id]
            val readyForRecovery = device == null ||
                device.state == DjiDeviceState.STREAMING ||
                device.state == DjiDeviceState.IDLE
            if (!readyForRecovery) {
                continue
            }
            if (checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
                suspendIfAutoRestart(settings.id, settings)
            } else {
                suspendedDevices.remove(settings.id)
                startRestartTimer(settings.id, LOST_INGEST_RESTART_MILLIS)
            }
        }
    }

    /**
     * Re-evaluates prerequisites (Bluetooth state, permission, target RTMP stream existence):
     * suspends retries while prerequisites are missing and resumes suspended cameras once ready.
     */
    fun onPrerequisitesChanged() {
        val activeIds = (devices.keys + restartTimers.keys).toSet()
        for (id in activeIds) {
            val settings = findSettings(id)
            if (settings == null || !settings.isStarted) {
                continue
            }
            if (checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
                suspendIfAutoRestart(id, settings)
            }
        }
        for (id in suspendedDevices.toList()) {
            val settings = findSettings(id)
            if (settings == null || !settings.isStarted || DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) == null) {
                suspendedDevices.remove(id)
                continue
            }
            if (checkStartPrerequisite(settings) == DjiStartPrerequisite.READY) {
                suspendedDevices.remove(id)
                val djiDevice = devices.getOrPut(id) {
                    DjiDevice(transport, scheduler, log).also { it.delegate = delegate }
                }
                startInternal(djiDevice, settings)
            }
        }
    }

    /** True if any device is actively running (connecting, streaming, stopping, or waiting to restart). */
    fun hasActiveSessions(): Boolean =
        devices.values.any { it.state != DjiDeviceState.IDLE && it.state != DjiDeviceState.WIFI_SETUP_FAILED } ||
            restartTimers.isNotEmpty()

    /** True if [deviceId] is waiting for Bluetooth, permission, or its RTMP stream to return. */
    fun isSuspended(deviceId: UUID): Boolean = deviceId in suspendedDevices

    /** True if any device is active or suspended waiting for prerequisites to return. */
    fun hasActiveOrSuspendedSessions(): Boolean = hasActiveSessions() || suspendedDevices.isNotEmpty()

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
        if (checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
            suspendIfAutoRestart(settings.id, settings)
            return
        }
        suspendedDevices.remove(settings.id)
        val inputs = resolveStartInputs(settings) ?: return
        val rtmpUrl = inputs.rtmpUrl?.takeIf { it.isNotEmpty() }
        if (rtmpUrl != null) {
            val config = DjiStartConfig(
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
            )
            when (DjiDevice.validateStartConfig(config)) {
                DjiStartConfigError.START_STREAM_FRAME_TOO_LONG -> {
                    cancelRestartTimer(settings.id)
                    activeSnapshots.remove(settings.id)
                    setDeviceStarted(settings.id, false)
                    onToast("RTMP address is too long for DJI device ${settings.name}")
                    return
                }
                DjiStartConfigError.WIFI_FRAME_TOO_LONG -> {
                    cancelRestartTimer(settings.id)
                    activeSnapshots.remove(settings.id)
                    setDeviceStarted(settings.id, false)
                    onToast("WiFi credentials are too long for DJI device ${settings.name}")
                    return
                }
                null -> Unit
            }
            activeSnapshots[settings.id] = ActiveSessionSnapshot(
                config = config,
                rtmpUrlType = settings.rtmpUrlType,
                serverRtmpStreamId = if (settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER) {
                    settings.serverRtmpStreamId
                } else {
                    null
                },
            )
            // Arm before starting so a synchronous custom-URL STREAMING transition cancels it cleanly.
            startNoPictureTimer(settings.id)
            djiDevice.startLiveStream(config)
            if (djiDevice.state == DjiDeviceState.IDLE && checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
                suspendIfAutoRestart(settings.id, settings)
            }
        } else {
            activeSnapshots.remove(settings.id)
            startRestartTimer(settings.id, RETRY_NO_URL_MILLIS)
        }
    }

    private fun stopTrackedSession(deviceId: UUID) {
        cancelRestartTimer(deviceId)
        suspendedDevices.remove(deviceId)
        activeSnapshots.remove(deviceId)
        devices[deviceId]?.stopLiveStream()
    }

    private fun suspendIfAutoRestart(deviceId: UUID, settings: SettingsDjiDevice) {
        cancelRestartTimer(deviceId)
        activeSnapshots.remove(deviceId)
        devices[deviceId]?.let { device ->
            if (device.state != DjiDeviceState.IDLE) {
                device.stopLiveStream()
            }
        }
        if (settings.isStarted && settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER && settings.autoRestartStream) {
            suspendedDevices += deviceId
        }
    }

    private fun buildDesiredSnapshot(settings: SettingsDjiDevice): ActiveSessionSnapshot? {
        val address = DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) ?: return null
        val inputs = resolveStartInputs(settings) ?: return null
        val rtmpUrl = inputs.rtmpUrl?.takeIf { it.isNotEmpty() } ?: return null
        return ActiveSessionSnapshot(
            config = DjiStartConfig(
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
            rtmpUrlType = settings.rtmpUrlType,
            serverRtmpStreamId = if (settings.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER) {
                settings.serverRtmpStreamId
            } else {
                null
            },
        )
    }

    private fun startNoPictureTimer(deviceId: UUID) {
        startTimer(deviceId, NO_PICTURE_TIMEOUT_MILLIS) {
            val settings = findSettings(deviceId) ?: return@startTimer
            if (checkStartPrerequisite(settings) != DjiStartPrerequisite.READY) {
                suspendIfAutoRestart(deviceId, settings)
                return@startTimer
            }
            onToast("Failed to start live stream from DJI device ${settings.name}")
            restartIfNeeded(deviceId)
        }
    }

    private fun startRestartTimer(deviceId: UUID, delayMillis: Long) {
        startTimer(deviceId, delayMillis) { restartIfNeeded(deviceId) }
    }

    private fun startTimer(deviceId: UUID, delayMillis: Long, action: () -> Unit) {
        cancelRestartTimer(deviceId)
        restartTimers[deviceId] = scheduler.schedule(delayMillis) {
            restartTimers.remove(deviceId)
            action()
            // The expired timer may have been the last active session, with no state change to report it.
            publishRuntime()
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
        if (!settings.isStarted || DjiPeripheralId.toMacAddress(settings.bluetoothPeripheralId) == null) {
            return
        }
        val djiDevice = devices.getOrPut(deviceId) {
            DjiDevice(transport, scheduler, log).also { it.delegate = delegate }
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
