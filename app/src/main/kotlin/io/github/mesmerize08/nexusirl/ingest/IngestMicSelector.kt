// Port of Moblin/Various/Model/ModelAudio.swift @6c649424f (network mic selection,
// switchMicIfNeededAfterSceneSwitch and switchMicIfNeededAfterNetworkCameraChange).
package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.settings.SettingsScene
import java.util.UUID

/**
 * Pure mic choice policy combining connected network mics (RTMP streams, in Moblin's configured
 * stream order) with hardware microphones, supporting auto-switch, manual picks and per-scene mic
 * overrides.
 *
 * A network microphone is never returned as [Result.defaultMicId]: the last hardware choice is
 * preserved and restored when network mics disconnect, while hardware-only behaviour matches
 * `MicrophoneChoice` (including `autoSwitch = false` when a hardware mic is unplugged).
 */
object IngestMicSelector {
    enum class Reason {
        INIT,
        DEVICES_OR_INGEST_CHANGED,
        SCENE_CHANGED,
        MANUAL,
    }

    data class Result<T>(val selected: T?, val defaultMicId: String?)

    /** Single source of truth for the scene currently in effect (selected enabled, else first enabled). */
    fun effectiveScene(scenes: List<SettingsScene>, selectedSceneId: UUID?): SettingsScene? {
        val enabled = scenes.filter { it.enabled }
        return enabled.firstOrNull { it.id == selectedSceneId } ?: enabled.firstOrNull()
    }

    /** The mic override id for [scene], or null if [scene] has no override. */
    fun sceneOverrideMicId(scene: SettingsScene?): String? = scene?.takeIf { it.overrideMic && it.micId.isNotEmpty() }?.micId

    fun <T> choose(
        mics: List<T>,
        id: (T) -> String,
        priority: (T) -> Int,
        isNetwork: (T) -> Boolean,
        currentId: String?,
        previousIds: Set<String>,
        defaultMicId: String?,
        autoSwitch: Boolean,
        sceneOverrideMicId: String?,
        reason: Reason,
        manualId: String? = null,
    ): Result<T> {
        fun byId(target: String?): T? = target?.takeIf { it.isNotEmpty() }?.let { wanted -> mics.firstOrNull { id(it) == wanted } }

        val hardware = mics.filterNot(isNetwork)
        val network = mics.filter(isNetwork)
        val highestHardware = hardware.maxByOrNull(priority)
        val highestNetwork = network.maxByOrNull(priority)
        val highest = highestNetwork ?: highestHardware
        val current = byId(currentId)
        val sceneOverride = byId(sceneOverrideMicId)
        val savedHardwareDefault = byId(defaultMicId)?.takeIf { !isNetwork(it) }
        val preservedHardwareId = defaultMicId?.takeIf { defId -> defId.isNotEmpty() && network.none { id(it) == defId } }
        val hardwareFallback = savedHardwareDefault ?: highestHardware

        return when (reason) {
            Reason.MANUAL -> {
                val picked = byId(manualId) ?: current ?: hardwareFallback ?: highest
                val nextDefault = if (picked != null && !isNetwork(picked)) {
                    id(picked)
                } else {
                    savedHardwareDefault?.let(id) ?: highestHardware?.let(id) ?: preservedHardwareId
                }
                Result(picked, nextDefault)
            }

            Reason.INIT -> {
                val baseHardware = savedHardwareDefault ?: highestHardware
                val selected = sceneOverride ?: baseHardware ?: highest
                Result(selected, baseHardware?.let(id) ?: preservedHardwareId)
            }

            Reason.SCENE_CHANGED -> {
                if (!autoSwitch) {
                    val selected = current ?: hardwareFallback ?: highest
                    val nextDefault = if (current == null && selected != null && !isNetwork(selected)) {
                        id(selected)
                    } else {
                        savedHardwareDefault?.let(id) ?: highestHardware?.let(id) ?: preservedHardwareId
                    }
                    Result(selected, nextDefault)
                } else {
                    val selected = sceneOverride ?: hardwareFallback ?: highest
                    val nextDefault = savedHardwareDefault?.let(id) ?: highestHardware?.let(id) ?: preservedHardwareId
                    Result(selected, nextDefault)
                }
            }

            Reason.DEVICES_OR_INGEST_CHANGED -> {
                val added = mics.filter { id(it) !in previousIds }.maxByOrNull(priority)
                val addedHardware = hardware.filter { id(it) !in previousIds }.maxByOrNull(priority)
                val addedBeatsSaved = addedHardware != null &&
                    (savedHardwareDefault == null || priority(addedHardware) > priority(savedHardwareDefault))
                if (!autoSwitch) {
                    val selected = current ?: hardwareFallback ?: highest
                    val nextDefault = if (selected != null && !isNetwork(selected)) {
                        id(selected)
                    } else {
                        savedHardwareDefault?.let(id) ?: highestHardware?.let(id) ?: preservedHardwareId
                    }
                    Result(selected, nextDefault)
                } else if (sceneOverride != null) {
                    val nextHardwareDefault = when {
                        addedBeatsSaved -> id(addedHardware!!)
                        savedHardwareDefault != null -> id(savedHardwareDefault)
                        else -> highestHardware?.let(id) ?: preservedHardwareId
                    }
                    Result(sceneOverride, nextHardwareDefault)
                } else {
                    val selected = when {
                        added != null && (current == null || priority(added) > priority(current)) -> added
                        current != null -> current
                        else -> highestNetwork ?: hardwareFallback
                    }
                    val nextDefault = when {
                        selected != null && !isNetwork(selected) -> id(selected)
                        addedBeatsSaved -> id(addedHardware!!)
                        savedHardwareDefault != null -> id(savedHardwareDefault)
                        else -> highestHardware?.let(id) ?: preservedHardwareId
                    }
                    Result(selected, nextDefault)
                }
            }
        }
    }
}
