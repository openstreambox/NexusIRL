// Port of Moblin/Various/Model/ModelDjiDevice.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.mesmerize08.nexusirl.chat.ChatController
import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.core.secrets.MissingSecretException
import io.github.mesmerize08.nexusirl.ingest.DjiServerAddressWarning
import io.github.mesmerize08.nexusirl.ingest.IngestNetworkPolicy
import io.github.mesmerize08.nexusirl.ingest.IngestServerCoordinator
import io.github.mesmerize08.nexusirl.ingest.PublishHost
import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevice
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceUrlType
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.stream.StreamController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * App-level controller for DJI cameras over BLE.
 *
 * When no DJI devices are configured or none are started, this controller makes no Bluetooth calls,
 * asks no permissions, and runs no timers.
 *
 * Call from the main thread.
 */
@SuppressLint("StaticFieldLeak") // Holds only the application context.
object DjiController {
    private const val TAG = "DjiController"
    private const val LOW_BATTERY_POLL_MILLIS = 30_000L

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
    private var store: SettingsStore? = null
    private var coordinator: DjiStreamCoordinator? = null
    private var batteryTickerRunning = false

    private val mutableRuntime = MutableStateFlow<Map<UUID, DjiDeviceRuntimeStatus>>(emptyMap())
    val runtime: StateFlow<Map<UUID, DjiDeviceRuntimeStatus>> = mutableRuntime

    private val mutableStatusSummary = MutableStateFlow(DjiDevicesStatusSummary("", true, emptyList()))
    val statusSummary: StateFlow<DjiDevicesStatusSummary> = mutableStatusSummary

    /**
     * Initializes the controller on app start. Auto-starts `isStarted` devices only if they have an
     * Android peripheral ID and Bluetooth connect permission is already granted; never prompts and
     * touches nothing when no device is started.
     */
    fun start(context: Context) {
        if (appContext != null) {
            return
        }
        val app = context.applicationContext
        appContext = app
        store = StreamController.settings(app)
        autoStartIfPermitted()
    }

    fun startDevice(context: Context, deviceId: UUID) {
        start(context)
        if (!DjiPermissions.hasBleHardware(context) || !DjiPermissions.hasConnectPermissions(context)) {
            return
        }
        if (!DjiPermissions.isBluetoothEnabled(context)) {
            ChatController.showToast("Turn on Bluetooth to connect to a DJI camera")
            return
        }
        ensureCoordinator().startDevice(deviceId)
        updateSummaryAndTicker()
    }

    fun stopDevice(context: Context, deviceId: UUID) {
        start(context)
        val active = coordinator
        if (active != null) {
            active.stopDevice(deviceId)
            updateSummaryAndTicker()
        } else {
            setDeviceStarted(deviceId, false)
        }
    }

    fun removeDevice(context: Context, deviceId: UUID) {
        start(context)
        coordinator?.removeDevice(deviceId)
        store?.update { db ->
            db.copy(djiDevices = db.djiDevices.copy(devices = db.djiDevices.devices.filterNot { it.id == deviceId }))
        }
        updateSummaryAndTicker()
    }

    fun onSettingsImported(context: Context) {
        start(context)
        val current = coordinator
        val canAutoStart = canAutoStartNow()
        if (current != null) {
            current.reconcileAfterSettingsImport(canAutoStart)
            updateSummaryAndTicker()
        } else if (canAutoStart) {
            autoStartIfPermitted()
        }
    }

    /** Called by [IngestController] when a publisher starts on the RTMP ingest server. */
    fun markDjiIsStreamingIfNeeded(rtmpServerStreamId: UUID) {
        coordinator?.markDjiIsStreamingIfNeeded(rtmpServerStreamId)
    }

    /** Called by [IngestController] when a publisher disconnects from the RTMP ingest server. */
    fun onRtmpStreamDisconnected(rtmpServerStreamId: UUID, reason: String) {
        if (reason == IngestServerCoordinator.SERVER_STOP) {
            return
        }
        coordinator?.onRtmpStreamDisconnected(rtmpServerStreamId)
    }

    /** Local publish hosts for the DJI RTMP URL picker, preferring the phone's hotspot. */
    internal fun publishHosts(context: Context): List<PublishHost> = IngestNetworkPolicy.localPublishHostDetails(context)

    /** Resolves automatic server RTMP URL (preferring hotspot) for [device], or null if unavailable. */
    fun automaticServerRtmpUrl(context: Context, store: SettingsStore, device: SettingsDjiDevice): String? {
        val server = store.current.rtmpServer
        val stream = server.streams.firstOrNull { it.id == device.serverRtmpStreamId } ?: return null
        val key = resolveSecret(store, stream.streamKey).trim()
        if (key.isEmpty()) return null
        val host = publishHosts(context).firstOrNull()?.host ?: return null
        return SettingsRtmpServer.publishUrl(host, server.port, key)
    }

    /** Masked automatic server URL for UI display (never exposes the stream key). */
    fun maskedAutomaticServerRtmpUrl(context: Context, store: SettingsStore, device: SettingsDjiDevice): String? {
        val server = store.current.rtmpServer
        if (server.streams.none { it.id == device.serverRtmpStreamId }) return null
        val host = publishHosts(context).firstOrNull()?.host ?: return null
        return SettingsRtmpServer.maskedPublishUrl(host, server.port)
    }

    /** Evaluates whether the RTMP ingest server's network rules would refuse [device]'s server URL. */
    internal fun serverAddressWarning(context: Context, store: SettingsStore, device: SettingsDjiDevice): DjiServerAddressWarning? {
        if (device.rtmpUrlType != SettingsDjiDeviceUrlType.SERVER) {
            return null
        }
        val fixed = device.serverRtmpUrl?.let { store.resolveOrPublicPart(it) }
        return IngestNetworkPolicy.evaluateLocalDjiServerAddress(context, fixed).second
    }

    /** Remote control status text (`topRight.djiDevices`), or null when no DJI camera is streaming. */
    fun remoteStatus(): Pair<String, Boolean>? {
        val summary = mutableStatusSummary.value
        return if (summary.text.isEmpty()) null else summary.text to summary.ok
    }

    private fun autoStartIfPermitted() {
        val devices = store?.current?.djiDevices?.devices.orEmpty()
        val hasLocalStarted = devices.any {
            it.isStarted && DjiPeripheralId.toMacAddress(it.bluetoothPeripheralId) != null
        }
        if (!hasLocalStarted) {
            return
        }
        if (!canAutoStartNow()) {
            return
        }
        ensureCoordinator().autoStartDevices()
        updateSummaryAndTicker()
    }

    private fun canAutoStartNow(): Boolean {
        val context = appContext ?: return false
        return DjiPermissions.hasConnectPermissions(context) &&
            DjiPermissions.hasBleHardware(context) &&
            DjiPermissions.isBluetoothEnabled(context)
    }

    private fun ensureCoordinator(): DjiStreamCoordinator {
        coordinator?.let { return it }
        val context = appContext!!
        val settingsStore = store!!
        val transport = AndroidDjiBleTransport(context, mainHandler, scheduler)
        val created = DjiStreamCoordinator(
            transport = transport,
            scheduler = scheduler,
            devicesProvider = { settingsStore.current.djiDevices.devices },
            resolveStartInputs = { device -> resolveStartInputs(context, settingsStore, device) },
            setDeviceStarted = ::setDeviceStarted,
            onToast = ChatController::showToast,
            onRuntimeChanged = { statuses ->
                mutableRuntime.value = statuses
                updateSummaryAndTicker()
            },
            log = { line -> Log.d(TAG, line) },
        )
        coordinator = created
        return created
    }

    private fun resolveStartInputs(
        context: Context,
        settingsStore: SettingsStore,
        device: SettingsDjiDevice,
    ): DjiStreamCoordinator.ResolvedInputs {
        val wifiPassword = resolveSecret(settingsStore, device.wifiPassword)
        val rtmpUrl = when (device.rtmpUrlType) {
            SettingsDjiDeviceUrlType.SERVER -> {
                val fixed = device.serverRtmpUrl
                if (fixed != null) {
                    resolveSecret(settingsStore, fixed)
                } else {
                    automaticServerRtmpUrl(context, settingsStore, device)
                }
            }
            SettingsDjiDeviceUrlType.CUSTOM -> resolveSecret(settingsStore, device.customRtmpUrl)
        }
        return DjiStreamCoordinator.ResolvedInputs(wifiPassword = wifiPassword, rtmpUrl = rtmpUrl)
    }

    private fun setDeviceStarted(deviceId: UUID, started: Boolean) {
        val settingsStore = store ?: return
        val existing = settingsStore.current.djiDevices.devices.firstOrNull { it.id == deviceId } ?: return
        if (existing.isStarted == started) {
            return
        }
        settingsStore.update { db ->
            db.copy(
                djiDevices = db.djiDevices.copy(
                    devices = db.djiDevices.devices.map { if (it.id == deviceId) it.copy(isStarted = started) else it },
                ),
            )
        }
    }

    private fun updateSummaryAndTicker() {
        val summary = coordinator?.statusSummary() ?: DjiDevicesStatusSummary("", true, emptyList())
        mutableStatusSummary.value = summary
        if (summary.text.isNotEmpty()) {
            startBatteryTickerIfNeeded()
        } else {
            stopBatteryTicker()
        }
    }

    private val batteryTick = object : Runnable {
        override fun run() {
            val summary = coordinator?.statusSummary() ?: DjiDevicesStatusSummary("", true, emptyList())
            mutableStatusSummary.value = summary
            if (summary.text.isEmpty()) {
                batteryTickerRunning = false
                return
            }
            val chat = store?.current?.chat
            if (chat != null && chat.botEnabled && chat.botSendLowBatteryWarning) {
                for (entry in summary.lowBatteryEntries) {
                    sendLowBatteryWarning("Low battery: $entry")
                }
            }
            mainHandler.postDelayed(this, LOW_BATTERY_POLL_MILLIS)
        }
    }

    private fun sendLowBatteryWarning(message: String) {
        if (ChatController.canSendToTwitch) {
            ChatController.sendTwitchMessage(message) {}
        }
        if (ChatController.canReplyOnKick) {
            ChatController.sendKickMessage(message) {}
        }
    }

    private fun startBatteryTickerIfNeeded() {
        if (batteryTickerRunning) return
        batteryTickerRunning = true
        mainHandler.postDelayed(batteryTick, LOW_BATTERY_POLL_MILLIS)
    }

    private fun stopBatteryTicker() {
        batteryTickerRunning = false
        mainHandler.removeCallbacks(batteryTick)
    }

    private fun resolveSecret(settingsStore: SettingsStore, value: String): String = try {
        settingsStore.resolve(value)
    } catch (_: MissingSecretException) {
        ""
    }
}
