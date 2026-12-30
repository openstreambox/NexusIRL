package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsWidgetVideoSourceTest {
    @Test
    fun defaultsMatchUpstream() {
        val widget = Database.fromJson("""{"widgets":[{"type":"Video source"}]}""").widgets.single()
        assertEquals(WidgetType.VIDEO_SOURCE, widget.type)
        val vs = widget.videoSource
        assertEquals("None", vs.cameraPosition)
        assertTrue(vs.isNone)
        assertFalse(vs.isPhoneCamera)
        assertFalse(vs.isNetworkStream)
        assertFalse(vs.isUnsupportedOnAndroid)
        assertEquals(0f, vs.cornerRadius)
        assertEquals("", vs.backCameraId)
        assertEquals("", vs.frontCameraId)
        assertNull(vs.rtmpCameraId)
        assertFalse(vs.cropEnabled)
        assertEquals(0.25, vs.cropX)
        assertEquals(0.0, vs.cropY)
        assertEquals(0.5, vs.cropWidth)
        assertEquals(1.0, vs.cropHeight)
        assertEquals(0.0, vs.rotation)
        assertEquals(0, vs.rotationDegrees)
        assertFalse(vs.trackFaceEnabled)
        assertEquals(0.75, vs.trackFaceZoom)
        assertFalse(vs.faceEffectsEnabled)
        assertFalse(vs.mirror)
        assertEquals(0.0, vs.borderWidth)
        assertEquals(RgbColor(0, 0, 0), vs.borderColor)
    }

    @Test
    fun decodesAndRoundTripsIosExportWithUnknownKeys() {
        val rtmpId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val ios = """
            {
              "widgets": [
                {
                  "name": "Selfie cam",
                  "id": "0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11",
                  "type": "Video source",
                  "enabled": true,
                  "videoSource": {
                    "cornerRadius": 0.2,
                    "cameraPosition": "Front",
                    "frontCameraId": "com.apple.avfoundation.avcapturedevice.built-in_video:1",
                    "cropEnabled": true,
                    "cropX": 0.1,
                    "cropY": 0.2,
                    "cropWidth": 0.6,
                    "cropHeight": 0.7,
                    "rotation": 90.0,
                    "trackFaceEnabled": true,
                    "trackFaceZoom": 0.5,
                    "faceEffectsEnabled": true,
                    "mirror": true,
                    "borderWidth": 0.4,
                    "borderColor": {"red": 255, "green": 128, "blue": 0},
                    "futureIosField": {"nested": [1, 2, 3]}
                  }
                },
                {
                  "name": "Drone inset",
                  "id": "5E0F7D6C-2B1A-4C3D-8E9F-0A1B2C3D4E5F",
                  "type": "Video source",
                  "videoSource": {
                    "cameraPosition": "RTMP",
                    "rtmpCameraId": "$rtmpId",
                    "unknownFlag": true
                  }
                }
              ]
            }
        """.trimIndent()

        val db = Database.fromJson(ios)
        assertEquals(2, db.widgets.size)

        val selfie = db.widgets[0].videoSource
        assertEquals("Front", selfie.cameraPosition)
        assertTrue(selfie.isPhoneCamera)
        assertEquals("com.apple.avfoundation.avcapturedevice.built-in_video:1", selfie.frontCameraId)
        assertEquals(selfie.frontCameraId, selfie.selectedCameraId)
        assertEquals(0.2f, selfie.cornerRadius)
        assertTrue(selfie.cropEnabled)
        assertEquals(0.1, selfie.cropX)
        assertEquals(0.2, selfie.cropY)
        assertEquals(0.6, selfie.cropWidth)
        assertEquals(0.7, selfie.cropHeight)
        assertEquals(90.0, selfie.rotation)
        assertEquals(90, selfie.rotationDegrees)
        assertTrue(selfie.trackFaceEnabled)
        assertEquals(0.5, selfie.trackFaceZoom)
        assertTrue(selfie.faceEffectsEnabled)
        assertTrue(selfie.mirror)
        assertEquals(0.4, selfie.borderWidth)
        assertEquals(RgbColor(255, 128, 0), selfie.borderColor)

        val drone = db.widgets[1].videoSource
        assertEquals("RTMP", drone.cameraPosition)
        assertTrue(drone.isNetworkStream)
        assertTrue(drone.isUnsupportedOnAndroid)
        assertEquals(rtmpId, drone.rtmpCameraId)

        // Round-trip: exported JSON keeps all modelled and unknown keys and re-parses cleanly.
        val exportedJson = db.toJson()
        val widgetsJson = SwiftJson.parseToJsonElement(exportedJson).jsonObject["widgets"]!!.jsonArray
        val selfieJson = widgetsJson[0].jsonObject["videoSource"]!!.jsonObject
        assertEquals("""{"nested":[1,2,3]}""", selfieJson["futureIosField"].toString())
        assertEquals("\"Front\"", selfieJson["cameraPosition"].toString())
        assertFalse("rtmpCameraId" in selfieJson)

        val droneJson = widgetsJson[1].jsonObject["videoSource"]!!.jsonObject
        assertEquals("true", droneJson["unknownFlag"].toString())
        assertEquals("\"${rtmpId.toString().uppercase()}\"", droneJson["rtmpCameraId"].toString())

        val reloaded = Database.fromJson(exportedJson)
        assertEquals(db.widgets[0].videoSource, reloaded.widgets[0].videoSource)
        assertEquals(db.widgets[1].videoSource, reloaded.widgets[1].videoSource)
    }

    @Test
    fun defaultScenePlacementMatchesMoblin() {
        val widget = SettingsWidget(name = "Inset", type = WidgetType.VIDEO_SOURCE)
        val placement = SettingsSceneWidget.defaultFor(widget)
        assertEquals(widget.id, placement.widgetId)
        assertEquals(28.0, placement.size)
        assertEquals(WidgetAlignment.BOTTOM_RIGHT, placement.alignment)
    }
}
