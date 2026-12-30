// Port of Moblin/Various/Settings/SettingsScene.swift @6c649424f (SettingsVideoSource,
// SettingsWidgetVideoSource).
@file:OptIn(ExperimentalSerializationApi::class)

package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SDouble
import io.github.mesmerize08.nexusirl.core.codable.SFloat
import io.github.mesmerize08.nexusirl.core.codable.SUuid
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreserving
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreservingSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject

private val EMPTY_EXTRA = JsonObject(emptyMap())

/**
 * Upstream `SettingsWidgetVideoSource` (with flattened `SettingsVideoSource` keys) @6c649424f.
 *
 * Unknown keys stay in [extra] so iOS exports round-trip. Optional per-source camera UUIDs stay
 * null unless present in the export so re-exporting does not add unrelated random UUIDs.
 */
@KeepGeneratedSerializer
@Serializable(with = SettingsWidgetVideoSource.Serializer::class)
data class SettingsWidgetVideoSource(
    val cornerRadius: SFloat = 0f,
    val cameraPosition: String = CAMERA_POSITION_NONE,
    val backCameraId: String = "",
    val frontCameraId: String = "",
    val rtmpCameraId: SUuid? = null,
    val srtlaCameraId: SUuid? = null,
    val srtClientCameraId: SUuid? = null,
    val ristCameraId: SUuid? = null,
    val rtspCameraId: SUuid? = null,
    val whipCameraId: SUuid? = null,
    val whepCameraId: SUuid? = null,
    val mobcamCameraId: SUuid? = null,
    val mediaPlayerCameraId: SUuid? = null,
    val screenCaptureCameraId: SUuid? = null,
    val externalCameraId: String = "",
    val externalCameraName: String = "",
    val cropEnabled: Boolean = false,
    val cropX: SDouble = 0.25,
    val cropY: SDouble = 0.0,
    val cropWidth: SDouble = 0.5,
    val cropHeight: SDouble = 1.0,
    val rotation: SDouble = 0.0,
    val trackFaceEnabled: Boolean = false,
    val trackFaceZoom: SDouble = 0.75,
    val faceEffectsEnabled: Boolean = false,
    val mirror: Boolean = false,
    val borderWidth: SDouble = 0.0,
    val borderColor: RgbColor = RgbColor(0, 0, 0),
    @Transient override var extra: JsonObject = EMPTY_EXTRA,
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsWidgetVideoSource>(generatedSerializer())

    val isNone: Boolean
        get() = cameraPosition == CAMERA_POSITION_NONE

    /** True for built-in and external cameras that Android Camera2 can open. */
    val isPhoneCamera: Boolean
        get() = cameraPosition in PHONE_CAMERA_POSITIONS

    /** True for network stream positions (out of scope as insets on Android; kept for round-trip). */
    val isNetworkStream: Boolean
        get() = cameraPosition in NETWORK_CAMERA_POSITIONS

    /** True when the chosen source cannot be drawn on Android (network streams, media player, screen). */
    val isUnsupportedOnAndroid: Boolean
        get() = !isNone && !isPhoneCamera

    /** The saved camera id for the active phone-camera position, or null when using the default lens. */
    val selectedCameraId: String?
        get() = when (cameraPosition) {
            CAMERA_POSITION_BACK -> backCameraId.ifEmpty { null }
            CAMERA_POSITION_FRONT -> frontCameraId.ifEmpty { null }
            CAMERA_POSITION_EXTERNAL -> externalCameraId.ifEmpty { null }
            else -> null
        }

    /** Normalized clockwise rotation in degrees (0, 90, 180 or 270), matching upstream `VideoSourceEffect.rotate`. */
    val rotationDegrees: Int
        get() = when (rotation.toInt()) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }

    companion object {
        const val CAMERA_POSITION_NONE = "None"
        const val CAMERA_POSITION_BACK = "Back"
        const val CAMERA_POSITION_FRONT = "Front"
        const val CAMERA_POSITION_EXTERNAL = "External"
        const val CAMERA_POSITION_BACK_TRIPLE = "Back triple"
        const val CAMERA_POSITION_BACK_DUAL = "Back dual"
        const val CAMERA_POSITION_BACK_WIDE_DUAL = "Back wide dual"
        const val CAMERA_POSITION_RTMP = "RTMP"
        const val CAMERA_POSITION_SRTLA = "SRT(LA)"
        const val CAMERA_POSITION_SRT_CLIENT = "SRT client"
        const val CAMERA_POSITION_RIST = "RIST"
        const val CAMERA_POSITION_RTSP = "RTSP"
        const val CAMERA_POSITION_WHIP = "WHIP"
        const val CAMERA_POSITION_WHEP = "WHEP"
        const val CAMERA_POSITION_MOBCAM = "Mobcam"
        const val CAMERA_POSITION_MEDIA_PLAYER = "Media player"
        const val CAMERA_POSITION_SCREEN_CAPTURE = "Screen capture"

        val PHONE_CAMERA_POSITIONS: Set<String> = setOf(
            CAMERA_POSITION_BACK,
            CAMERA_POSITION_FRONT,
            CAMERA_POSITION_EXTERNAL,
            CAMERA_POSITION_BACK_TRIPLE,
            CAMERA_POSITION_BACK_DUAL,
            CAMERA_POSITION_BACK_WIDE_DUAL,
        )

        val NETWORK_CAMERA_POSITIONS: Set<String> = setOf(
            CAMERA_POSITION_RTMP,
            CAMERA_POSITION_SRTLA,
            CAMERA_POSITION_SRT_CLIENT,
            CAMERA_POSITION_RIST,
            CAMERA_POSITION_RTSP,
            CAMERA_POSITION_WHIP,
            CAMERA_POSITION_WHEP,
            CAMERA_POSITION_MOBCAM,
        )

        val ROTATION_OPTIONS: List<Double> = listOf(0.0, 90.0, 180.0, 270.0)
    }
}
