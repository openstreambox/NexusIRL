// Port of Moblin/View/Settings/Scenes/Widgets/Widget/VideoSource/WidgetVideoSourceSettingsView.swift
// @6c649424f (camera choice, rotation, mirror, crop, corner radius, border).
package io.github.mesmerize08.nexusirl.ui

import android.hardware.camera2.CameraMetadata
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.media.pipeline.CameraInfo
import io.github.mesmerize08.nexusirl.media.pipeline.CameraSource
import io.github.mesmerize08.nexusirl.media.pipeline.ConcurrentCameraSupport
import io.github.mesmerize08.nexusirl.scene.VideoSourceWidgets
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsWidgetVideoSource
import io.github.mesmerize08.nexusirl.stream.StreamController
import java.util.UUID
import kotlin.math.roundToInt

private sealed class VideoSourceChoice {
    data object None : VideoSourceChoice()
    data class PhoneCamera(val camera: CameraInfo) : VideoSourceChoice()
    data class UnsupportedPosition(val position: String) : VideoSourceChoice()
}

/** Settings editor for a "Video source" widget (second camera / inset). */
@Composable
fun VideoSourceWidgetEditor(
    videoSource: SettingsWidgetVideoSource,
    widgetId: UUID,
    scenes: List<SettingsScene>,
    onChange: (SettingsWidgetVideoSource) -> Unit,
) {
    val context = LocalContext.current
    val cameraState by StreamController.camera.collectAsState()
    val selectedSceneId by StreamController.selectedSceneId.collectAsState()

    val cameras = remember(cameraState.cameras) {
        if (cameraState.cameras.isNotEmpty()) {
            cameraState.cameras
        } else {
            val probe = CameraSource(context.applicationContext)
            try {
                probe.cameras()
            } finally {
                probe.release()
            }
        }
    }
    val concurrentPairs = remember(context) { ConcurrentCameraSupport.concurrentCameraIds(context) }

    // Scenes that reference this widget (or the currently selected scene if not yet placed).
    val relevantScenes = remember(scenes, widgetId, selectedSceneId) {
        val usingWidget = scenes.filter { scene -> scene.widgets.any { it.widgetId == widgetId } }
        if (usingWidget.isNotEmpty()) {
            usingWidget
        } else {
            listOfNotNull(scenes.firstOrNull { it.id == selectedSceneId } ?: scenes.firstOrNull { it.enabled })
        }
    }

    fun incompatibleScenesFor(cameraId: String): List<SettingsScene> = relevantScenes.filter { scene ->
        val mainId = VideoSourceWidgets.resolveSceneMainCameraId(scene, cameras)
        mainId != null && mainId != cameraId && concurrentPairs.none { mainId in it && cameraId in it }
    }

    val options = remember(cameras, videoSource.cameraPosition) {
        buildList {
            add(VideoSourceChoice.None)
            cameras.forEach { add(VideoSourceChoice.PhoneCamera(it)) }
            if (videoSource.isUnsupportedOnAndroid) {
                add(VideoSourceChoice.UnsupportedPosition(videoSource.cameraPosition))
            }
        }
    }

    val selectedChoice = remember(videoSource, cameras) {
        when {
            videoSource.isNone -> VideoSourceChoice.None
            videoSource.isUnsupportedOnAndroid -> VideoSourceChoice.UnsupportedPosition(videoSource.cameraPosition)
            else -> VideoSourceWidgets.resolveCamera(videoSource, cameras)?.let { VideoSourceChoice.PhoneCamera(it) }
                ?: VideoSourceChoice.None
        }
    }

    val notAvailableSuffix = stringResource(R.string.video_source_pair_not_available_suffix)
    val noneLabel = stringResource(R.string.video_source_none)

    ChoiceField(
        label = stringResource(R.string.video_source_camera),
        value = selectedChoice,
        options = options,
        display = { choice ->
            when (choice) {
                VideoSourceChoice.None -> noneLabel
                is VideoSourceChoice.UnsupportedPosition -> choice.position
                is VideoSourceChoice.PhoneCamera -> {
                    val blocked = incompatibleScenesFor(choice.camera.id)
                    if (blocked.isEmpty()) {
                        choice.camera.label
                    } else {
                        "${choice.camera.label} ($notAvailableSuffix)"
                    }
                }
            }
        },
        onChange = { choice ->
            when (choice) {
                VideoSourceChoice.None -> onChange(
                    videoSource.copy(cameraPosition = SettingsWidgetVideoSource.CAMERA_POSITION_NONE),
                )
                is VideoSourceChoice.PhoneCamera -> {
                    val updated = when (choice.camera.facing) {
                        CameraMetadata.LENS_FACING_FRONT -> videoSource.copy(
                            cameraPosition = SettingsWidgetVideoSource.CAMERA_POSITION_FRONT,
                            frontCameraId = choice.camera.id,
                        )
                        CameraMetadata.LENS_FACING_EXTERNAL -> videoSource.copy(
                            cameraPosition = SettingsWidgetVideoSource.CAMERA_POSITION_EXTERNAL,
                            externalCameraId = choice.camera.id,
                            externalCameraName = choice.camera.label,
                        )
                        else -> videoSource.copy(
                            cameraPosition = SettingsWidgetVideoSource.CAMERA_POSITION_BACK,
                            backCameraId = choice.camera.id,
                        )
                    }
                    onChange(updated)
                }
                is VideoSourceChoice.UnsupportedPosition -> Unit
            }
        },
    )

    if (videoSource.isNetworkStream) {
        Text(
            stringResource(R.string.video_source_network_unsupported),
            style = MaterialTheme.typography.bodySmall,
        )
    } else if (videoSource.isUnsupportedOnAndroid) {
        Text(
            stringResource(R.string.video_source_other_unsupported),
            style = MaterialTheme.typography.bodySmall,
        )
    } else if (selectedChoice is VideoSourceChoice.PhoneCamera) {
        val blocked = incompatibleScenesFor(selectedChoice.camera.id)
        if (blocked.isNotEmpty()) {
            val sceneNames = blocked.joinToString(", ") { it.name }
            Text(
                stringResource(R.string.video_source_pair_not_available_detail, sceneNames),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    if (concurrentPairs.isEmpty()) {
        Text(
            stringResource(R.string.video_source_no_concurrent_pairs),
            style = MaterialTheme.typography.bodySmall,
        )
    }

    HorizontalDivider()

    ChoiceField(
        label = stringResource(R.string.video_source_rotation),
        value = videoSource.rotationDegrees.toDouble(),
        options = SettingsWidgetVideoSource.ROTATION_OPTIONS,
        display = { "${it.roundToInt()}°" },
        onChange = { degrees -> onChange(videoSource.copy(rotation = degrees)) },
    )
    SwitchRow(stringResource(R.string.video_source_mirror), videoSource.mirror) { on ->
        onChange(videoSource.copy(mirror = on))
    }

    HorizontalDivider()

    SwitchRow(stringResource(R.string.video_source_crop), videoSource.cropEnabled) { on ->
        onChange(videoSource.copy(cropEnabled = on))
    }
    if (videoSource.cropEnabled) {
        SliderRow(
            stringResource(R.string.video_source_crop_x),
            videoSource.cropX.toFloat(),
            0f..0.95f,
            "${(videoSource.cropX * 100).roundToInt()}%",
        ) { value ->
            val x = (value * 100).roundToInt() / 100.0
            val w = videoSource.cropWidth.coerceIn(0.05, 1.0 - x)
            onChange(videoSource.copy(cropX = x, cropWidth = w))
        }
        SliderRow(
            stringResource(R.string.video_source_crop_y),
            videoSource.cropY.toFloat(),
            0f..0.95f,
            "${(videoSource.cropY * 100).roundToInt()}%",
        ) { value ->
            val y = (value * 100).roundToInt() / 100.0
            val h = videoSource.cropHeight.coerceIn(0.05, 1.0 - y)
            onChange(videoSource.copy(cropY = y, cropHeight = h))
        }
        SliderRow(
            stringResource(R.string.video_source_crop_width),
            videoSource.cropWidth.toFloat(),
            0.05f..(1f - videoSource.cropX.toFloat()).coerceAtLeast(0.05f),
            "${(videoSource.cropWidth * 100).roundToInt()}%",
        ) { value ->
            val w = ((value * 100).roundToInt() / 100.0).coerceIn(0.05, 1.0 - videoSource.cropX)
            onChange(videoSource.copy(cropWidth = w))
        }
        SliderRow(
            stringResource(R.string.video_source_crop_height),
            videoSource.cropHeight.toFloat(),
            0.05f..(1f - videoSource.cropY.toFloat()).coerceAtLeast(0.05f),
            "${(videoSource.cropHeight * 100).roundToInt()}%",
        ) { value ->
            val h = ((value * 100).roundToInt() / 100.0).coerceIn(0.05, 1.0 - videoSource.cropY)
            onChange(videoSource.copy(cropHeight = h))
        }
    }

    HorizontalDivider()

    SliderRow(
        stringResource(R.string.video_source_corner_radius),
        videoSource.cornerRadius,
        0f..1f,
        "${(videoSource.cornerRadius * 100).roundToInt()}%",
    ) { value ->
        onChange(videoSource.copy(cornerRadius = (value * 100).roundToInt() / 100f))
    }
    SliderRow(
        stringResource(R.string.video_source_border_width),
        videoSource.borderWidth.toFloat(),
        0f..1f,
        "${(videoSource.borderWidth * 100).roundToInt()}%",
    ) { value ->
        onChange(videoSource.copy(borderWidth = (value * 100).roundToInt() / 100.0))
    }
    if (videoSource.borderWidth > 0.0) {
        ColorChoice(stringResource(R.string.video_source_border_color), videoSource.borderColor) { color ->
            onChange(videoSource.copy(borderColor = color))
        }
    }
}
