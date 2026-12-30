package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import io.github.mesmerize08.nexusirl.core.secrets.SecretRef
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

    @Test
    fun unparseableImportedDjiUrlsAreProtectedWholeAndNeverExportedOrLogged() {
        val bareKey = "bare-dji-secret-key-111"
        val hostPathKey = "live.example.com/app/schemeless-dji-secret-222"
        val nonDjiSchemeless = "non-dji-plain-value-333"
        val iosJson = """
            {
              "streams": [
                {
                  "name": "Regular",
                  "url": "$nonDjiSchemeless"
                }
              ],
              "djiDevices": {
                "devices": [
                  {
                    "id": "22222222-2222-2222-2222-222222222222",
                    "name": "OA4",
                    "rtmpUrlType": "Custom",
                    "customRtmpUrl": "$bareKey",
                    "serverRtmpUrl": "$hostPathKey",
                    "model": "osmoAction4"
                  }
                ]
              }
            }
        """.trimIndent()

        val file = File(directory, "settings-unparseable.json")
        val store = SettingsStore(file, InMemorySecretStore())
        store.import(iosJson)

        val onDisk = file.readText()
        assertFalse(bareKey in onDisk, "bare key must not be stored in plain text on disk: $onDisk")
        assertFalse(hostPathKey in onDisk, "schemeless host/path must not be stored in plain text on disk: $onDisk")
        assertFalse("schemeless-dji-secret-222" in onDisk, onDisk)

        val exportedWithoutSecrets = store.exportJson(includeSecrets = false)
        assertFalse(bareKey in exportedWithoutSecrets, exportedWithoutSecrets)
        assertFalse(hostPathKey in exportedWithoutSecrets, exportedWithoutSecrets)
        assertFalse("schemeless-dji-secret-222" in exportedWithoutSecrets, exportedWithoutSecrets)
        assertFalse("{secret:" in exportedWithoutSecrets, exportedWithoutSecrets)
        assertTrue("\"customRtmpUrl\":\"\"" in exportedWithoutSecrets, exportedWithoutSecrets)
        assertTrue("\"serverRtmpUrl\":\"\"" in exportedWithoutSecrets, exportedWithoutSecrets)

        val redactor = store.redactor()
        val redactedLog = redactor.redact("dji custom=$bareKey server=$hostPathKey")
        assertFalse(bareKey in redactedLog, redactedLog)
        assertFalse(hostPathKey in redactedLog, redactedLog)

        val exportedWithSecrets = store.exportJson(includeSecrets = true)
        assertTrue(bareKey in exportedWithSecrets, exportedWithSecrets)
        assertTrue(hostPathKey in exportedWithSecrets, exportedWithSecrets)

        val device = store.current.djiDevices.devices.single()
        assertEquals(bareKey, store.resolve(device.customRtmpUrl))
        assertEquals(hostPathKey, store.resolve(device.serverRtmpUrl!!))

        // Non-DJI URL handling stays unchanged.
        assertEquals(nonDjiSchemeless, store.current.streams.single().url)
        assertTrue(nonDjiSchemeless in onDisk)
    }

    @Test
    fun plainTextBesidePlaceholdersInDjiUrlsIsProtectedAgain() {
        fun document(url: String) = """{"djiDevices":{"devices":[{"rtmpUrlType":"Custom","customRtmpUrl":"$url"}]}}"""
        val complete = "rtmp://user:dji-pass-444@live.example:1935/live/dji-key-555"
        // Imported address, with the placeholders of the one already stored -> what the camera gets.
        val cases = mapOf(
            "rtmp://USERlive.example:1935/app/plain-key-666" to "rtmp://user:dji-pass-444@live.example:1935/app/plain-key-666",
            "rtmp://plain-key-666:x@live.exampleKEY" to "rtmp://plain-key-666:x@live.example/live/dji-key-555",
            "rtmp://live.exampleKEY/plain-key-666" to "rtmp://live.example/live/dji-key-555/plain-key-666",
            "live.example/plain-key-666KEY" to "live.example/plain-key-666/live/dji-key-555",
            "srt://plain-key-666:x@live.exampleKEY" to "srt://plain-key-666:x@live.example/live/dji-key-555",
            // A placeholder can hold the host itself, or the '@' that makes the text before it user info.
            "rtmp://HOSTplain-key-666" to "rtmp://live.example/plain-key-666",
            "rtmp://plain-key-666ATHOST" to "rtmp://plain-key-666@live.example/x",
            "rtmp://GONEplain-key-666" to "",
            "rtmp://plain-key-666GONE" to "",
            "rtmp://GONElive.example/plain-key-666" to "",
            "rtmp://USERlive.example:1935KEY" to complete,
        )
        for ((template, plain) in cases) {
            val file = File(directory, "mixed-${UUID.randomUUID()}.json")
            val secrets = InMemorySecretStore()
            val store = SettingsStore(file, secrets)
            store.import(document(complete))
            val before = store.current.djiDevices.devices.single().customRtmpUrl
            val (user, key) = SecretRef.findAll(before).map { it.placeholder }
            val imported = template.replace("USER", user).replace("KEY", key)
                .replace("ATHOST", secrets.put("@live.example/x").placeholder)
                .replace("HOST", secrets.put("live.example/").placeholder)
                .replace("GONE", "{secret:00000000-0000-0000-0000-000000000000}")
            store.import(document(imported))
            for (text in listOf(file.readText(), store.exportJson(includeSecrets = false))) {
                assertFalse("plain-key-666" in text, "$template: $text")
                assertFalse("dji-pass-444" in text, "$template: $text")
                assertFalse("dji-key-555" in text, "$template: $text")
            }
            val stored = store.current.djiDevices.devices.single().customRtmpUrl
            assertEquals(plain, store.resolve(stored), template)
            if (plain == complete) assertEquals(before, stored, "references are kept")
            assertTrue("\"$plain\"" in store.exportJson(includeSecrets = true), template)
            // Saving again changes nothing.
            store.update { it.copy(remoteControl = it.remoteControl.copy()) }
            assertEquals(stored, store.current.djiDevices.devices.single().customRtmpUrl, template)
        }
    }
}
