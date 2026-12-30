// Port of Moblin/Various/Model/ModelAutoSceneSwitcher.swift @6c649424f.
package io.github.mesmerize08.nexusirl.scene

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitchers
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import java.util.UUID

/**
 * Automatic scene switching rules (no Android dependencies).
 *
 * Cycles through the chosen [SettingsAutoSceneSwitcher]'s entries in order (or shuffled without
 * picking the same entry twice in a row across cycle boundaries), skipping disabled/deleted scenes
 * and scenes whose video source is inactive, and leaving immediately when the active scene's video
 * source disconnects.
 *
 * Differences from upstream:
 * - [onVideoSourceDisconnected] resolves the current switcher entry's `sceneId` (and checks the
 *   actual selected scene if provided) before calling [isSceneVideoSourceActive], instead of
 *   passing the entry id `currentSwitcherSceneId` directly as upstream does.
 * - Entry times `<= 0` (e.g. from a hand-edited or imported file) are clamped to
 *   [FALLBACK_TIME_SECONDS] so they cannot cause a switch storm.
 * - "No scene to auto switch to" is logged once per unavailable stretch, not every second.
 */
class AutoSceneSwitcher(
    private val clock: HostClock,
    private val readSwitchers: () -> SettingsAutoSceneSwitchers,
    private val readScenes: () -> List<SettingsScene>,
    private val isSceneVideoSourceActive: (UUID) -> Boolean,
    private val selectScene: (UUID) -> Unit,
    private val selectedSceneId: () -> UUID? = { null },
    private val shuffle: (MutableList<UUID>) -> Unit = { it.shuffle() },
    private val log: (String) -> Unit = {},
) {
    var currentSwitcherId: UUID? = readSwitchers().switcherId
        private set

    internal var currentSwitcherSceneId: UUID? = null
        private set

    private var switchTimeNanos: Long? = null
    private val sceneIds = ArrayList<UUID>()
    private var loggedNoScene = false
    private var lastObservedSwitcherSignature: SwitcherSignature? = snapshotSignature(currentSwitcherId)

    private data class SwitcherSignature(val id: UUID, val shuffle: Boolean, val entryIds: List<UUID>)

    private fun snapshotSignature(switcherId: UUID?): SwitcherSignature? {
        val switcher = switcherId?.let { id -> readSwitchers().switchers.firstOrNull { it.id == id } } ?: return null
        return SwitcherSignature(switcher.id, switcher.shuffle, switcher.scenes.map { it.id })
    }

    /** Upstream `setAutoSceneSwitcher(id:)`: selects a switcher (or null to turn off). */
    fun setSwitcher(id: UUID?) {
        if (currentSwitcherId != id) {
            currentSwitcherSceneId = null
        }
        currentSwitcherId = id
        switchTimeNanos = clock.nanoTime()
        sceneIds.clear()
        loggedNoScene = false
        lastObservedSwitcherSignature = snapshotSignature(id)
    }

    /**
     * Synchronizes runtime state with updated settings (edits while running or settings import).
     * When [reset] is true (settings import), the queue and hold timer are reset even if the new
     * file happens to reuse the same switcher id.
     */
    fun onSettingsChanged(reset: Boolean = false) {
        val configuredId = readSwitchers().switcherId
        if (reset || configuredId != currentSwitcherId) {
            currentSwitcherId = configuredId
            currentSwitcherSceneId = null
            switchTimeNanos = clock.nanoTime()
            sceneIds.clear()
            loggedNoScene = false
            lastObservedSwitcherSignature = snapshotSignature(configuredId)
            return
        }
        val signature = snapshotSignature(configuredId)
        if (signature != lastObservedSwitcherSignature) {
            lastObservedSwitcherSignature = signature
            // Keep the current scene's remaining hold time, but rebuild the remaining cycle from
            // the edited switcher's list/shuffle setting on the next switch.
            sceneIds.clear()
            loggedNoScene = false
        }
    }

    /** Upstream `updateAutoSceneSwitcher(now:forceSwitch:)`: call once per second (or on disconnect). */
    fun update(forceSwitch: Boolean = false) {
        val switcherId = currentSwitcherId ?: return
        val now = clock.nanoTime()
        val dueAt = switchTimeNanos
        if (dueAt != null && !forceSwitch && now < dueAt) {
            return
        }
        val autoSwitcher = readSwitchers().switchers.firstOrNull { it.id == switcherId } ?: return
        fillIfNeeded(autoSwitcher)
        if (!trySwitchToNextScene(autoSwitcher, now)) {
            fillIfNeeded(autoSwitcher)
            if (!trySwitchToNextScene(autoSwitcher, now)) {
                if (!loggedNoScene) {
                    loggedNoScene = true
                    log("No scene to auto switch to")
                }
            }
        }
    }

    /**
     * Upstream `updateAutoSceneSwitcherVideoSourceDisconnected`: leaves immediately when the
     * current scene's video source has gone inactive, and changes nothing when the scene on air is
     * still active.
     */
    fun onVideoSourceDisconnected() {
        val switcherId = currentSwitcherId ?: return
        val autoSwitcher = readSwitchers().switchers.firstOrNull { it.id == switcherId } ?: return
        val entryId = currentSwitcherSceneId ?: return
        val entrySceneId = autoSwitcher.scenes.firstOrNull { it.id == entryId }?.sceneId ?: return
        val sceneToCheck = selectedSceneId() ?: entrySceneId
        if (!isSceneVideoSourceActive(sceneToCheck)) {
            update(forceSwitch = true)
        }
    }

    private fun fillIfNeeded(autoSwitcher: SettingsAutoSceneSwitcher) {
        if (sceneIds.isNotEmpty()) {
            return
        }
        for (i in autoSwitcher.scenes.indices.reversed()) {
            sceneIds.add(autoSwitcher.scenes[i].id)
        }
        if (autoSwitcher.shuffle) {
            shuffle(sceneIds)
            if (sceneIds.size > 1 && sceneIds.lastOrNull() == currentSwitcherSceneId) {
                val repeated = sceneIds.removeAt(sceneIds.lastIndex)
                sceneIds.add(0, repeated)
            }
        }
    }

    private fun trySwitchToNextScene(autoSwitcher: SettingsAutoSceneSwitcher, nowNanos: Long): Boolean {
        val enabledSceneIds = readScenes().filter { it.enabled }.mapTo(HashSet()) { it.id }
        while (sceneIds.isNotEmpty()) {
            val switcherSceneId = sceneIds.removeAt(sceneIds.lastIndex)
            val switcherScene = autoSwitcher.scenes.firstOrNull { it.id == switcherSceneId } ?: continue
            val sceneId = switcherScene.sceneId ?: continue
            if (sceneId !in enabledSceneIds) {
                continue
            }
            if (!isSceneVideoSourceActive(sceneId)) {
                continue
            }
            selectScene(sceneId)
            val holdSeconds = if (switcherScene.time > 0) switcherScene.time else FALLBACK_TIME_SECONDS
            switchTimeNanos = nowNanos + holdSeconds.toLong() * NANOS_PER_SECOND
            currentSwitcherSceneId = switcherSceneId
            loggedNoScene = false
            return true
        }
        return false
    }

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** Minimum hold time used when an imported switcher entry has `time <= 0`. */
        const val FALLBACK_TIME_SECONDS = 5

        /** Runs while a switcher is selected and the app is visible, live or recording. */
        fun shouldTick(switcherId: UUID?, uiVisible: Boolean, live: Boolean, recording: Boolean): Boolean =
            switcherId != null && (uiVisible || live || recording)
    }
}
