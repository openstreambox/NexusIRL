// Port of Moblin/Various/Model/ModelAudio.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.settings.SettingsMics
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Which connected network microphone goes first. Moblin keeps all microphones in one list
 * (`mics.all`), puts each new one at its front and takes the first connected one. An imported list
 * is only read here: it stays in the settings, and in exports, as it was.
 */
internal object NetworkMicOrder {
    /** Microphone ids of an imported Moblin list, first choice first; empty without one. */
    fun savedIds(mics: SettingsMics): List<String> = (mics.extra["all"] as? JsonArray).orEmpty().mapNotNull { entry ->
        val mic = entry as? JsonObject ?: return@mapNotNull null
        val inputUid = mic.text("inputUid") ?: return@mapNotNull null
        "$inputUid ${mic.text("dataSourceID") ?: "0"}"
    }

    /**
     * [connected] in the order the streams were added. A mic missing in [savedIds] is one Moblin
     * would only now put at the front, so those come first, the newest stream before the others.
     */
    fun order(connected: List<NetworkMic>, savedIds: List<String>): List<NetworkMic> {
        val (saved, new) = connected.partition { savedIds.position(it) >= 0 }
        return new.asReversed() + saved.sortedBy { savedIds.position(it) }
    }

    private fun List<String>.position(mic: NetworkMic) = indexOfFirst { it.equals(mic.id, ignoreCase = true) }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
}
