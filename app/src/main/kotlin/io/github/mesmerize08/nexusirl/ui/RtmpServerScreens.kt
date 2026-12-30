// Port of Moblin/View/Settings/Ingests/RtmpServer/RtmpServerSettingsView.swift and
// RtmpServerStreamSettingsView.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ui

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.core.secrets.MissingSecretException
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.settings.IngestValidators
import io.github.mesmerize08.nexusirl.settings.MoblinSettingsUrl.Companion.makeUniqueName
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServerStream
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.randomHumanString
import java.util.UUID

/**
 * RTMP server settings and stream list (upstream `RtmpServerSettingsView`), plus stream details
 * (`RtmpServerStreamSettingsView`). Stream keys are stored encrypted and copied via
 * [SensitiveClipboard]; only local Wi-Fi/hotspot addresses are shown.
 */
@Composable
fun RtmpServerScreen(store: SettingsStore, onBack: () -> Unit) {
    var editingStreamId by remember { mutableStateOf<UUID?>(null) }
    BackHandler(enabled = editingStreamId != null) { editingStreamId = null }
    val streamId = editingStreamId
    if (streamId != null) {
        RtmpServerStreamScreen(store = store, streamId = streamId, onBack = { editingStreamId = null })
        return
    }

    val database by store.database.collectAsState()
    val ingestState by IngestController.state.collectAsState()
    val rtmpServer = database.rtmpServer
    var portText by remember(rtmpServer.port) { mutableStateOf(rtmpServer.port.toString()) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<SettingsRtmpServerStream?>(null) }

    val portError = IngestValidators.port(portText)
        ?: portText.toIntOrNull()?.takeIf { it < 1024 }?.let { stringResource(R.string.rtmp_server_port_min_android) }

    Page(title = stringResource(R.string.rtmp_server), onBack = onBack) {
        Text(stringResource(R.string.rtmp_server_intro), style = MaterialTheme.typography.bodySmall)
        Text(
            stringResource(R.string.rtmp_server_unencrypted_warning),
            color = MaterialTheme.colorScheme.tertiary,
            style = MaterialTheme.typography.bodySmall,
        )
        SwitchRow(stringResource(R.string.enabled), rtmpServer.enabled) { on ->
            store.update { it.copy(rtmpServer = it.rtmpServer.copy(enabled = on)) }
        }
        if (rtmpServer.enabled) {
            Text(stringResource(R.string.rtmp_server_disable_to_edit), style = MaterialTheme.typography.bodySmall)
            ingestState.error?.let { error ->
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            if (ingestState.running) {
                Text(
                    stringResource(
                        R.string.rtmp_server_listening,
                        ingestState.port,
                        ingestState.connectedStreamIds.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        OutlinedTextField(
            value = portText,
            onValueChange = { portText = it.trim() },
            enabled = !rtmpServer.enabled,
            label = { Text(stringResource(R.string.rtmp_server_port)) },
            isError = portError != null,
            supportingText = { Text(portError ?: stringResource(R.string.rtmp_server_port_help)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        val parsedPort = portText.toIntOrNull()
        OutlinedButton(
            enabled = !rtmpServer.enabled && portError == null && parsedPort != null && parsedPort != rtmpServer.port,
            onClick = {
                parsedPort?.let { port ->
                    store.update { it.copy(rtmpServer = it.rtmpServer.copy(port = port)) }
                }
            },
        ) { Text(stringResource(R.string.save)) }
        SwitchRow(
            stringResource(R.string.rtmp_server_software_decoding),
            database.ingestsSoftwareVideoDecoding,
        ) { on ->
            store.update { it.copy(ingestsSoftwareVideoDecoding = on) }
        }
        Text(stringResource(R.string.rtmp_server_software_decoding_help), style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.streams), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(enabled = !rtmpServer.enabled, onClick = { creating = true }) {
                Text(stringResource(R.string.add_stream))
            }
        }
        Text(stringResource(R.string.rtmp_server_streams_help), style = MaterialTheme.typography.bodySmall)
        if (rtmpServer.streams.isEmpty()) {
            Text(stringResource(R.string.rtmp_server_no_streams), style = MaterialTheme.typography.bodySmall)
        }
        for (stream in rtmpServer.streams) {
            val connected = stream.id in ingestState.connectedStreamIds
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { editingStreamId = stream.id },
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stream.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(
                            if (connected) R.string.rtmp_stream_connected else R.string.rtmp_stream_disconnected,
                            stream.latency,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(enabled = !rtmpServer.enabled, onClick = { deleting = stream }) {
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }

    if (creating) {
        val existingKeys = rtmpServer.streams.map { resolveStreamKey(store, it.streamKey) }.toSet()
        CreateRtmpServerStreamDialog(
            existingNames = rtmpServer.streams.map { it.name },
            existingKeys = existingKeys,
            onCreate = { name, key ->
                val created = SettingsRtmpServerStream(name = name, streamKey = key)
                store.update { it.copy(rtmpServer = it.rtmpServer.copy(streams = it.rtmpServer.streams + created)) }
                creating = false
                editingStreamId = created.id
            },
            onDismiss = { creating = false },
        )
    }

    deleting?.let { target ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.delete_stream_title, target.name)) },
            confirmButton = {
                TextButton(onClick = {
                    store.update { db ->
                        db.copy(rtmpServer = db.rtmpServer.copy(streams = db.rtmpServer.streams.filterNot { it.id == target.id }))
                    }
                    deleting = null
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun CreateRtmpServerStreamDialog(
    existingNames: List<String>,
    existingKeys: Set<String>,
    onCreate: (name: String, key: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(makeUniqueName("My stream", existingNames)) }
    var streamKey by remember {
        mutableStateOf(
            generateSequence { randomHumanString() }.first { it !in existingKeys },
        )
    }
    val trimmedName = name.trim()
    val nameError = when {
        trimmedName.isEmpty() -> stringResource(R.string.rtmp_error_empty)
        trimmedName in existingNames -> stringResource(R.string.rtmp_error_in_use)
        else -> null
    }
    val keyError = IngestValidators.streamKey(streamKey, existingKeys)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rtmp_create_stream)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.stream_name)) },
                    isError = nameError != null,
                    supportingText = nameError?.let { { Text(it) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecretTextField(
                    label = stringResource(R.string.rtmp_stream_key),
                    value = streamKey,
                    onValueChange = { streamKey = it.trim() },
                    supportingText = keyError,
                )
                if (keyError == null && IngestValidators.isWeakStreamKey(streamKey)) {
                    Text(
                        stringResource(R.string.rtmp_weak_key_warning),
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = nameError == null && keyError == null,
                onClick = { onCreate(trimmedName, streamKey.trim()) },
            ) { Text(stringResource(R.string.rtmp_create)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun RtmpServerStreamScreen(store: SettingsStore, streamId: UUID, onBack: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val ingestState by IngestController.state.collectAsState()
    val rtmpServer = database.rtmpServer
    val stream = rtmpServer.streams.firstOrNull { it.id == streamId } ?: return onBack()
    val otherNames = rtmpServer.streams.filter { it.id != streamId }.map { it.name }
    val otherKeys = rtmpServer.streams.filter { it.id != streamId }.map { resolveStreamKey(store, it.streamKey) }.toSet()

    val savedKey = remember(stream.streamKey) { resolveStreamKey(store, stream.streamKey) }
    var name by remember(stream.id, stream.name) { mutableStateOf(stream.name) }
    var streamKey by remember(stream.id, stream.streamKey) { mutableStateOf(savedKey) }
    var latencyText by remember(stream.id, stream.latency) { mutableStateOf(stream.latency.toString()) }
    var addressRefresh by remember { mutableIntStateOf(0) }
    // Saved stream keys need the screen lock to be shown, edited or copied (once per visit).
    var unlocked by remember(streamId) { mutableStateOf(false) }
    val keyLocked = SecretUnlock.needsUnlockSecret(savedKey, unlocked)
    fun unlockThen(action: () -> Unit) {
        if (keyLocked) {
            SecretUnlock.authenticate(context) {
                unlocked = true
                action()
            }
        } else {
            action()
        }
    }

    fun updateStream(transform: (SettingsRtmpServerStream) -> SettingsRtmpServerStream) {
        store.update { db ->
            db.copy(
                rtmpServer = db.rtmpServer.copy(
                    streams = db.rtmpServer.streams.map { if (it.id == streamId) transform(it) else it },
                ),
            )
        }
    }

    val trimmedName = name.trim()
    val nameError = when {
        trimmedName.isEmpty() -> stringResource(R.string.rtmp_error_empty)
        trimmedName in otherNames -> stringResource(R.string.rtmp_error_in_use)
        else -> null
    }
    val keyError = IngestValidators.streamKey(streamKey, otherKeys)
    val latencyError = IngestValidators.latency(latencyText)
    val parsedLatency = latencyText.toIntOrNull()

    val connected = stream.id in ingestState.connectedStreamIds
    val publishEntries = remember(addressRefresh, rtmpServer.port, savedKey, stream.id) {
        IngestController.publishUrlEntries(stream.id, store, context)
    }

    Page(title = stream.name, onBack = onBack) {
        if (rtmpServer.enabled) {
            Text(stringResource(R.string.rtmp_server_disable_to_edit), style = MaterialTheme.typography.bodySmall)
        }
        Text(
            stringResource(if (connected) R.string.rtmp_stream_connected else R.string.rtmp_stream_disconnected, stream.latency),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            enabled = !rtmpServer.enabled,
            label = { Text(stringResource(R.string.stream_name)) },
            isError = nameError != null,
            supportingText = { Text(nameError ?: stringResource(R.string.rtmp_stream_name_help)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !rtmpServer.enabled && nameError == null && trimmedName != stream.name,
            onClick = { updateStream { it.copy(name = trimmedName) } },
        ) { Text(stringResource(R.string.save)) }

        key(stream.streamKey) {
            SecretTextField(
                label = stringResource(R.string.rtmp_stream_key),
                value = streamKey,
                onValueChange = { if (!rtmpServer.enabled && !keyLocked) streamKey = it.trim() },
                supportingText = keyError,
                locked = keyLocked,
                onUnlock = { unlockThen {} },
            )
        }
        if (keyError == null && IngestValidators.isWeakStreamKey(streamKey)) {
            Text(
                stringResource(R.string.rtmp_weak_key_warning),
                color = MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !rtmpServer.enabled && !keyLocked && keyError == null && streamKey.trim() != savedKey,
                onClick = { updateStream { it.copy(streamKey = streamKey.trim()) } },
            ) { Text(stringResource(R.string.save)) }
            OutlinedButton(
                enabled = !rtmpServer.enabled,
                onClick = {
                    unlockThen {
                        streamKey = generateSequence { randomHumanString() }.first { it !in otherKeys }
                    }
                },
            ) { Text(stringResource(R.string.rtmp_generate_key)) }
        }

        OutlinedTextField(
            value = latencyText,
            onValueChange = { latencyText = it.trim() },
            enabled = !rtmpServer.enabled,
            label = { Text(stringResource(R.string.rtmp_latency_ms)) },
            isError = latencyError != null,
            supportingText = { Text(latencyError ?: stringResource(R.string.rtmp_latency_help)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            enabled = !rtmpServer.enabled && latencyError == null && parsedLatency != null && parsedLatency != stream.latency,
            onClick = { parsedLatency?.let { ms -> updateStream { it.copy(latency = ms) } } },
        ) { Text(stringResource(R.string.save)) }

        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.rtmp_publish_urls),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { addressRefresh += 1 }) { Text(stringResource(R.string.rtmp_refresh_urls)) }
        }
        Text(
            stringResource(R.string.rtmp_server_unencrypted_warning),
            color = MaterialTheme.colorScheme.tertiary,
            style = MaterialTheme.typography.bodySmall,
        )
        Text(stringResource(R.string.rtmp_publish_urls_help), style = MaterialTheme.typography.bodySmall)
        val clipLabel = stringResource(R.string.rtmp_publish_urls)
        when {
            savedKey.isEmpty() -> Text(stringResource(R.string.rtmp_set_key_first), style = MaterialTheme.typography.bodySmall)
            publishEntries.isEmpty() -> Text(stringResource(R.string.rtmp_no_wifi_address), style = MaterialTheme.typography.bodySmall)
            else -> {
                for (entry in publishEntries) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(entry.maskedUrl, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = {
                            unlockThen {
                                SensitiveClipboard.copy(context, clipLabel, entry.fullUrl)
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    Toast.makeText(context, R.string.copied_cleared_soon, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }) { Text(stringResource(R.string.rtmp_copy_url)) }
                    }
                }
            }
        }
    }
}

private fun resolveStreamKey(store: SettingsStore, stored: String): String = try {
    store.resolve(stored).trim()
} catch (e: MissingSecretException) {
    ""
}
