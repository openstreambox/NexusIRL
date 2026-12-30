// Port of Moblin/Various/MoblinSettingsUrl.swift and the stream and remote-control streamer parts
// of Moblin/Various/Model/ModelSettingsUrl.swift @97e26d2.
package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URLDecoder

@Serializable
data class MoblinSettingsUrlStreamVideo(
    val resolution: StreamResolution? = null,
    val fps: Int? = null,
    val bitrate: Long? = null,
    val codec: StreamCodec? = null,
    val bFrames: Boolean? = null,
    val maxKeyFrameInterval: Int? = null,
)

@Serializable
data class MoblinSettingsUrlStreamAudio(val bitrate: Int? = null)

@Serializable
data class MoblinSettingsSrt(val latency: Int? = null, val adaptiveBitrateEnabled: Boolean? = null)

@Serializable
data class MoblinSettingsUrlStreamTwitch(val channelName: String, val channelId: String)

@Serializable
data class MoblinSettingsUrlStreamKick(val channelName: String)

/** Upstream requires both fields; here a link missing one still imports (as before OBS support). */
@Serializable
data class MoblinSettingsUrlStreamObs(val webSocketUrl: String = "", val webSocketPassword: String = "") {
    override fun toString(): String =
        "MoblinSettingsUrlStreamObs(webSocketUrl=${StreamUrlSecrets.display(webSocketUrl)}, webSocketPassword=***)"
}

@Serializable
data class MoblinSettingsUrlStream(
    val name: String,
    val url: String,
    val selected: Boolean? = null,
    val video: MoblinSettingsUrlStreamVideo? = null,
    val audio: MoblinSettingsUrlStreamAudio? = null,
    val srt: MoblinSettingsSrt? = null,
    val obs: MoblinSettingsUrlStreamObs? = null,
    val twitch: MoblinSettingsUrlStreamTwitch? = null,
    val kick: MoblinSettingsUrlStreamKick? = null,
) {
    override fun toString(): String = "MoblinSettingsUrlStream(name=$name, url=${StreamUrlSecrets.display(url)}, selected=$selected)"
}

/**
 * Validated remote-control streamer settings from a `moblin://` link: whether this phone should
 * connect to an assistant, the assistant WebSocket URL, and the shared password.
 */
data class MoblinSettingsUrlRemoteControlStreamer(val enabled: Boolean, val url: String, val password: String) {
    override fun toString(): String =
        "MoblinSettingsUrlRemoteControlStreamer(enabled=$enabled, url=${StreamUrlSecrets.display(url)}, password=***)"
}

/** Why a link's `remoteControl` block could not be applied. */
enum class RemoteControlLinkProblem {
    /** Not a JSON object, wrong field types, or a disallowed secret placeholder. */
    MALFORMED,

    /** Missing `streamer`, `enabled`, `url`, or `password` (or blank `url` / `password`). */
    INCOMPLETE,

    /** `streamer.url` is not a valid `ws://` or `wss://` address with a host and valid port. */
    INVALID_URL,

    /** Only `assistant` was present (not supported in links here); no `streamer` settings to apply. */
    ASSISTANT_ONLY,
}

/** Outcome of validating the optional `remoteControl` block in a `moblin://` link. */
sealed interface RemoteControlLinkImport {
    /** No `remoteControl` block in the link; existing remote-control settings stay untouched. */
    data object Absent : RemoteControlLinkImport

    /** Complete, valid streamer remote-control settings ready for confirmation and apply. */
    data class Valid(
        val streamer: MoblinSettingsUrlRemoteControlStreamer,
        /** True when the block also carried an `assistant` section, which is ignored here. */
        val hasIgnoredAssistant: Boolean = false,
    ) : RemoteControlLinkImport

    /** The block was wrong, incomplete or assistant-only and will not be taken over. */
    data class Rejected(val problem: RemoteControlLinkProblem, val hasIgnoredAssistant: Boolean = false) : RemoteControlLinkImport
}

/**
 * A `moblin://?<json>` settings link (upstream `MoblinSettingsUrl`), used by stream providers to
 * set up the app from a link or QR code. Every link is untrusted input: [parse] validates it like
 * upstream and [apply] never starts streaming (docs/PORT_PLAN.md §9.7, threat T7).
 */
@Serializable
data class MoblinSettingsUrl(
    val streams: List<MoblinSettingsUrlStream>? = null,
    val quickButtons: JsonObject? = null,
    val webBrowser: JsonObject? = null,
    private val remoteControl: JsonElement? = null,
    val moblinCloud: JsonObject? = null,
) {
    class InvalidSettingsUrlException(message: String) : Exception(message)

    /**
     * Parses and validates the optional `remoteControl` block without failing the rest of the link:
     * a wrong or half block is reported as [RemoteControlLinkImport.Rejected] and not taken over,
     * while the link's streams still import. Unknown keys inside `remoteControl` and `streamer`
     * are ignored.
     */
    val remoteControlImport: RemoteControlLinkImport
        get() = parseRemoteControl(remoteControl)

    /** Parts of the link the Android app does not apply yet, for the confirmation dialog. */
    val ignoredParts: List<String>
        get() = buildList {
            if (quickButtons != null) add("quick buttons")
            if (webBrowser != null) add("web browser")
            val rc = remoteControlImport
            if ((rc is RemoteControlLinkImport.Valid && rc.hasIgnoredAssistant) ||
                (rc is RemoteControlLinkImport.Rejected && rc.problem == RemoteControlLinkProblem.ASSISTANT_ONLY)
            ) {
                add("remote control assistant")
            }
            // Moblin Cloud is a service run by the upstream author; this app never uses it (§8.1).
            if (moblinCloud != null) add("Moblin Cloud")
        }

    /** Never include raw JSON or passwords in string representations, logs or assertion output. */
    override fun toString(): String =
        "MoblinSettingsUrl(streams=${streams?.size ?: 0}, remoteControl=$remoteControlImport, ignoredParts=$ignoredParts)"

    /** Names of streams in the link that already exist (upstream `findCollidingStreamNames`). */
    fun collidingStreamNames(database: Database): Set<String> =
        streams.orEmpty().map { it.name }.filter { name -> database.streams.any { it.name == name } }.toSet()

    /**
     * Port of upstream `handleSettingsUrlsDefaultStreams` and the streamer part of
     * `handleSettingsUrlsDefaultRemoteControl`: adds the link's streams (or, with
     * [replaceCollisions], updates streams with the same name), selects the one marked `selected`,
     * and when [applyRemoteControl] is true and [remoteControlImport] is [RemoteControlLinkImport.Valid],
     * updates only `remoteControl.streamer.enabled`, `remoteControl.streamer.url` and
     * `remoteControl.password`. Values outside upstream's accepted ranges are ignored, as upstream
     * does. A link without a valid remote-control streamer block leaves existing remote control
     * untouched.
     */
    fun apply(database: Database, replaceCollisions: Boolean, applyRemoteControl: Boolean = false): Database {
        var result = database
        var newSelected: SettingsStream? = null
        for (linkStream in streams.orEmpty()) {
            val existing = if (replaceCollisions) result.streams.firstOrNull { it.name == linkStream.name } else null
            var target = existing ?: SettingsStream(name = makeUniqueName(linkStream.name, result.streams.map { it.name }))
            if (existing != null && existing.enabled && newSelected == null) {
                newSelected = existing
            }
            target = target.copy(url = linkStream.url.trim())
            linkStream.video?.let { video ->
                video.resolution?.let { target = target.copy(resolution = it) }
                video.fps?.takeIf { it in STREAM_FPS_CHOICES }?.let { target = target.copy(fps = it) }
                video.bitrate?.takeIf { it in 50_000..50_000_000 }?.let { target = target.copy(bitrate = it) }
                video.codec?.let { target = target.copy(codec = it) }
                video.bFrames?.let { target = target.copy(bFrames = it) }
                video.maxKeyFrameInterval?.takeIf { it in 0..10 }?.let { target = target.copy(maxKeyFrameInterval = it) }
            }
            linkStream.audio?.bitrate?.takeIf { isValidAudioBitrate(it) }?.let { target = target.copy(audioBitrate = it) }
            linkStream.srt?.let { srt ->
                srt.latency?.let { target = target.copy(srt = target.srt.copy(latency = it)) }
                srt.adaptiveBitrateEnabled?.let { target = target.copy(srt = target.srt.copy(adaptiveBitrateEnabled = it)) }
            }
            linkStream.obs?.takeIf { it.webSocketUrl.isNotBlank() }?.let {
                target = target.copy(
                    obsWebSocketEnabled = true,
                    obsWebSocketUrl = it.webSocketUrl.trim(),
                    obsWebSocketPassword = it.webSocketPassword.trim(),
                )
            }
            linkStream.twitch?.let {
                target = target.copy(twitchChannelName = it.channelName.trim(), twitchChannelId = it.channelId.trim())
            }
            linkStream.kick?.let { target = target.copy(kickChannelName = it.channelName.trim()) }
            result = if (existing != null) result.updateStream(target) else result.copy(streams = result.streams + target)
            if (linkStream.selected == true) {
                newSelected = target
            }
        }
        newSelected?.let { result = result.selectStream(it.id) }
        if (result.streams.none { it.enabled }) {
            result.streams.firstOrNull()?.let { result = result.selectStream(it.id) }
        }
        if (applyRemoteControl) {
            val valid = remoteControlImport as? RemoteControlLinkImport.Valid
            if (valid != null) {
                val streamer = valid.streamer
                // Keep device-local allowSettingsImport, name, previewFps, assistant, web and extra untouched.
                result = result.copy(
                    remoteControl = result.remoteControl.copy(
                        streamer = result.remoteControl.streamer.copy(
                            enabled = streamer.enabled,
                            url = streamer.url,
                        ),
                        password = streamer.password,
                    ),
                )
            }
        }
        return result
    }

    companion object {
        private fun parseRemoteControl(element: JsonElement?): RemoteControlLinkImport {
            if (element == null || element is JsonNull) {
                return RemoteControlLinkImport.Absent
            }
            if (element !is JsonObject) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.MALFORMED)
            }
            val hasAssistant = element["assistant"].let { it != null && it !is JsonNull }
            val streamerElement = element["streamer"]
            val passwordElement = element["password"]
            if (streamerElement == null || streamerElement is JsonNull) {
                val problem = if (hasAssistant) {
                    RemoteControlLinkProblem.ASSISTANT_ONLY
                } else {
                    RemoteControlLinkProblem.INCOMPLETE
                }
                return RemoteControlLinkImport.Rejected(problem, hasIgnoredAssistant = hasAssistant)
            }
            if (streamerElement !is JsonObject) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.MALFORMED, hasIgnoredAssistant = hasAssistant)
            }
            val enabledElement = streamerElement["enabled"]
            val urlElement = streamerElement["url"]
            val enabledInvalid = enabledElement != null &&
                enabledElement !is JsonNull &&
                (enabledElement !is JsonPrimitive || enabledElement.isString || enabledElement.booleanOrNull == null)
            val urlInvalid = urlElement != null &&
                urlElement !is JsonNull &&
                (urlElement !is JsonPrimitive || !urlElement.isString)
            val passwordInvalid = passwordElement != null &&
                passwordElement !is JsonNull &&
                (passwordElement !is JsonPrimitive || !passwordElement.isString)
            if (enabledInvalid || urlInvalid || passwordInvalid) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.MALFORMED, hasIgnoredAssistant = hasAssistant)
            }
            if (enabledElement == null ||
                enabledElement is JsonNull ||
                urlElement == null ||
                urlElement is JsonNull ||
                passwordElement == null ||
                passwordElement is JsonNull
            ) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.INCOMPLETE, hasIgnoredAssistant = hasAssistant)
            }
            val enabled = (enabledElement as JsonPrimitive).booleanOrNull
                ?: return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.MALFORMED, hasIgnoredAssistant = hasAssistant)
            val rawUrl = (urlElement as JsonPrimitive).content
            val password = (passwordElement as JsonPrimitive).content
            if (rawUrl.isBlank() || password.isBlank()) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.INCOMPLETE, hasIgnoredAssistant = hasAssistant)
            }
            if (StreamUrlSecrets.containsPlaceholder(password)) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.MALFORMED, hasIgnoredAssistant = hasAssistant)
            }
            val cleanedUrl = StreamUrls.cleanWebSocket(rawUrl)
            if (StreamUrls.validateWebSocket(cleanedUrl) != null) {
                return RemoteControlLinkImport.Rejected(RemoteControlLinkProblem.INVALID_URL, hasIgnoredAssistant = hasAssistant)
            }
            return RemoteControlLinkImport.Valid(
                streamer = MoblinSettingsUrlRemoteControlStreamer(enabled = enabled, url = cleanedUrl, password = password),
                hasIgnoredAssistant = hasAssistant,
            )
        }

        /**
         * Parses a `moblin://?<json>` link (upstream `handleSettingsUrlWithConfirmation` and
         * `MoblinSettingsUrl.fromString`). Throws [InvalidSettingsUrlException] with a message
         * for the user.
         */
        fun parse(link: String): MoblinSettingsUrl {
            val schemeEnd = link.indexOf(':')
            if (schemeEnd < 0 || !link.substring(0, schemeEnd).equals("moblin", ignoreCase = true)) {
                throw InvalidSettingsUrlException("Not a moblin:// link")
            }
            val rest = link.substring(schemeEnd + 1).removePrefix("//")
            val queryStart = rest.indexOf('?')
            if (queryStart < 0) {
                throw InvalidSettingsUrlException("Custom URL query is missing")
            }
            if (rest.substring(0, queryStart).trim('/').isNotEmpty()) {
                throw InvalidSettingsUrlException("Custom URL path is not empty")
            }
            val rawQuery = rest.substring(queryStart + 1)
            // Links are usually percent-encoded; raw JSON is accepted too, like iOS.
            val query = if (rawQuery.trimStart().startsWith("{")) {
                rawQuery
            } else {
                try {
                    URLDecoder.decode(rawQuery.replace("+", "%2B"), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    throw InvalidSettingsUrlException("Malformed settings")
                }
            }
            return fromJson(query)
        }

        fun fromJson(query: String): MoblinSettingsUrl {
            val settings = try {
                SwiftJson.decodeFromString(serializer(), query)
            } catch (_: Exception) {
                // Never include the decoder's message: it can echo raw JSON containing passwords or keys.
                throw InvalidSettingsUrlException("Malformed settings")
            }
            for (stream in settings.streams.orEmpty()) {
                StreamUrls.validate(StreamUrls.clean(stream.url))?.let { throw InvalidSettingsUrlException("${stream.name}: $it") }
                stream.srt?.latency?.let {
                    if (it < 0) throw InvalidSettingsUrlException("Negative SRT latency")
                    if (it > 65535) throw InvalidSettingsUrlException("Too big SRT latency")
                }
            }
            return settings
        }

        /** Upstream `isValidAudioBitrate`. */
        fun isValidAudioBitrate(bitrate: Int): Boolean = bitrate in 32_000..320_000 && bitrate % 32_000 == 0

        /** Upstream `makeUniqueName`. */
        fun makeUniqueName(name: String, existingNames: List<String>): String {
            if (name !in existingNames) {
                return name
            }
            var number = 1
            while ("$name $number" in existingNames) {
                number += 1
            }
            return "$name $number"
        }
    }
}
