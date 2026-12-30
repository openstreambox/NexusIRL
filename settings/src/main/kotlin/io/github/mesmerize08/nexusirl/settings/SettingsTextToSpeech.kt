// Port of Moblin/Various/Settings/SettingsChat.swift (text-to-speech types) @6c649424f.
@file:OptIn(ExperimentalSerializationApi::class)

package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SUuid
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreserving
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreservingSerializer
import io.github.mesmerize08.nexusirl.core.codable.SwiftRawValueEnum
import io.github.mesmerize08.nexusirl.core.codable.SwiftRawValueEnumSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/**
 * Upstream `SettingsChatFilter` (`usernamesToIgnore` in `SettingsChat.swift` @6c649424f).
 * Used on Android for chat text-to-speech filtering while preserving all fields and unknown keys
 * across iOS settings round trips.
 */
@KeepGeneratedSerializer
@Serializable(with = SettingsChatFilter.Serializer::class)
data class SettingsChatFilter(
    val id: SUuid = UUID.randomUUID(),
    val enabled: Boolean = true,
    @SerialName("value")
    val user: String = "",
    @SerialName("messageWords")
    val messageStartWords: List<String> = emptyList(),
    @SerialName("showOnScreen")
    val showInChat: Boolean = true,
    val showInActivityFeed: Boolean = false,
    val textToSpeech: Boolean = true,
    val chatBot: Boolean = true,
    val poll: Boolean = true,
    val print: Boolean = true,
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsChatFilter>(generatedSerializer())
}

/** Upstream `SettingsVoiceType`. Unknown values fall back to [APPLE], as upstream. */
@Serializable(with = SettingsVoiceType.Serializer::class)
enum class SettingsVoiceType(override val rawValue: String) : SwiftRawValueEnum {
    APPLE("apple"),
    TTS_MONSTER("ttsMonster"),
    ELEVEN_LABS("elevenLabs"),
    ;

    object Serializer : SwiftRawValueEnumSerializer<SettingsVoiceType>("SettingsVoiceType", entries, APPLE)
}

/** Upstream `SettingsVoiceApple`: on-device voice identifier (Apple on iOS, Android TTS name here). */
@KeepGeneratedSerializer
@Serializable(with = SettingsVoiceApple.Serializer::class)
data class SettingsVoiceApple(val voice: String = "", @Transient override var extra: JsonObject = JsonObject(emptyMap())) :
    SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsVoiceApple>(generatedSerializer())
}

/** Upstream `SettingsVoiceTtsMonster`: kept for iOS settings import/export round trips. */
@KeepGeneratedSerializer
@Serializable(with = SettingsVoiceTtsMonster.Serializer::class)
data class SettingsVoiceTtsMonster(
    val name: String = "",
    val voiceId: String = "",
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsVoiceTtsMonster>(generatedSerializer())
}

/** Upstream `SettingsVoiceElevenLabs`: kept for iOS settings import/export round trips. */
@KeepGeneratedSerializer
@Serializable(with = SettingsVoiceElevenLabs.Serializer::class)
data class SettingsVoiceElevenLabs(
    val name: String = "",
    val voiceId: String = "",
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsVoiceElevenLabs>(generatedSerializer())
}

/**
 * Upstream `SettingsVoice`: selected voice per language. Also decodes the legacy Moblin
 * `[String: String]` format (where each language mapped directly to an Apple voice identifier).
 */
@KeepGeneratedSerializer
@Serializable(with = SettingsVoice.Serializer::class)
data class SettingsVoice(
    val type: SettingsVoiceType = SettingsVoiceType.APPLE,
    val apple: SettingsVoiceApple = SettingsVoiceApple(),
    val ttsMonster: SettingsVoiceTtsMonster = SettingsVoiceTtsMonster(),
    val elevenLabs: SettingsVoiceElevenLabs = SettingsVoiceElevenLabs(),
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : KSerializer<SettingsVoice> {
        private val preserving = object : SwiftPreservingSerializer<SettingsVoice>(generatedSerializer()) {}
        override val descriptor: SerialDescriptor = preserving.descriptor

        override fun serialize(encoder: Encoder, value: SettingsVoice) = preserving.serialize(encoder, value)

        override fun deserialize(decoder: Decoder): SettingsVoice {
            val jsonDecoder = decoder as? JsonDecoder ?: return preserving.deserialize(decoder)
            val element = jsonDecoder.decodeJsonElement()
            if (element is JsonPrimitive && element.isString) {
                return SettingsVoice(type = SettingsVoiceType.APPLE, apple = SettingsVoiceApple(voice = element.content))
            }
            return jsonDecoder.json.decodeFromJsonElement(preserving, element)
        }
    }
}

/** Upstream `SettingsTtsMonster`: kept for iOS settings import/export (not used on Android). */
@KeepGeneratedSerializer
@Serializable(with = SettingsTtsMonster.Serializer::class)
data class SettingsTtsMonster(val apiToken: String = "", @Transient override var extra: JsonObject = JsonObject(emptyMap())) :
    SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsTtsMonster>(generatedSerializer())
}

/** Upstream `SettingsElevenLabs`: kept for iOS settings import/export (not used on Android). */
@KeepGeneratedSerializer
@Serializable(with = SettingsElevenLabs.Serializer::class)
data class SettingsElevenLabs(val apiKey: String = "", @Transient override var extra: JsonObject = JsonObject(emptyMap())) :
    SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsElevenLabs>(generatedSerializer())
}
