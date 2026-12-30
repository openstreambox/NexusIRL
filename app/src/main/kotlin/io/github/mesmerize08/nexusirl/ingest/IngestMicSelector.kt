// Port of Moblin/Various/Model/ModelAudio.swift @6c649424f (network mic selection,
// switchMicIfNeededAfterSceneSwitch and switchMicIfNeededAfterNetworkCameraChange).
package io.github.mesmerize08.nexusirl.ingest

/**
 * Pure mic choice policy combining connected network mics (RTMP streams, highest priority) with
 * hardware microphones, supporting auto-switch, manual picks and per-scene mic overrides.
 */
object IngestMicSelector {
    enum class Reason {
        INIT,
        DEVICES_OR_INGEST_CHANGED,
        SCENE_CHANGED,
        MANUAL,
    }

    data class Result<T>(val selected: T?, val defaultMicId: String?)

    fun <T> choose(
        mics: List<T>,
        id: (T) -> String,
        priority: (T) -> Int,
        currentId: String?,
        previousIds: Set<String>,
        defaultMicId: String?,
        autoSwitch: Boolean,
        sceneOverrideMicId: String?,
        reason: Reason,
        manualId: String? = null,
    ): Result<T> {
        fun byId(target: String?): T? = target?.takeIf { it.isNotEmpty() }?.let { wanted -> mics.firstOrNull { id(it) == wanted } }
        val highest = mics.maxByOrNull(priority)
        val current = byId(currentId)
        val sceneOverride = byId(sceneOverrideMicId)
        val savedDefault = byId(defaultMicId)

        return when (reason) {
            Reason.MANUAL -> {
                val picked = byId(manualId) ?: current ?: highest
                Result(picked, picked?.let(id) ?: defaultMicId)
            }

            Reason.INIT -> {
                val baseDefault = savedDefault ?: highest
                val selected = sceneOverride ?: baseDefault
                Result(selected, baseDefault?.let(id) ?: defaultMicId)
            }

            Reason.SCENE_CHANGED -> {
                if (!autoSwitch) {
                    val selected = current ?: savedDefault ?: highest
                    Result(selected, defaultMicId)
                } else {
                    val selected = sceneOverride ?: savedDefault ?: highest
                    Result(selected, defaultMicId)
                }
            }

            Reason.DEVICES_OR_INGEST_CHANGED -> {
                if (!autoSwitch) {
                    val selected = current ?: savedDefault ?: highest
                    Result(selected, defaultMicId)
                } else if (sceneOverride != null) {
                    val added = mics.filter { id(it) !in previousIds }.maxByOrNull(priority)
                    val nextDefault = if (added != null && (savedDefault == null || priority(added) > priority(savedDefault))) {
                        id(added)
                    } else {
                        savedDefault?.let(id) ?: highest?.let(id) ?: defaultMicId
                    }
                    Result(sceneOverride, nextDefault)
                } else {
                    val added = mics.filter { id(it) !in previousIds }.maxByOrNull(priority)
                    val selected = when {
                        added != null && (current == null || priority(added) > priority(current)) -> added
                        current != null -> current
                        else -> savedDefault ?: highest
                    }
                    Result(selected, selected?.let(id) ?: defaultMicId)
                }
            }
        }
    }
}
