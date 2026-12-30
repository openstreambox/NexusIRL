package io.github.mesmerize08.nexusirl.scene

import android.hardware.camera2.CameraMetadata
import io.github.mesmerize08.nexusirl.media.pipeline.CameraInfo
import io.github.mesmerize08.nexusirl.media.pipeline.InsetAlignment
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsSceneWidget
import io.github.mesmerize08.nexusirl.settings.SettingsWidget
import io.github.mesmerize08.nexusirl.settings.SettingsWidgetVideoSource
import io.github.mesmerize08.nexusirl.settings.WidgetAlignment
import io.github.mesmerize08.nexusirl.settings.WidgetType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoSourceWidgetsTest {
    private val back0 = CameraInfo("0", CameraMetadata.LENS_FACING_BACK, 90, 1f, 8f, true, true)
    private val back2 = CameraInfo("2", CameraMetadata.LENS_FACING_BACK, 90, 0.5f, 4f, true, true)
    private val front1 = CameraInfo("1", CameraMetadata.LENS_FACING_FRONT, 270, 1f, 2f, false, false)
    private val cameras = listOf(back0, back2, front1)

    @Test
    fun resolvesPhoneCamerasAndSpecificCameraIds() {
        val frontWidget = SettingsWidget(
            name = "Front inset",
            type = WidgetType.VIDEO_SOURCE,
            videoSource = SettingsWidgetVideoSource(cameraPosition = "Front", mirror = true, rotation = 90.0),
        )
        val backUltraWide = SettingsWidget(
            name = "Ultrawide",
            type = WidgetType.VIDEO_SOURCE,
            videoSource = SettingsWidgetVideoSource(cameraPosition = "Back", backCameraId = "2"),
        )
        val sw1 = SettingsSceneWidget(widgetId = frontWidget.id, x = 2.0, y = 3.0, size = 28.0, alignment = WidgetAlignment.BOTTOM_RIGHT)
        val sw2 = SettingsSceneWidget(widgetId = backUltraWide.id, x = 1.0, y = 1.0, size = 20.0, alignment = WidgetAlignment.TOP_LEFT)
        val scene = SettingsScene(name = "Main", cameraPosition = "Back", widgets = listOf(sw1, sw2))

        val specs = VideoSourceWidgets.resolveSpecs(scene, listOf(frontWidget, backUltraWide), cameras)
        assertEquals(2, specs.size)
        assertEquals(VideoSourceWidgets.overlayId(sw1.id), specs[0].overlayId)
        assertEquals("1", specs[0].cameraId)
        assertTrue(specs[0].isFront)
        assertTrue(specs[0].mirror)
        assertEquals(90, specs[0].rotationDegrees)
        assertEquals(InsetAlignment.BOTTOM_RIGHT, specs[0].alignment)
        assertNull(specs[0].unsupportedReason)

        assertEquals("2", specs[1].cameraId)
        assertFalse(specs[1].isFront)
        assertEquals(InsetAlignment.TOP_LEFT, specs[1].alignment)
    }

    @Test
    fun networkAndNoneWidgetsDoNotOpenCameraAndReportCalmReason() {
        val networkWidget = SettingsWidget(
            name = "RTMP inset",
            type = WidgetType.VIDEO_SOURCE,
            videoSource = SettingsWidgetVideoSource(cameraPosition = "RTMP"),
        )
        val noneWidget = SettingsWidget(
            name = "Off",
            type = WidgetType.VIDEO_SOURCE,
            videoSource = SettingsWidgetVideoSource(cameraPosition = "None"),
        )
        val scene = SettingsScene(
            name = "Main",
            cameraPosition = "Back",
            widgets = listOf(
                SettingsSceneWidget(widgetId = networkWidget.id),
                SettingsSceneWidget(widgetId = noneWidget.id),
            ),
        )
        val specs = VideoSourceWidgets.resolveSpecs(scene, listOf(networkWidget, noneWidget), cameras)
        assertEquals(2, specs.size)
        assertNull(specs[0].cameraId)
        assertEquals(VideoSourceWidgets.NETWORK_INSET_UNSUPPORTED_MESSAGE, specs[0].unsupportedReason)
        assertNull(specs[1].cameraId)
        assertNull(specs[1].unsupportedReason)
    }

    @Test
    fun honorsMigratedMoblinShapeEffectWhenDirectFieldsAreDefault() {
        val db = Database.fromJson(
            """
            {
              "widgets": [
                {
                  "name": "Migrated",
                  "id": "0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11",
                  "type": "Video source",
                  "videoSource": {"cameraPosition": "Front"},
                  "effects": [
                    {
                      "enabled": true,
                      "type": "shape",
                      "shape": {
                        "cornerRadius": 0.35,
                        "borderWidth": 0.5,
                        "borderColor": {"red": 255, "green": 0, "blue": 0},
                        "cropEnabled": true,
                        "cropX": 0.1,
                        "cropY": 0.1,
                        "cropWidth": 0.8,
                        "cropHeight": 0.8
                      }
                    }
                  ]
                }
              ],
              "scenes": [
                {
                  "name": "Back",
                  "cameraPosition": "Back",
                  "widgets": [{"widgetId": "0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}]
                }
              ]
            }
            """.trimIndent(),
        )
        val spec = VideoSourceWidgets.resolveSpecs(db.scenes.single(), db.widgets, cameras).single()
        assertEquals(0.35f, spec.cornerRadius, 0.001f)
        assertEquals(0.5, spec.borderWidth, 0.001)
        assertTrue(spec.cropEnabled)
        assertEquals(0.1, spec.cropX, 0.001)
        assertEquals(0.8, spec.cropWidth, 0.001)
    }

    @Test
    fun refreshPreservesManualCameraOverrideInOppositeScene() {
        val frontScene = SettingsScene(name = "Front", cameraPosition = "Front")
        // User manually picked Back ("0") while in the Front scene: refreshes must keep Back ("0").
        assertEquals("0", VideoSourceWidgets.preferredRefreshCameraId("0", frontScene, cameras))
        // Before any manual override, falls back to the scene's camera ("1").
        assertEquals("1", VideoSourceWidgets.preferredRefreshCameraId(null, frontScene, cameras))
    }
}
