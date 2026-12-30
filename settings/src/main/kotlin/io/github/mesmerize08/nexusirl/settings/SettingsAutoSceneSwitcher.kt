// Port of Moblin/Various/Settings/SettingsScene.swift @6c649424f (auto scene switchers).
@file:OptIn(ExperimentalSerializationApi::class)

package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SUuid
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreserving
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreservingSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.UUID

private val EMPTY_EXTRA = JsonObject(emptyMap())

/** Upstream `SettingsAutoSceneSwitcherScene`: one scene entry and its hold time in seconds. */
@KeepGeneratedSerializer
@Serializable(with = SettingsAutoSceneSwitcherScene.Serializer::class)
data class SettingsAutoSceneSwitcherScene(
    val id: SUuid = UUID.randomUUID(),
    val sceneId: SUuid? = null,
    val time: Int = DEFAULT_TIME,
    @Transient override var extra: JsonObject = EMPTY_EXTRA,
) : SwiftPreserving {
    // Upstream calls generic KeyedEncodingContainer.encode(_:forKey:) for sceneId, emitting explicit null.
    object Serializer : SwiftPreservingSerializer<SettingsAutoSceneSwitcherScene>(generatedSerializer()) {
        override fun serialize(encoder: Encoder, value: SettingsAutoSceneSwitcherScene) {
            val jsonEncoder = encoder as? JsonEncoder
                ?: throw SerializationException("${descriptor.serialName} supports JSON only")
            val modelled = jsonEncoder.json.encodeToJsonElement(generatedSerializer(), value).jsonObject
            val withNull = if (value.sceneId == null) modelled + ("sceneId" to JsonNull) else modelled
            jsonEncoder.encodeJsonElement(JsonObject(value.extra + withNull))
        }
    }

    companion object {
        const val DEFAULT_TIME = 15
    }
}

/** Upstream `SettingsAutoSceneSwitcher`: one named list of scenes to cycle through automatically. */
@KeepGeneratedSerializer
@Serializable(with = SettingsAutoSceneSwitcher.Serializer::class)
data class SettingsAutoSceneSwitcher(
    val id: SUuid = UUID.randomUUID(),
    val name: String = BASE_NAME,
    val shuffle: Boolean = false,
    val scenes: List<SettingsAutoSceneSwitcherScene> = emptyList(),
    @Transient override var extra: JsonObject = EMPTY_EXTRA,
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsAutoSceneSwitcher>(generatedSerializer())

    companion object {
        const val BASE_NAME = "My switcher"
    }
}

/** Upstream `SettingsAutoSceneSwitchers`: all configured switchers and the currently selected id (null = off). */
@KeepGeneratedSerializer
@Serializable(with = SettingsAutoSceneSwitchers.Serializer::class)
data class SettingsAutoSceneSwitchers(
    val switcherId: SUuid? = null,
    val switchers: List<SettingsAutoSceneSwitcher> = emptyList(),
    @Transient override var extra: JsonObject = EMPTY_EXTRA,
) : SwiftPreserving {
    // Upstream calls generic KeyedEncodingContainer.encode(_:forKey:) for switcherId, emitting explicit null.
    object Serializer : SwiftPreservingSerializer<SettingsAutoSceneSwitchers>(generatedSerializer()) {
        override fun serialize(encoder: Encoder, value: SettingsAutoSceneSwitchers) {
            val jsonEncoder = encoder as? JsonEncoder
                ?: throw SerializationException("${descriptor.serialName} supports JSON only")
            val modelled = jsonEncoder.json.encodeToJsonElement(generatedSerializer(), value).jsonObject
            val withNull = if (value.switcherId == null) modelled + ("switcherId" to JsonNull) else modelled
            jsonEncoder.encodeJsonElement(JsonObject(value.extra + withNull))
        }
    }
}
