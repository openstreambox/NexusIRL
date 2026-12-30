package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsStoreDjiTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun djiSecretsAreProtectedOnDiskStrippedOnExportWithoutSecretsAndPreservedOnIosRoundTrip() {
        val foreignIosUuid = UUID.fromString("99887766-5544-3322-1100-AABBCCDDEEFF")
        val streamId = UUID.fromString("11223344-5566-7788-99AA-BBCCDDEEFF00")
        val iosJson = """
            {
              "djiDevices": {
                "devices": [
                  {
                    "id": "11111111-1111-1111-1111-111111111111",
                    "name": "OA4",
                    "bluetoothPeripheralName": "OsmoAction4",
                    "bluetoothPeripheralId": "$foreignIosUuid",
                    "wifiSsid": "MyHotspot",
                    "wifiPassword": "dji-wifi-secret-99",
                    "rtmpUrlType": "Server",
                    "serverRtmpStreamId": "$streamId",
                    "serverRtmpUrl": "rtmp://192.168.43.1:1935/live/server-secret-key",
                    "customRtmpUrl": "rtmp://custom.example:1935/live/custom-secret-key",
                    "autoRestartStream": true,
                    "imageStabilization": "rockSteady",
                    "resolution": "1080p",
                    "fps": 30,
                    "bitrate": 6000000,
                    "videoCodec": "H.265/HEVC",
                    "isStarted": false,
                    "model": "osmoAction4",
                    "iosOnlyExtra": "preserved"
                  }
                ]
              },
              "savedWifiNetworks": [
                {
                  "ssid": "MyHotspot",
                  "password": "saved-wifi-secret-88"
                }
              ]
            }
        """.trimIndent()

        val file = File(directory, "settings.json")
        val store = SettingsStore(file, InMemorySecretStore())
        store.import(iosJson)

        val onDisk = file.readText()
        assertFalse("dji-wifi-secret-99" in onDisk)
        assertFalse("server-secret-key" in onDisk)
        assertFalse("custom-secret-key" in onDisk)
        assertFalse("saved-wifi-secret-88" in onDisk)

        val exportedWithoutSecrets = store.exportJson(includeSecrets = false)
        assertFalse("dji-wifi-secret-99" in exportedWithoutSecrets)
        assertFalse("server-secret-key" in exportedWithoutSecrets)
        assertFalse("custom-secret-key" in exportedWithoutSecrets)
        assertFalse("saved-wifi-secret-88" in exportedWithoutSecrets)
        assertFalse("{secret:" in exportedWithoutSecrets)
        assertTrue("\"serverRtmpUrl\":\"rtmp://192.168.43.1:1935\"" in exportedWithoutSecrets, exportedWithoutSecrets)
        assertTrue("\"customRtmpUrl\":\"rtmp://custom.example:1935\"" in exportedWithoutSecrets, exportedWithoutSecrets)
        assertTrue("\"bluetoothPeripheralId\":\"${foreignIosUuid.toString().uppercase()}\"" in exportedWithoutSecrets)
        assertTrue("\"iosOnlyExtra\":\"preserved\"" in exportedWithoutSecrets)

        val exportedWithSecrets = store.exportJson(includeSecrets = true)
        assertTrue("dji-wifi-secret-99" in exportedWithSecrets)
        assertTrue("rtmp://192.168.43.1:1935/live/server-secret-key" in exportedWithSecrets)
        assertTrue("rtmp://custom.example:1935/live/custom-secret-key" in exportedWithSecrets)
        assertTrue("saved-wifi-secret-88" in exportedWithSecrets)

        val device = store.current.djiDevices.devices.single()
        assertEquals(foreignIosUuid, device.bluetoothPeripheralId)
        assertTrue(DjiPeripheralId.isForeign(device.bluetoothPeripheralId))
        assertEquals("dji-wifi-secret-99", store.resolve(device.wifiPassword))
        assertEquals("rtmp://192.168.43.1:1935/live/server-secret-key", store.resolve(device.serverRtmpUrl!!))
        assertEquals("rtmp://custom.example:1935/live/custom-secret-key", store.resolve(device.customRtmpUrl))
    }
}
