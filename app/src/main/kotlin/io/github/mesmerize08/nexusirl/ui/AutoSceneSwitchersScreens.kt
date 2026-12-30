// Port of Moblin/View/Settings/Scenes/AutoSwitchers/AutoSwitchersSettingsView.swift and
// Moblin/View/ControlBar/QuickButton/QuickButtonAutoSceneSwitcherView.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.remote.StatusFormat
import io.github.mesmerize08.nexusirl.scene.AutoSceneSwitcherController
import io.github.mesmerize08.nexusirl.settings.MoblinSettingsUrl.Companion.makeUniqueName
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcherScene
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import java.util.UUID

/** Upstream `SwitcherTimePickerView` durations (seconds). */
internal val AUTO_SWITCHER_TIMES = listOf(5, 10, 15, 30, 45, 60, 90, 120, 180, 240, 300)

/** Short duration matching upstream's `formatShortDuration` (e.g. "15s", "1m 30s", "5m"). */
internal fun formatAutoSwitcherDuration(seconds: Int): String = StatusFormat.uptime(seconds.coerceAtLeast(0).toLong())

/** List of auto scene switchers, with an optional current-switcher selector (upstream `AutoSwitchersView`). */
@Composable
fun AutoSwitchersScreen(store: SettingsStore, showSelector: Boolean, onEdit: (UUID) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val currentSwitcherId by AutoSceneSwitcherController.currentSwitcherId.collectAsState()
    val switchers = database.autoSceneSwitchers.switchers
    val noneLabel = stringResource(R.string.auto_scene_switcher_none)

    fun move(index: Int, offset: Int) {
        val target = index + offset
        if (target !in switchers.indices) return
        store.update { db ->
            val list = db.autoSceneSwitchers.switchers.toMutableList()
            val item = list.removeAt(index)
            list.add(target, item)
            db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = list))
        }
    }

    Page(
        title = stringResource(R.string.auto_scene_switchers),
        onBack = onBack,
        actions = {
            Button(onClick = {
                val created = SettingsAutoSceneSwitcher(
                    name = makeUniqueName(SettingsAutoSceneSwitcher.BASE_NAME, switchers.map { it.name }),
                )
                store.update { db ->
                    db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = db.autoSceneSwitchers.switchers + created))
                }
                onEdit(created.id)
            }) { Text(stringResource(R.string.create)) }
        },
    ) {
        if (showSelector) {
            val options: List<UUID?> = listOf(null) + switchers.map { it.id }
            val selectedId = currentSwitcherId?.takeIf { id -> switchers.any { it.id == id } }
            ChoiceField(
                label = stringResource(R.string.auto_scene_switcher_current),
                value = selectedId,
                options = options,
                display = { id ->
                    if (id == null) noneLabel else switchers.firstOrNull { it.id == id }?.name ?: noneLabel
                },
                onChange = { id -> AutoSceneSwitcherController.setSwitcher(context, id) },
            )
            HorizontalDivider()
        }
        if (switchers.isEmpty()) {
            Text(stringResource(R.string.auto_scene_switchers_empty), style = MaterialTheme.typography.bodySmall)
        }
        switchers.forEachIndexed { index, switcher ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f).clickable { onEdit(switcher.id) }) {
                    Text(switcher.name, style = MaterialTheme.typography.titleMedium)
                    val summary = if (switcher.shuffle) {
                        "${switcher.scenes.size} ${stringResource(R.string.scenes).lowercase()} · ${stringResource(R.string.shuffle)}"
                    } else {
                        "${switcher.scenes.size} ${stringResource(R.string.scenes).lowercase()}"
                    }
                    Text(summary, style = MaterialTheme.typography.bodySmall)
                }
                TextButton(enabled = index > 0, onClick = { move(index, -1) }) { Text("↑") }
                TextButton(enabled = index < switchers.lastIndex, onClick = { move(index, 1) }) { Text("↓") }
                TextButton(onClick = { AutoSceneSwitcherController.deleteSwitcher(context, switcher.id) }) {
                    Text(stringResource(R.string.delete))
                }
            }
        }
    }
}

/** Editor for one auto scene switcher (upstream `AutoSwitcherSettingsView`). */
@Composable
fun AutoSwitcherEditorScreen(store: SettingsStore, switcherId: UUID, onBack: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val switcher = database.autoSceneSwitchers.switchers.firstOrNull { it.id == switcherId } ?: return onBack()
    val noneLabel = stringResource(R.string.auto_scene_switcher_none)
    var editingEntryId by remember { mutableStateOf<UUID?>(null) }

    fun update(transform: (SettingsAutoSceneSwitcher) -> SettingsAutoSceneSwitcher) {
        store.update { db ->
            val updated = db.autoSceneSwitchers.switchers.map { if (it.id == switcherId) transform(it) else it }
            db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = updated))
        }
    }

    fun moveEntry(index: Int, offset: Int) {
        val target = index + offset
        if (target !in switcher.scenes.indices) return
        update { current ->
            val list = current.scenes.toMutableList()
            val item = list.removeAt(index)
            list.add(target, item)
            current.copy(scenes = list)
        }
    }

    Page(
        title = stringResource(R.string.auto_scene_switcher),
        onBack = onBack,
        actions = {
            TextButton(onClick = {
                AutoSceneSwitcherController.deleteSwitcher(context, switcherId)
                onBack()
            }) { Text(stringResource(R.string.delete)) }
        },
    ) {
        OutlinedTextField(
            value = switcher.name,
            onValueChange = { name -> update { it.copy(name = name) } },
            label = { Text(stringResource(R.string.stream_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        SwitchRow(stringResource(R.string.shuffle), switcher.shuffle) { on ->
            update { it.copy(shuffle = on) }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.scenes), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = {
                val entry = SettingsAutoSceneSwitcherScene()
                update { it.copy(scenes = it.scenes + entry) }
                editingEntryId = entry.id
            }) { Text(stringResource(R.string.add)) }
        }
        switcher.scenes.forEachIndexed { index, entry ->
            val sceneName = entry.sceneId?.let { id -> database.scenes.firstOrNull { it.id == id }?.name } ?: noneLabel
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.weight(1f).clickable { editingEntryId = entry.id }) {
                    Text(sceneName, style = MaterialTheme.typography.bodyLarge)
                    Text(formatAutoSwitcherDuration(entry.time), style = MaterialTheme.typography.bodySmall)
                }
                TextButton(enabled = index > 0, onClick = { moveEntry(index, -1) }) { Text("↑") }
                TextButton(enabled = index < switcher.scenes.lastIndex, onClick = { moveEntry(index, 1) }) { Text("↓") }
                TextButton(onClick = {
                    update { current -> current.copy(scenes = current.scenes.filterNot { it.id == entry.id }) }
                }) { Text(stringResource(R.string.remove)) }
            }
        }
    }

    editingEntryId?.let { entryId ->
        val entry = switcher.scenes.firstOrNull { it.id == entryId }
        if (entry == null) {
            editingEntryId = null
        } else {
            AutoSwitcherSceneEntryDialog(
                entry = entry,
                scenes = database.scenes,
                onChange = { updatedEntry ->
                    update { current ->
                        current.copy(scenes = current.scenes.map { if (it.id == entryId) updatedEntry else it })
                    }
                },
                onDismiss = { editingEntryId = null },
            )
        }
    }
}

@Composable
private fun AutoSwitcherSceneEntryDialog(
    entry: SettingsAutoSceneSwitcherScene,
    scenes: List<SettingsScene>,
    onChange: (SettingsAutoSceneSwitcherScene) -> Unit,
    onDismiss: () -> Unit,
) {
    val noneLabel = stringResource(R.string.auto_scene_switcher_none)
    val sceneOptions: List<UUID?> = listOf(null) + scenes.map { it.id }
    val selectedSceneId = entry.sceneId?.takeIf { id -> scenes.any { it.id == id } }
    val timeOptions = remember(entry.time) {
        if (entry.time in AUTO_SWITCHER_TIMES) AUTO_SWITCHER_TIMES else (AUTO_SWITCHER_TIMES + entry.time).sorted()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scene)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ChoiceField(
                    label = stringResource(R.string.scene),
                    value = selectedSceneId,
                    options = sceneOptions,
                    display = { id ->
                        if (id == null) noneLabel else scenes.firstOrNull { it.id == id }?.name ?: noneLabel
                    },
                    onChange = { sceneId -> onChange(entry.copy(sceneId = sceneId)) },
                )
                ChoiceField(
                    label = stringResource(R.string.time),
                    value = entry.time,
                    options = timeOptions,
                    display = ::formatAutoSwitcherDuration,
                    onChange = { time -> onChange(entry.copy(time = time)) },
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}

/** Quick button picker (upstream `QuickButtonAutoSceneSwitcherView`). */
@Composable
fun AutoSceneSwitcherPickerDialog(store: SettingsStore, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val database by store.database.collectAsState()
    val currentSwitcherId by AutoSceneSwitcherController.currentSwitcherId.collectAsState()
    val switchers = database.autoSceneSwitchers.switchers
    val noneLabel = stringResource(R.string.auto_scene_switcher_none)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.auto_scene_switcher)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable {
                        AutoSceneSwitcherController.setSwitcher(context, null)
                        onDismiss()
                    },
                ) {
                    RadioButton(selected = currentSwitcherId == null, onClick = {
                        AutoSceneSwitcherController.setSwitcher(context, null)
                        onDismiss()
                    })
                    Text(noneLabel)
                }
                for (switcher in switchers) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().clickable {
                            AutoSceneSwitcherController.setSwitcher(context, switcher.id)
                            onDismiss()
                        },
                    ) {
                        RadioButton(selected = currentSwitcherId == switcher.id, onClick = {
                            AutoSceneSwitcherController.setSwitcher(context, switcher.id)
                            onDismiss()
                        })
                        Text(switcher.name)
                    }
                }
                HorizontalDivider()
                TextButton(onClick = {
                    onDismiss()
                    onOpenSettings()
                }) { Text(stringResource(R.string.auto_scene_switchers)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
