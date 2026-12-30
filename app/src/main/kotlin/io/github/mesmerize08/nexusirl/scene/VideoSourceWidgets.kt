// Port of the video source widget resolution in Moblin/Various/Model/ModelScene.swift @6c649424f.
package io.github.mesmerize08.nexusirl.scene

import android.hardware.camera2.CameraMetadata
import io.github.mesmerize08.nexusirl.media.pipeline.CameraInfo
import io.github.mesmerize08.nexusirl.media.pipeline.InsetAlignment
import io.github.mesmerize08.nexusirl.media.pipeline.VideoSourceWidgetSpec
import io.github.mesmerize08.nexusirl.settings.RgbColor
import io.github.mesmerize08.nexusirl.settings.SceneCamera
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsWidget
import io.github.mesmerize08.nexusirl.settings.SettingsWidgetVideoSource
import io.github.mesmerize08.nexusirl.settings.WidgetAlignment
import io.github.mesmerize08.nexusirl.settings.WidgetType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Resolves a scene's enabled "Video source" widgets into [VideoSourceWidgetSpec] entries for
 * [io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline].
 */
object VideoSourceWidgets {
    const val NETWORK_INSET_UNSUPPORTED_MESSAGE = "Network streams as an inset are not supported yet"
    const val OTHER_INSET_UNSUPPORTED_MESSAGE = "This video source is not supported on Android yet"

    /** Overlay id shared between [SceneEngine] `drawOrder` and `VideoPipeline`. */
    fun overlayId(sceneWidgetId: UUID): String = "videosource:$sceneWidgetId"

    /** Resolves every enabled [WidgetType.VIDEO_SOURCE] placement in [scene], preserving scene order. */
    fun resolveSpecs(scene: SettingsScene?, widgets: List<SettingsWidget>, cameras: List<CameraInfo>): List<VideoSourceWidgetSpec> {
        if (scene == null || scene.widgets.isEmpty()) {
            return emptyList()
        }
        val byId = widgets.associateBy { it.id }
        val result = ArrayList<VideoSourceWidgetSpec>()
        for (sceneWidget in scene.widgets) {
            val widget = byId[sceneWidget.widgetId]?.takeIf { it.enabled && it.type == WidgetType.VIDEO_SOURCE } ?: continue
            val vs = widget.videoSource
            val resolvedCamera = resolveCamera(vs, cameras)
            val unsupportedReason = when {
                vs.isNetworkStream -> NETWORK_INSET_UNSUPPORTED_MESSAGE
                vs.isUnsupportedOnAndroid -> OTHER_INSET_UNSUPPORTED_MESSAGE
                vs.isPhoneCamera && resolvedCamera == null -> "Selected inset camera is not available"
                else -> null
            }
            val shape = effectiveShape(widget)
            result += VideoSourceWidgetSpec(
                overlayId = overlayId(sceneWidget.id),
                cameraId = resolvedCamera?.id,
                isFront = resolvedCamera?.isFront == true,
                xPercent = sceneWidget.x,
                yPercent = sceneWidget.y,
                sizePercent = sceneWidget.size,
                alignment = sceneWidget.alignment.toInsetAlignment(),
                rotationDegrees = vs.rotationDegrees,
                mirror = vs.mirror,
                cropEnabled = shape.cropEnabled,
                cropX = shape.cropX,
                cropY = shape.cropY,
                cropWidth = shape.cropWidth,
                cropHeight = shape.cropHeight,
                cornerRadius = shape.cornerRadius,
                borderWidth = shape.borderWidth,
                borderColorArgb = shape.borderColor.argb(),
                unsupportedReason = unsupportedReason,
            )
        }
        return result
    }

    /** Resolves [vs] to one of the phone's [cameras], or null when None/unsupported/missing. */
    fun resolveCamera(vs: SettingsWidgetVideoSource, cameras: List<CameraInfo>): CameraInfo? {
        if (!vs.isPhoneCamera || cameras.isEmpty()) {
            return null
        }
        return when (vs.cameraPosition) {
            SettingsWidgetVideoSource.CAMERA_POSITION_FRONT ->
                vs.frontCameraId.takeIf { it.isNotEmpty() }?.let { id -> cameras.firstOrNull { it.id == id } }
                    ?: cameras.firstOrNull { it.isFront }
            SettingsWidgetVideoSource.CAMERA_POSITION_EXTERNAL ->
                vs.externalCameraId.takeIf { it.isNotEmpty() }?.let { id -> cameras.firstOrNull { it.id == id } }
                    ?: cameras.firstOrNull { it.facing == CameraMetadata.LENS_FACING_EXTERNAL }
            else -> // Back, Back triple/dual/wide dual
                vs.backCameraId.takeIf { it.isNotEmpty() }?.let { id -> cameras.firstOrNull { it.id == id } }
                    ?: cameras.firstOrNull { it.facing == CameraMetadata.LENS_FACING_BACK }
                    ?: cameras.firstOrNull { !it.isFront }
        }
    }

    /** Resolves the main phone camera id of [scene] (null for RTMP or None scenes). */
    fun resolveSceneMainCameraId(scene: SettingsScene?, cameras: List<CameraInfo>, fallbackCameraId: String? = null): String? =
        when (scene?.camera) {
            SceneCamera.FRONT -> cameras.firstOrNull { it.isFront }?.id
            SceneCamera.BACK -> cameras.firstOrNull { it.facing == CameraMetadata.LENS_FACING_BACK }?.id
                ?: cameras.firstOrNull { !it.isFront }?.id
                ?: fallbackCameraId
            SceneCamera.NONE, SceneCamera.RTMP, null -> null
        }

    /**
     * Camera id passed to `applySceneToPipeline` during a non-scene-switch refresh (widget edit,
     * ingest reconnect): preserves any manual camera selection ([manualCameraId]) until an actual
     * scene switch selects another camera.
     */
    fun preferredRefreshCameraId(manualCameraId: String?, scene: SettingsScene?, cameras: List<CameraInfo>): String? =
        manualCameraId ?: resolveSceneMainCameraId(scene, cameras)

    private data class EffectiveShape(
        val cornerRadius: Float,
        val borderWidth: Double,
        val borderColor: RgbColor,
        val cropEnabled: Boolean,
        val cropX: Double,
        val cropY: Double,
        val cropWidth: Double,
        val cropHeight: Double,
    )

    /**
     * Reads corner radius, border and crop from `widget.videoSource`, falling back to an enabled
     * migrated `"shape"` entry in `widget.effects` (Moblin @6c649424f migrates legacy video source
     * shape fields into `effects`).
     */
    private fun effectiveShape(widget: SettingsWidget): EffectiveShape {
        val vs = widget.videoSource
        val hasDirectShape = vs.cornerRadius != 0f || vs.borderWidth != 0.0 || vs.cropEnabled
        val shapeObj = if (!hasDirectShape) {
            widget.effects
                .firstOrNull { it.enabled && it.type == "shape" }
                ?.extra
                ?.get("shape")
                ?.let { runCatching { it.jsonObject }.getOrNull() }
        } else {
            null
        }
        return if (shapeObj != null) {
            EffectiveShape(
                cornerRadius = shapeObj.float("cornerRadius") ?: vs.cornerRadius,
                borderWidth = shapeObj.double("borderWidth") ?: vs.borderWidth,
                borderColor = shapeObj.rgbColor("borderColor") ?: vs.borderColor,
                cropEnabled = shapeObj.boolean("cropEnabled") ?: vs.cropEnabled,
                cropX = shapeObj.double("cropX") ?: vs.cropX,
                cropY = shapeObj.double("cropY") ?: vs.cropY,
                cropWidth = shapeObj.double("cropWidth") ?: vs.cropWidth,
                cropHeight = shapeObj.double("cropHeight") ?: vs.cropHeight,
            )
        } else {
            EffectiveShape(
                cornerRadius = vs.cornerRadius,
                borderWidth = vs.borderWidth,
                borderColor = vs.borderColor,
                cropEnabled = vs.cropEnabled,
                cropX = vs.cropX,
                cropY = vs.cropY,
                cropWidth = vs.cropWidth,
                cropHeight = vs.cropHeight,
            )
        }
    }

    private fun JsonObject.float(key: String): Float? = get(key)?.jsonPrimitive?.floatOrNull

    private fun JsonObject.double(key: String): Double? = get(key)?.jsonPrimitive?.doubleOrNull

    private fun JsonObject.boolean(key: String): Boolean? = get(key)?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.rgbColor(key: String): RgbColor? {
        val obj = get(key)?.let { runCatching { it.jsonObject }.getOrNull() } ?: return null
        val r = obj["red"]?.jsonPrimitive?.intOrNull ?: return null
        val g = obj["green"]?.jsonPrimitive?.intOrNull ?: return null
        val b = obj["blue"]?.jsonPrimitive?.intOrNull ?: return null
        return RgbColor(r, g, b)
    }

    private fun WidgetAlignment.toInsetAlignment(): InsetAlignment = when (this) {
        WidgetAlignment.TOP_LEFT -> InsetAlignment.TOP_LEFT
        WidgetAlignment.TOP_RIGHT -> InsetAlignment.TOP_RIGHT
        WidgetAlignment.BOTTOM_LEFT -> InsetAlignment.BOTTOM_LEFT
        WidgetAlignment.BOTTOM_RIGHT -> InsetAlignment.BOTTOM_RIGHT
        WidgetAlignment.TOP_CENTER -> InsetAlignment.TOP_CENTER
        WidgetAlignment.BOTTOM_CENTER -> InsetAlignment.BOTTOM_CENTER
        WidgetAlignment.LEFT_CENTER -> InsetAlignment.LEFT_CENTER
        WidgetAlignment.RIGHT_CENTER -> InsetAlignment.RIGHT_CENTER
        WidgetAlignment.CENTER -> InsetAlignment.CENTER
    }
}
