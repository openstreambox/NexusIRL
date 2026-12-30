// Port of Moblin/Various/Settings/SettingsIngests.swift @97e26d2 (the RTMP server settings),
// Common/Various/Validate.swift (`isValidIngestLatency`, `isValidPort`), Moblin/Various/Utils/Utils.swift
// (`randomHumanString`) and Common/Various/CommonUtils.swift (`rtmpCamera`).
@file:OptIn(ExperimentalSerializationApi::class)

package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SUuid
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreserving
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreservingSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Upstream `SettingsRtmpServerStream`: one publisher the RTMP server accepts. The [streamKey] is
 * a secret (the credential store takes it out of `settings.json`).
 */
@KeepGeneratedSerializer
@Serializable(with = SettingsRtmpServerStream.Serializer::class)
data class SettingsRtmpServerStream(
    val id: SUuid = UUID.randomUUID(),
    val name: String = "My stream",
    val streamKey: String = "",
    /** Buffer in milliseconds. */
    val latency: Int = 2000,
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsRtmpServerStream>(generatedSerializer())

    /** Upstream `rtmpCamera(name:)`: how the stream is named as a camera and network mic. */
    val camera: String get() = "$name (RTMP)"

    /** Upstream `SettingsMicsMic.id` for this stream: `"<UUID> 0"`. */
    val micId: String get() = "${id.toString().uppercase(Locale.ROOT)} 0"

    val latencySeconds: Double get() = latency / 1000.0
}

/**
 * Upstream `SettingsRtmpServer`. An import never turns it [enabled] (see SettingsStore.import).
 *
 * [enabledChecked] is Android's addition, local to this device like `nexusirlAllowSettingsImport`:
 * set once the store has turned [enabled] off in a file written before NexusIRL had an RTMP
 * server (an iOS import could leave it on there, with no way to see it). Imports keep this
 * device's value and exports leave it out.
 */
@KeepGeneratedSerializer
@Serializable(with = SettingsRtmpServer.Serializer::class)
data class SettingsRtmpServer(
    val enabled: Boolean = false,
    val port: Int = 1935,
    val streams: List<SettingsRtmpServerStream> = emptyList(),
    @SerialName(ENABLED_CHECKED_KEY)
    val enabledChecked: Boolean = false,
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsRtmpServer>(generatedSerializer())

    companion object {
        const val ENABLED_CHECKED_KEY = "nexusirlEnabledChecked"
        const val APP_PATH = "/live"
        const val MIN_RECOMMENDED_KEY_LENGTH = 8
        const val MASKED_KEY = "••••••"

        /** Upstream `rtmpServerStreamUrl`: `rtmp://<host>:<port>/live/<key>`. */
        fun publishUrl(host: String, port: Int, streamKey: String): String {
            val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
            return "rtmp://$formattedHost:$port$APP_PATH/$streamKey"
        }

        /** Display URL with the stream key masked: `rtmp://<host>:<port>/live/••••••`. */
        fun maskedPublishUrl(host: String, port: Int): String = publishUrl(host, port, MASKED_KEY)
    }
}

/** Upstream `isValidIngestLatency`, `isValidPort`, `streamKeyInUseError` and `isValidNonEmpty`. */
object IngestValidators {
    fun latency(value: String): String? {
        val latency = value.toIntOrNull() ?: return "Not a number"
        if (latency < 5) return "Too small"
        if (latency > 10000) return "Too big"
        return null
    }

    fun port(value: String): String? {
        // Upstream parses a UInt: a sign or a value past its range is "Not a number".
        val port = value.takeIf { s -> s.isNotEmpty() && s.all { it in '0'..'9' } }?.toULongOrNull()
            ?: return "Not a number"
        if (port == 0uL) return "Too small"
        if (port > 65535uL) return "Too big"
        return null
    }

    fun streamKey(value: String, existingKeys: Collection<String>): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "Empty"
        if (trimmed in existingKeys) return "Already in use"
        return null
    }

    /** Short keys are accepted (decision 2) with a warning in the stream screen. */
    fun isWeakStreamKey(value: String): Boolean = value.trim().length in 1 until SettingsRtmpServer.MIN_RECOMMENDED_KEY_LENGTH
}

private val secureRandom = SecureRandom()

/** Upstream `randomHumanString`: 15 random bytes in Base64 without `+`, `/` and `=`. */
fun randomHumanString(): String {
    val bytes = ByteArray(15).also { secureRandom.nextBytes(it) }
    return Base64.getEncoder().encodeToString(bytes).replace(Regex("[+/=]"), "")
}
