// Port of Moblin/Various/Model/ModelAutoSceneSwitcher.swift @6c649424f.
package io.github.mesmerize08.nexusirl.scene

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcherScene
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitchers
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import java.util.UUID

/**
 * Automatic scene switching rules (no Android dependencies).
 *
 * Cycles through the chosen [SettingsAutoSceneSwitcher]'s entries in order (or shuffled without
 * picking the same entry twice in a row across cycle boundaries), skipping disabled/deleted scenes
 * and scenes whose video source is inactive, and leaving immediately when the active scene's video
 * source is lost.
 *
 * Differences from upstream:
 * - [onVideoSourceDisconnected] checks the currently selected scene first (falling back to the
 *   current switcher entry's `sceneId` rather than passing `currentSwitcherSceneId` directly as
 *   upstream does) and forces a switch only when that source was active and became inactive.
 * - Re-entering a scene already on air starts the entry's hold time without calling [selectScene].
 * - Shuffle defers a repeat of the previous entry until an eligible alternative is found (only
 *   reusing it if it is the sole eligible entry).
 * - Entry times `<= 0` (e.g. from an imported file) fall back to [FALLBACK_TIME_SECONDS] at
 *   runtime so they cannot cause a switch storm.
 * - "No scene to auto switch to" is logged once per unavailable stretch, not every second.
 * - A scene lost on air while no other scene is usable stays on air, and every [update] tries again
 *   regardless of its hold time, until another scene is usable, the source recovers, or the user
 *   selects a scene or changes the switcher. Attempts that find nothing do not use up the round.
 * - A saved `switcherId` that does not match any configured switcher is treated as off, and
 *   [setSwitcher] refuses unknown ids.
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
    var currentSwitcherId: UUID? = resolvedSwitcherId(readSwitchers())
        private set

    internal var currentSwitcherSceneId: UUID? = null
        private set

    private var switchTimeNanos: Long? = null
    private val sceneIds = ArrayList<UUID>()
    private var loggedNoScene = false
    private var lastObservedOnAirSceneId: UUID? = null
    private var lastObservedOnAirActive = false

    /** The source of [lastObservedOnAirSceneId] was lost while on air and has not come back. */
    private var onAirSourceLost = false

    private fun resolvedSwitcherId(switchers: SettingsAutoSceneSwitchers): UUID? =
        switchers.switcherId?.takeIf { id -> switchers.switchers.any { it.id == id } }

    private fun activeSwitcher(): SettingsAutoSceneSwitcher? {
        val switcherId = currentSwitcherId ?: return null
        return readSwitchers().switchers.firstOrNull { it.id == switcherId }
    }

    /**
     * Upstream `setAutoSceneSwitcher(id:)`: selects a configured switcher (or null to turn off).
     * Returns false without changing state when [id] does not match any configured switcher.
     */
    fun setSwitcher(id: UUID?): Boolean {
        if (id != null && readSwitchers().switchers.none { it.id == id }) {
            return false
        }
        if (currentSwitcherId != id) {
            currentSwitcherSceneId = null
        }
        currentSwitcherId = id
        switchTimeNanos = clock.nanoTime()
        sceneIds.clear()
        loggedNoScene = false
        syncObservedOnAir(selectedSceneId())
        return true
    }

    /**
     * Records a manual or external scene selection so subsequent source-loss checks know whether
     * that scene's source was already inactive (manual wait) or became lost while on air.
     */
    fun onSelectedSceneChanged(sceneId: UUID?) {
        if (sceneId != lastObservedOnAirSceneId) {
            syncObservedOnAir(sceneId)
        }
    }

    /**
     * Records that [sceneId] was selected, also when it is the scene already on air: selecting a
     * scene whose source is lost means waiting for it, which [onSelectedSceneChanged] cannot tell.
     */
    fun onSceneSelected(sceneId: UUID) = syncObservedOnAir(sceneId)

    /**
     * Synchronizes runtime state with updated settings (edits while running or settings import).
     * Ordinary edits retain what is left of the current round; new entries arrive on the next
     * refill. When [reset] is true (settings import) or the resolved switcher id changed, the
     * queue and hold timer reset.
     */
    fun onSettingsChanged(reset: Boolean = false) {
        val configuredId = resolvedSwitcherId(readSwitchers())
        if (reset || configuredId != currentSwitcherId) {
            currentSwitcherId = configuredId
            currentSwitcherSceneId = null
            switchTimeNanos = clock.nanoTime()
            sceneIds.clear()
            loggedNoScene = false
            syncObservedOnAir(selectedSceneId())
        }
    }

    /** Upstream `updateAutoSceneSwitcher(now:forceSwitch:)`: call once per second (or on loss). */
    fun update(forceSwitch: Boolean = false) {
        val autoSwitcher = activeSwitcher() ?: return
        val lostOnAir = isOnAirSourceLost(autoSwitcher)
        val now = clock.nanoTime()
        val dueAt = switchTimeNanos
        if (dueAt != null && !forceSwitch && !lostOnAir && now < dueAt) {
            return
        }
        val restOfRound = ArrayList(sceneIds)
        fillIfNeeded(autoSwitcher)
        if (!trySwitchToNextScene(autoSwitcher, now)) {
            fillIfNeeded(autoSwitcher)
            if (!trySwitchToNextScene(autoSwitcher, now)) {
                sceneIds.addAll(restOfRound)
                if (!loggedNoScene) {
                    loggedNoScene = true
                    log("No scene to auto switch to")
                }
            }
        }
    }

    /**
     * Upstream `updateAutoSceneSwitcherVideoSourceDisconnected`: forces a switch only when the
     * scene on air was active and its video source is no longer active. When no scene is usable
     * then, [update] keeps trying.
     */
    fun onVideoSourceDisconnected() {
        val autoSwitcher = activeSwitcher() ?: return
        if (isOnAirSourceLost(autoSwitcher)) {
            update(forceSwitch = true)
        }
    }

    private fun currentOnAirSceneId(autoSwitcher: SettingsAutoSceneSwitcher): UUID? {
        selectedSceneId()?.let { return it }
        val entryId = currentSwitcherSceneId ?: return null
        return autoSwitcher.scenes.firstOrNull { it.id == entryId }?.sceneId
    }

    private fun syncObservedOnAir(sceneId: UUID?) {
        lastObservedOnAirSceneId = sceneId
        lastObservedOnAirActive = sceneId?.let(isSceneVideoSourceActive) == true
        onAirSourceLost = false
    }

    /**
     * Observes the scene on air: true from the moment its source goes from active to inactive until
     * the source recovers or another scene is on air. A scene that was already inactive when it was
     * selected is not lost: the user waits for it.
     */
    private fun isOnAirSourceLost(autoSwitcher: SettingsAutoSceneSwitcher): Boolean {
        val onAirId = currentOnAirSceneId(autoSwitcher)
        if (onAirId == null || onAirId != lastObservedOnAirSceneId) {
            syncObservedOnAir(onAirId)
            return false
        }
        val activeNow = isSceneVideoSourceActive(onAirId)
        if (activeNow && onAirSourceLost) {
            onAirSourceLost = false
            // One of the switcher's scenes is usable again: that stretch is over.
            if (autoSwitcher.scenes.any { it.sceneId == onAirId }) loggedNoScene = false
        } else if (!activeNow && lastObservedOnAirActive) {
            onAirSourceLost = true
        }
        lastObservedOnAirActive = activeNow
        return onAirSourceLost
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
        var deferredRepeat: Pair<SettingsAutoSceneSwitcherScene, UUID>? = null
        while (sceneIds.isNotEmpty()) {
            val switcherSceneId = sceneIds.removeAt(sceneIds.lastIndex)
            val switcherScene = autoSwitcher.scenes.firstOrNull { it.id == switcherSceneId } ?: continue
            val sceneId = switcherScene.sceneId ?: continue
            if (sceneId !in enabledSceneIds || !isSceneVideoSourceActive(sceneId)) {
                continue
            }
            if (autoSwitcher.shuffle && switcherSceneId == currentSwitcherSceneId && deferredRepeat == null) {
                deferredRepeat = switcherScene to sceneId
                continue
            }
            if (deferredRepeat != null) {
                sceneIds.add(0, deferredRepeat.first.id)
            }
            applyEntry(switcherScene, sceneId, nowNanos)
            return true
        }
        if (deferredRepeat != null) {
            applyEntry(deferredRepeat.first, deferredRepeat.second, nowNanos)
            return true
        }
        return false
    }

    private fun applyEntry(switcherScene: SettingsAutoSceneSwitcherScene, sceneId: UUID, nowNanos: Long) {
        val alreadyOnAir = selectedSceneId()?.let { it == sceneId } == true
        if (!alreadyOnAir) {
            selectScene(sceneId)
        }
        val holdSeconds = if (switcherScene.time > 0) switcherScene.time else FALLBACK_TIME_SECONDS
        switchTimeNanos = nowNanos + holdSeconds.toLong() * NANOS_PER_SECOND
        currentSwitcherSceneId = switcherScene.id
        lastObservedOnAirSceneId = sceneId
        lastObservedOnAirActive = true
        onAirSourceLost = false
        loggedNoScene = false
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
