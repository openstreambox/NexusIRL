// Port of Moblin/View/Settings/DjiDevices/{DjiDevicesSettingsView,DjiDeviceSettingsView,
// DjiDeviceScannerSettingsView}.swift and QuickButtonDjiDevicesView.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.core.secrets.MissingSecretException
import io.github.mesmerize08.nexusirl.dji.DjiBleScanner
import io.github.mesmerize08.nexusirl.dji.DjiController
import io.github.mesmerize08.nexusirl.dji.DjiDevice
import io.github.mesmerize08.nexusirl.dji.DjiDeviceRuntimeStatus
import io.github.mesmerize08.nexusirl.dji.DjiDeviceState
import io.github.mesmerize08.nexusirl.dji.DjiDiscoveredCamera
import io.github.mesmerize08.nexusirl.dji.DjiPermissions
import io.github.mesmerize08.nexusirl.dji.DjiScannerStatus
import io.github.mesmerize08.nexusirl.ingest.DjiServerAddressWarning
import io.github.mesmerize08.nexusirl.ingest.PublishHostKind
import io.github.mesmerize08.nexusirl.remote.StatusFormat
import io.github.mesmerize08.nexusirl.settings.DJI_DEVICE_BITRATES
import io.github.mesmerize08.nexusirl.settings.DJI_DEVICE_FPSS
import io.github.mesmerize08.nexusirl.settings.DjiPeripheralId
import io.github.mesmerize08.nexusirl.settings.MoblinSettingsUrl.Companion.makeUniqueName
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDevice
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceImageStabilization
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceResolution
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceUrlType
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceVideoCodec
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.SettingsWiFi
import io.github.mesmerize08.nexusirl.settings.StreamUrlSecrets
import io.github.mesmerize08.nexusirl.settings.StreamUrls
import java.util.UUID

/** Upstream `formatDjiDeviceState`. */
fun formatDjiDeviceState(state: DjiDeviceState?): String = when (state) {
    null, DjiDeviceState.IDLE -> "Not started"
    DjiDeviceState.DISCOVERING -> "Discovering"
    DjiDeviceState.CONNECTING -> "Connecting"
    DjiDeviceState.CHECKING_IF_PAIRED, DjiDeviceState.PAIRING -> "Pairing"
    DjiDeviceState.STOPPING_STREAM, DjiDeviceState.CLEANING_UP -> "Stopping stream"
    DjiDeviceState.PREPARING_STREAM -> "Preparing to stream"
    DjiDeviceState.SETTING_UP_WIFI -> "Setting up WiFi"
    DjiDeviceState.WIFI_SETUP_FAILED -> "WiFi setup failed"
    DjiDeviceState.CONFIGURING -> "Configuring"
    DjiDeviceState.STARTING_STREAM -> "Starting stream"
    DjiDeviceState.STREAMING -> "Streaming"
}

private fun formatRuntimeState(status: DjiDeviceRuntimeStatus?): String {
    val base = formatDjiDeviceState(status?.state)
    val battery = status?.batteryPercentage
    return if (status?.state == DjiDeviceState.STREAMING && battery != null) {
        "$base · $battery%"
    } else {
        base
    }
}

private sealed interface DjiSubScreen {
    data object List : DjiSubScreen

    data object Create : DjiSubScreen

    data class Edit(val deviceId: UUID) : DjiSubScreen

    data class Scanner(val returnTo: DjiSubScreen, val onPicked: (DjiDiscoveredCamera) -> Unit) : DjiSubScreen
}

/**
 * DJI devices settings list, device editor, create flow and BLE scanner.
 * Keeps sub-navigation local (like [RtmpServerScreen]) so MainActivity stays minimal.
 */
@Composable
fun DjiDevicesScreen(store: SettingsStore, onOpenRtmpServer: () -> Unit, onBack: () -> Unit) {
    var subScreen by remember { mutableStateOf<DjiSubScreen>(DjiSubScreen.List) }
    var createDraftName by remember { mutableStateOf("") }
    var createDraftCamera by remember { mutableStateOf<DjiDiscoveredCamera?>(null) }

    BackHandler(enabled = subScreen != DjiSubScreen.List) {
        subScreen = when (val current = subScreen) {
            is DjiSubScreen.Scanner -> current.returnTo
            DjiSubScreen.Create, is DjiSubScreen.Edit -> DjiSubScreen.List
            DjiSubScreen.List -> DjiSubScreen.List
        }
    }

    when (val current = subScreen) {
        DjiSubScreen.List -> DjiDevicesListPage(
            store = store,
            onCreate = {
                createDraftName = ""
                createDraftCamera = null
                subScreen = DjiSubScreen.Create
            },
            onEdit = { id -> subScreen = DjiSubScreen.Edit(id) },
            onBack = onBack,
        )
        DjiSubScreen.Create -> CreateDjiDevicePage(
            store = store,
            name = createDraftName,
            onNameChange = { createDraftName = it },
            pickedCamera = createDraftCamera,
            onPickCamera = {
                subScreen = DjiSubScreen.Scanner(
                    returnTo = DjiSubScreen.Create,
                    onPicked = { camera ->
                        createDraftCamera = camera
                        subScreen = DjiSubScreen.Create
                    },
                )
            },
            onCreated = { id -> subScreen = DjiSubScreen.Edit(id) },
            onBack = { subScreen = DjiSubScreen.List },
        )
        is DjiSubScreen.Edit -> DjiDeviceEditorPage(
            store = store,
            deviceId = current.deviceId,
            onPickCamera = { onPicked ->
                subScreen = DjiSubScreen.Scanner(
                    returnTo = current,
                    onPicked = { camera ->
                        onPicked(camera)
                        subScreen = current
                    },
                )
            },
            onOpenRtmpServer = onOpenRtmpServer,
            onBack = { subScreen = DjiSubScreen.List },
        )
        is DjiSubScreen.Scanner -> DjiScannerPage(
            onPicked = current.onPicked,
            onBack = { subScreen = current.returnTo },
        )
    }
}

@Composable
private fun DjiDevicesListPage(store: SettingsStore, onCreate: () -> Unit, onEdit: (UUID) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val runtime by DjiController.runtime.collectAsState()
    val devices = database.djiDevices.devices
    val hasBle = remember { DjiPermissions.hasBleHardware(context) }

    fun move(index: Int, offset: Int) {
        val target = index + offset
        if (target !in devices.indices) return
        store.update { db ->
            val list = db.djiDevices.devices.toMutableList()
            val item = list.removeAt(index)
            list.add(target, item)
            db.copy(djiDevices = db.djiDevices.copy(devices = list))
        }
    }

    Page(
        title = stringResource(R.string.dji_devices),
        onBack = onBack,
        actions = {
            Button(onClick = onCreate) { Text(stringResource(R.string.create)) }
        },
    ) {
        if (!hasBle) {
            Text(stringResource(R.string.dji_no_bluetooth), style = MaterialTheme.typography.bodySmall)
        }
        if (devices.isEmpty()) {
            Text(stringResource(R.string.dji_devices_empty), style = MaterialTheme.typography.bodySmall)
        }
        devices.forEachIndexed { index, device ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f).clickable { onEdit(device.id) }) {
                    Text(device.name, style = MaterialTheme.typography.titleMedium)
                    val foreignSuffix = if (DjiPeripheralId.isForeign(device.bluetoothPeripheralId)) {
                        " · " + stringResource(R.string.dji_pick_again_short)
                    } else {
                        ""
                    }
                    Text(
                        formatRuntimeState(runtime[device.id]) + foreignSuffix,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(enabled = index > 0, onClick = { move(index, -1) }) { Text("↑") }
                TextButton(enabled = index < devices.lastIndex, onClick = { move(index, 1) }) { Text("↓") }
                TextButton(onClick = { DjiController.removeDevice(context, device.id) }) {
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }
}

@Composable
private fun CreateDjiDevicePage(
    store: SettingsStore,
    name: String,
    onNameChange: (String) -> Unit,
    pickedCamera: DjiDiscoveredCamera?,
    onPickCamera: () -> Unit,
    onCreated: (UUID) -> Unit,
    onBack: () -> Unit,
) {
    val database by store.database.collectAsState()
    val existingNames = database.djiDevices.devices.map { it.name }
    val trimmed = name.trim()
    val nameInUse = trimmed.isNotEmpty() && trimmed in existingNames

    Page(title = stringResource(R.string.dji_create_device), onBack = onBack) {
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            label = { Text(stringResource(R.string.stream_name)) },
            placeholder = { Text(SettingsDjiDevice.BASE_NAME) },
            isError = nameInUse,
            supportingText = if (nameInUse) {
                { Text(stringResource(R.string.rtmp_error_in_use)) }
            } else {
                null
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(stringResource(R.string.dji_device), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = onPickCamera, modifier = Modifier.fillMaxWidth()) {
            val label = pickedCamera?.let { cam ->
                val display = cam.name ?: stringResource(R.string.unknown)
                if (cam.model != SettingsDjiDeviceModel.UNKNOWN) "$display (${cam.model.displayName})" else display
            } ?: stringResource(R.string.dji_select_device)
            Text(label)
        }
        Button(
            enabled = !nameInUse && pickedCamera != null,
            onClick = {
                val camera = pickedCamera ?: return@Button
                val finalName = if (trimmed.isEmpty()) {
                    makeUniqueName(SettingsDjiDevice.BASE_NAME, existingNames)
                } else {
                    trimmed
                }
                val defaultStreamId = database.rtmpServer.streams.firstOrNull()?.id ?: UUID.randomUUID()
                val created = SettingsDjiDevice(
                    name = finalName,
                    bluetoothPeripheralName = camera.name,
                    bluetoothPeripheralId = camera.peripheralId,
                    model = camera.model,
                    serverRtmpStreamId = defaultStreamId,
                )
                store.update { db ->
                    db.copy(djiDevices = db.djiDevices.copy(devices = db.djiDevices.devices + created))
                }
                onCreated(created.id)
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.create))
        }
    }
}

@Composable
private fun DjiDeviceEditorPage(
    store: SettingsStore,
    deviceId: UUID,
    onPickCamera: ((DjiDiscoveredCamera) -> Unit) -> Unit,
    onOpenRtmpServer: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val runtime by DjiController.runtime.collectAsState()
    val device = database.djiDevices.devices.firstOrNull { it.id == deviceId } ?: return onBack()
    val rtmpServer = database.rtmpServer
    val otherNames = database.djiDevices.devices.filter { it.id != deviceId }.map { it.name }
    val hasBle = remember { DjiPermissions.hasBleHardware(context) }

    var nameText by remember(device.id, device.name) { mutableStateOf(device.name) }
    var wifiSsid by remember(device.id, device.wifiSsid) { mutableStateOf(device.wifiSsid) }
    val savedWifiPassword = remember(device.wifiPassword) { resolvePlain(store, device.wifiPassword) }
    var wifiPassword by remember(device.id, device.wifiPassword) { mutableStateOf(savedWifiPassword) }
    val savedCustomUrl = remember(device.customRtmpUrl) { resolvePlain(store, device.customRtmpUrl) }
    var customRtmpUrl by remember(device.id, device.customRtmpUrl) { mutableStateOf(savedCustomUrl) }
    var unlocked by remember(deviceId) { mutableStateOf(false) }
    var addressRefresh by remember { mutableIntStateOf(0) }
    var pendingStartAfterPermission by remember { mutableStateOf(false) }

    val connectPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            if (DjiPermissions.hasConnectPermissions(context)) {
                DjiController.startDevice(context, deviceId)
            }
        }
    }

    fun updateDevice(transform: (SettingsDjiDevice) -> SettingsDjiDevice) {
        store.update { db ->
            db.copy(
                djiDevices = db.djiDevices.copy(
                    devices = db.djiDevices.devices.map { if (it.id == deviceId) transform(it) else it },
                ),
            )
        }
    }

    fun saveWifiCredentials(ssid: String, password: String) {
        store.update { db ->
            val updatedDevices = db.djiDevices.devices.map {
                if (it.id == deviceId) it.copy(wifiSsid = ssid, wifiPassword = password) else it
            }
            val updatedNetworks = if (ssid.isEmpty()) {
                db.savedWifiNetworks
            } else if (db.savedWifiNetworks.any { it.ssid == ssid }) {
                db.savedWifiNetworks.map { if (it.ssid == ssid) it.copy(password = password) else it }
            } else {
                db.savedWifiNetworks + SettingsWiFi(ssid = ssid, password = password)
            }
            db.copy(
                djiDevices = db.djiDevices.copy(devices = updatedDevices),
                savedWifiNetworks = updatedNetworks,
            )
        }
    }

    // Ensure serverRtmpStreamId points to an existing RTMP stream if any exist (upstream onAppear).
    LaunchedEffect(rtmpServer.streams) {
        if (rtmpServer.streams.isNotEmpty() && rtmpServer.streams.none { it.id == device.serverRtmpStreamId }) {
            updateDevice { it.copy(serverRtmpStreamId = rtmpServer.streams.first().id, serverRtmpUrl = null) }
        }
    }

    val wifiPasswordLocked = SecretUnlock.needsUnlockSecret(savedWifiPassword, unlocked)
    val customUrlLocked = SecretUnlock.needsUnlockSecret(savedCustomUrl, unlocked)
    fun unlockThen(action: () -> Unit) {
        if (!unlocked) {
            SecretUnlock.authenticate(context) {
                unlocked = true
                action()
            }
        } else {
            action()
        }
    }

    val publishHosts = remember(addressRefresh, rtmpServer.port, rtmpServer.streams) {
        DjiController.publishHosts(context)
    }
    val autoMaskedUrl = remember(addressRefresh, rtmpServer.port, rtmpServer.streams, device.serverRtmpStreamId) {
        DjiController.maskedAutomaticServerRtmpUrl(context, store, device)
    }
    val addressWarning = remember(addressRefresh, device.rtmpUrlType, device.serverRtmpUrl, rtmpServer.port) {
        DjiController.serverAddressWarning(context, store, device)
    }
    val hasLocalServerAddress = autoMaskedUrl != null
    val isForeign = DjiPeripheralId.isForeign(device.bluetoothPeripheralId)
    val currentStatus = runtime[deviceId]

    val trimmedName = nameText.trim()
    val nameError = when {
        trimmedName.isEmpty() -> stringResource(R.string.rtmp_error_empty)
        trimmedName in otherNames -> stringResource(R.string.rtmp_error_in_use)
        else -> null
    }

    Page(title = stringResource(R.string.dji_device), onBack = onBack) {
        OutlinedTextField(
            value = nameText,
            onValueChange = { nameText = it },
            label = { Text(stringResource(R.string.stream_name)) },
            isError = nameError != null,
            supportingText = nameError?.let { { Text(it) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = nameError == null && trimmedName != device.name,
            onClick = { updateDevice { it.copy(name = trimmedName) } },
        ) { Text(stringResource(R.string.save)) }

        HorizontalDivider()
        Text(stringResource(R.string.dji_device), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(
            enabled = !device.isStarted,
            onClick = {
                onPickCamera { camera ->
                    updateDevice {
                        it.copy(
                            bluetoothPeripheralName = camera.name,
                            bluetoothPeripheralId = camera.peripheralId,
                            model = camera.model,
                        )
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            val label = device.bluetoothPeripheralName ?: stringResource(R.string.dji_select_device)
            val modelPart = if (device.model != SettingsDjiDeviceModel.UNKNOWN) " (${device.model.displayName})" else ""
            Text(label + modelPart)
        }
        if (isForeign) {
            Text(
                stringResource(R.string.dji_foreign_peripheral_warning),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        HorizontalDivider()
        Text(stringResource(R.string.dji_wifi), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.dji_wifi_help), style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = wifiSsid,
            onValueChange = { wifiSsid = it },
            enabled = !device.isStarted,
            label = { Text(stringResource(R.string.dji_wifi_ssid)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        key(device.wifiPassword) {
            SecretTextField(
                label = stringResource(R.string.dji_wifi_password),
                value = wifiPassword,
                onValueChange = { if (!device.isStarted && !wifiPasswordLocked) wifiPassword = it },
                locked = wifiPasswordLocked,
                onUnlock = { unlockThen {} },
            )
        }
        val wifiTooLong = DjiDevice.isWifiTooLong(wifiSsid.trim(), wifiPassword)
        if (wifiTooLong) {
            Text(
                stringResource(R.string.dji_wifi_too_long),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(
            enabled = !device.isStarted &&
                !wifiPasswordLocked &&
                !wifiTooLong &&
                (wifiSsid.trim() != device.wifiSsid || wifiPassword != savedWifiPassword),
            onClick = { saveWifiCredentials(wifiSsid.trim(), wifiPassword) },
        ) { Text(stringResource(R.string.save)) }
        if (device.wifiSsid.isEmpty()) {
            Text(
                stringResource(R.string.dji_wifi_ssid_missing),
                color = MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (database.savedWifiNetworks.isNotEmpty()) {
            Text(stringResource(R.string.dji_saved_networks), style = MaterialTheme.typography.labelLarge)
            for (network in database.savedWifiNetworks) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        network.ssid,
                        modifier = Modifier.weight(1f).clickable(enabled = !device.isStarted) {
                            val resolvedPass = resolvePlain(store, network.password)
                            wifiSsid = network.ssid
                            wifiPassword = resolvedPass
                            saveWifiCredentials(network.ssid, resolvedPass)
                        },
                    )
                    TextButton(
                        enabled = !device.isStarted,
                        onClick = {
                            store.update { db ->
                                db.copy(savedWifiNetworks = db.savedWifiNetworks.filterNot { it.ssid == network.ssid })
                            }
                        },
                    ) { Text(stringResource(R.string.remove)) }
                }
            }
        }

        HorizontalDivider()
        Text(stringResource(R.string.rtmp), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.dji_rtmp_help), style = MaterialTheme.typography.bodySmall)
        ChoiceField(
            label = stringResource(R.string.dji_rtmp_type),
            value = device.rtmpUrlType,
            options = SettingsDjiDeviceUrlType.entries,
            display = { it.rawValue },
            onChange = { type -> updateDevice { it.copy(rtmpUrlType = type) } },
            enabled = !device.isStarted,
        )
        if (device.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER) {
            if (rtmpServer.streams.isEmpty()) {
                Text(stringResource(R.string.dji_no_rtmp_streams), style = MaterialTheme.typography.bodySmall)
            } else {
                val selectedStream = rtmpServer.streams.firstOrNull { it.id == device.serverRtmpStreamId }
                    ?: rtmpServer.streams.first()
                ChoiceField(
                    label = stringResource(R.string.dji_rtmp_stream),
                    value = selectedStream.id,
                    options = rtmpServer.streams.map { it.id },
                    display = { id -> rtmpServer.streams.firstOrNull { it.id == id }?.name ?: "" },
                    onChange = { id -> updateDevice { it.copy(serverRtmpStreamId = id, serverRtmpUrl = null) } },
                    enabled = !device.isStarted,
                )
                val streamKey = remember(selectedStream.streamKey) { resolvePlain(store, selectedStream.streamKey).trim() }
                val fixedOptions: List<Pair<String?, String>> = buildList {
                    val autoLabel = if (autoMaskedUrl != null) {
                        stringResource(R.string.dji_auto_ip_with_url, autoMaskedUrl)
                    } else {
                        stringResource(R.string.dji_auto_ip)
                    }
                    add(null to autoLabel)
                    if (streamKey.isNotEmpty()) {
                        for (candidate in publishHosts) {
                            val kindLabel = when (candidate.kind) {
                                PublishHostKind.HOTSPOT -> stringResource(R.string.dji_network_hotspot)
                                PublishHostKind.WIFI -> stringResource(R.string.dji_network_wifi)
                                PublishHostKind.ETHERNET -> stringResource(R.string.dji_network_ethernet)
                                PublishHostKind.OTHER -> stringResource(R.string.dji_network_lan)
                            }
                            val full = SettingsRtmpServer.publishUrl(candidate.host, rtmpServer.port, streamKey)
                            val masked = SettingsRtmpServer.maskedPublishUrl(candidate.host, rtmpServer.port)
                            add(full to "$kindLabel · $masked")
                        }
                    }
                }
                val resolvedFixed = remember(device.serverRtmpUrl) {
                    device.serverRtmpUrl?.let { store.resolveOrPublicPart(it) }
                }
                val maskedFixedLabel = remember(device.serverRtmpUrl, resolvedFixed) {
                    val stored = device.serverRtmpUrl
                    when {
                        stored == null || resolvedFixed == null -> ""
                        "://" in stored -> StreamUrlSecrets.display(resolvedFixed)
                        else -> "***"
                    }
                }
                val allOptions = if (resolvedFixed != null && fixedOptions.none { it.first == resolvedFixed }) {
                    fixedOptions + (resolvedFixed to maskedFixedLabel)
                } else {
                    fixedOptions
                }
                val effectiveServerUrl = resolvedFixed ?: remember(
                    addressRefresh,
                    rtmpServer.port,
                    rtmpServer.streams,
                    device.serverRtmpStreamId,
                ) {
                    DjiController.automaticServerRtmpUrl(context, store, device)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.weight(1f)) {
                        ChoiceField(
                            label = stringResource(R.string.dji_rtmp_url),
                            value = resolvedFixed,
                            options = allOptions.map { it.first },
                            display = { value -> allOptions.firstOrNull { it.first == value }?.second ?: "" },
                            onChange = { chosen -> updateDevice { it.copy(serverRtmpUrl = chosen) } },
                            enabled = !device.isStarted,
                        )
                    }
                    TextButton(onClick = { addressRefresh += 1 }) { Text(stringResource(R.string.rtmp_refresh_urls)) }
                }
                if (effectiveServerUrl != null && DjiDevice.isStartUrlTooLong(device.model, device.videoCodec, effectiveServerUrl)) {
                    Text(
                        stringResource(R.string.dji_rtmp_url_too_long),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                addressWarning?.let { warning ->
                    val warningRes = when (warning) {
                        DjiServerAddressWarning.NO_LOCAL_NETWORK -> R.string.dji_warning_no_local_network
                        DjiServerAddressWarning.INGEST_POLICY_REFUSES_NETWORK -> R.string.dji_warning_ingest_policy_refuses
                        DjiServerAddressWarning.FIXED_HOST_UNREACHABLE_BY_CAMERA -> R.string.dji_warning_loopback_host
                        DjiServerAddressWarning.INGEST_POLICY_REFUSES_FIXED_HOST -> R.string.dji_warning_ingest_policy_refuses_fixed
                        DjiServerAddressWarning.FIXED_HOST_NOT_ACTIVE -> R.string.dji_warning_fixed_host_not_active
                    }
                    Text(
                        stringResource(warningRes),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!rtmpServer.enabled) {
                    Text(
                        stringResource(R.string.dji_rtmp_server_not_enabled),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (rtmpServer.port < 1024) {
                    Text(
                        stringResource(R.string.rtmp_server_port_min_android),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            OutlinedButton(onClick = onOpenRtmpServer) { Text(stringResource(R.string.rtmp_server)) }
        } else {
            val cleanedCustomUrl = StreamUrls.clean(customRtmpUrl)
            val customUrlError = if (cleanedCustomUrl.isNotEmpty()) StreamUrls.validateRtmp(cleanedCustomUrl) else null
            val customUrlTooLong = cleanedCustomUrl.isNotEmpty() &&
                customUrlError == null &&
                DjiDevice.isStartUrlTooLong(device.model, device.videoCodec, cleanedCustomUrl)
            val customUrlSupportingText = when {
                customUrlLocked -> null
                customUrlError != null -> stringResource(R.string.dji_custom_url_invalid, customUrlError)
                customUrlTooLong -> stringResource(R.string.dji_rtmp_url_too_long)
                else -> null
            }
            key(device.customRtmpUrl) {
                SecretTextField(
                    label = stringResource(R.string.dji_rtmp_url),
                    value = customRtmpUrl,
                    onValueChange = { if (!device.isStarted && !customUrlLocked) customRtmpUrl = it.trim() },
                    locked = customUrlLocked,
                    onUnlock = { unlockThen {} },
                    supportingText = customUrlSupportingText,
                )
            }
            OutlinedButton(
                enabled = !device.isStarted &&
                    !customUrlLocked &&
                    customUrlError == null &&
                    !customUrlTooLong &&
                    cleanedCustomUrl != savedCustomUrl,
                onClick = { updateDevice { it.copy(customRtmpUrl = cleanedCustomUrl) } },
            ) { Text(stringResource(R.string.save)) }
            if (device.customRtmpUrl.isEmpty()) {
                Text(
                    stringResource(R.string.dji_custom_url_missing),
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        HorizontalDivider()
        Text(stringResource(R.string.dji_settings), style = MaterialTheme.typography.titleMedium)
        ChoiceField(
            label = stringResource(R.string.resolution),
            value = device.resolution,
            options = SettingsDjiDeviceResolution.entries,
            display = { it.rawValue },
            onChange = { res -> updateDevice { it.copy(resolution = res) } },
            enabled = !device.isStarted,
        )
        ChoiceField(
            label = stringResource(R.string.bitrate),
            value = device.bitrate,
            options = DJI_DEVICE_BITRATES,
            display = { StatusFormat.bitsPerSecond(it) },
            onChange = { bps -> updateDevice { it.copy(bitrate = bps) } },
            enabled = !device.isStarted,
        )
        if (device.model.hasImageStabilization()) {
            ChoiceField(
                label = stringResource(R.string.dji_image_stabilization),
                value = device.imageStabilization,
                options = SettingsDjiDeviceImageStabilization.entries,
                display = { it.displayName },
                onChange = { mode -> updateDevice { it.copy(imageStabilization = mode) } },
                enabled = !device.isStarted,
            )
        }
        if (device.model.hasFps()) {
            ChoiceField(
                label = stringResource(R.string.fps),
                value = device.fps,
                options = DJI_DEVICE_FPSS,
                display = { it.toString() },
                onChange = { fps -> updateDevice { it.copy(fps = fps) } },
                enabled = !device.isStarted,
            )
        }
        if (device.model.hasVideoCodec()) {
            ChoiceField(
                label = stringResource(R.string.dji_video_codec),
                value = device.videoCodec,
                options = SettingsDjiDeviceVideoCodec.entries,
                display = { it.rawValue },
                onChange = { codec -> updateDevice { it.copy(videoCodec = codec) } },
                enabled = !device.isStarted,
            )
        }
        Text(stringResource(R.string.dji_high_bitrate_warning), style = MaterialTheme.typography.bodySmall)

        if (device.rtmpUrlType == SettingsDjiDeviceUrlType.SERVER) {
            SwitchRow(stringResource(R.string.dji_auto_restart), device.autoRestartStream) { on ->
                updateDevice { it.copy(autoRestartStream = on) }
            }
        }

        HorizontalDivider()
        Text(formatRuntimeState(currentStatus), style = MaterialTheme.typography.titleMedium)
        if (!hasBle) {
            Text(stringResource(R.string.dji_no_bluetooth), style = MaterialTheme.typography.bodySmall)
        }
        if (!device.isStarted) {
            Button(
                enabled = hasBle && device.canStartLive(hasLocalServerAddress),
                onClick = {
                    if (!DjiPermissions.hasConnectPermissions(context)) {
                        pendingStartAfterPermission = true
                        connectPermissionLauncher.launch(DjiPermissions.connectPermissions().toTypedArray())
                    } else {
                        DjiController.startDevice(context, deviceId)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.dji_start_live_stream))
            }
        } else {
            Button(
                onClick = { DjiController.stopDevice(context, deviceId) },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.dji_stop_live_stream))
            }
        }
    }
}

@Composable
private fun DjiScannerPage(onPicked: (DjiDiscoveredCamera) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scannerState by DjiBleScanner.state.collectAsState()
    val hasBle = remember { DjiPermissions.hasBleHardware(context) }
    val needsLocationHint = remember { DjiPermissions.requiresLocationForScan() }
    var permissionRequested by remember { mutableStateOf(false) }

    val scanPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            DjiBleScanner.startScanning(context)
        }
    }

    DisposableEffect(lifecycleOwner, hasBle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (!hasBle) return@LifecycleEventObserver
                    if (!DjiPermissions.hasScanPermissions(context)) {
                        if (!permissionRequested) {
                            permissionRequested = true
                            scanPermissionLauncher.launch(DjiPermissions.scanPermissions().toTypedArray())
                        } else {
                            DjiBleScanner.markPermissionRequired()
                        }
                    } else {
                        DjiBleScanner.startScanning(context)
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    DjiBleScanner.stopScanning()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            DjiBleScanner.stopScanning()
        }
    }

    Page(title = stringResource(R.string.dji_device), onBack = onBack) {
        when {
            !hasBle || scannerState.status == DjiScannerStatus.NO_BLUETOOTH -> {
                Text(stringResource(R.string.dji_no_bluetooth))
            }
            scannerState.status == DjiScannerStatus.PERMISSION_REQUIRED ||
                (permissionRequested && !DjiPermissions.hasScanPermissions(context)) -> {
                Text(
                    stringResource(
                        if (needsLocationHint) {
                            R.string.dji_location_permission_required
                        } else {
                            R.string.dji_bluetooth_permission_required
                        },
                    ),
                )
                OutlinedButton(
                    onClick = { scanPermissionLauncher.launch(DjiPermissions.scanPermissions().toTypedArray()) },
                ) { Text(stringResource(R.string.dji_grant_bluetooth_permission)) }
            }
            scannerState.status == DjiScannerStatus.BLUETOOTH_OFF -> {
                Text(stringResource(R.string.dji_bluetooth_off))
                OutlinedButton(onClick = { DjiBleScanner.startScanning(context) }) {
                    Text(stringResource(R.string.dji_scan_again))
                }
            }
            else -> {
                if (scannerState.status == DjiScannerStatus.SCANNING) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.dji_scanning))
                    }
                } else {
                    OutlinedButton(onClick = { DjiBleScanner.startScanning(context) }) {
                        Text(stringResource(R.string.dji_scan_again))
                    }
                }
                if (scannerState.status == DjiScannerStatus.ERROR) {
                    Text(stringResource(R.string.dji_scan_failed), color = MaterialTheme.colorScheme.error)
                }
                for (camera in scannerState.devices) {
                    OutlinedButton(
                        onClick = {
                            DjiBleScanner.stopScanning()
                            onPicked(camera)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val name = camera.name ?: stringResource(R.string.unknown)
                        val suffix = if (camera.model != SettingsDjiDeviceModel.UNKNOWN) " (${camera.model.displayName})" else ""
                        Text(name + suffix)
                    }
                }
            }
        }
        Text(stringResource(R.string.dji_scanner_help), style = MaterialTheme.typography.bodySmall)
    }
}

/** Quick button dialog (upstream `QuickButtonDjiDevicesView`). */
@Composable
fun DjiDevicesQuickDialog(store: SettingsStore, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val runtime by DjiController.runtime.collectAsState()
    val devices = database.djiDevices.devices
    val hasBle = remember { DjiPermissions.hasBleHardware(context) }
    val hasLocalAddress = remember(database.rtmpServer) { DjiController.publishHosts(context).isNotEmpty() }
    var pendingStartId by remember { mutableStateOf<UUID?>(null) }

    val connectPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val target = pendingStartId
        pendingStartId = null
        if (target != null && DjiPermissions.hasConnectPermissions(context)) {
            DjiController.startDevice(context, target)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dji_devices)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hasBle) {
                    Text(stringResource(R.string.dji_no_bluetooth), style = MaterialTheme.typography.bodySmall)
                }
                if (devices.isEmpty()) {
                    Text(stringResource(R.string.dji_devices_empty), style = MaterialTheme.typography.bodySmall)
                }
                for (device in devices) {
                    val canStart = hasBle && device.canStartLive(hasLocalAddress)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.name)
                            Text(formatRuntimeState(runtime[device.id]), style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = device.isStarted,
                            enabled = device.isStarted || canStart,
                            onCheckedChange = { on ->
                                if (on) {
                                    if (!DjiPermissions.hasConnectPermissions(context)) {
                                        pendingStartId = device.id
                                        connectPermissionLauncher.launch(DjiPermissions.connectPermissions().toTypedArray())
                                    } else {
                                        DjiController.startDevice(context, device.id)
                                    }
                                } else {
                                    DjiController.stopDevice(context, device.id)
                                }
                            },
                        )
                    }
                }
                HorizontalDivider()
                TextButton(onClick = {
                    onDismiss()
                    onOpenSettings()
                }) { Text(stringResource(R.string.dji_devices)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

private fun resolvePlain(store: SettingsStore, stored: String): String = try {
    store.resolve(stored)
} catch (_: MissingSecretException) {
    ""
}
