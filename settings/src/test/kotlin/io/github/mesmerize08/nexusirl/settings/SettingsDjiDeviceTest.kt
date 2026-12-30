package io.github.mesmerize08.nexusirl.settings

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsDjiDeviceTest {
    @Test
    fun iosDjiSettingsRoundTripPreservingUnknownKeysAndForeignPeripheralId() {
        val deviceId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val peripheralId = UUID.fromString("AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE")
        val streamId = UUID.fromString("66666666-7777-8888-9999-000000000000")
        val json = """
            {
              "djiDevices": {
                "devices": [
                  {
                    "id": "$deviceId",
                    "name": "Action 4",
                    "bluetoothPeripheralName": "OsmoAction4-1234",
                    "bluetoothPeripheralId": "$peripheralId",
                    "wifiSsid": "StudioWiFi",
                    "wifiPassword": "secret-wifi-password",
                    "rtmpUrlType": "Server",
                    "serverRtmpStreamId": "$streamId",
                    "serverRtmpUrl": "rtmp://192.168.1.50:1935/live/secret-key",
                    "customRtmpUrl": "rtmp://custom.example/live/key",
                    "autoRestartStream": true,
                    "imageStabilization": "rockSteadyPlus",
                    "resolution": "720p",
                    "fps": 25,
                    "bitrate": 8000000,
                    "videoCodec": "H.264/AVC",
                    "isStarted": true,
                    "model": "osmoAction4",
                    "futureIosFlag": 42
                  }
                ],
                "futureContainerKey": "keep-me"
              },
              "savedWifiNetworks": [
                {
                  "ssid": "StudioWiFi",
                  "password": "secret-wifi-password",
                  "futureWifiField": true
                }
              ]
            }
        """.trimIndent()

        val decoded = Database.fromJson(json)
        val device = decoded.djiDevices.devices.single()
        assertEquals(deviceId, device.id)
        assertEquals("Action 4", device.name)
        assertEquals("OsmoAction4-1234", device.bluetoothPeripheralName)
        assertEquals(peripheralId, device.bluetoothPeripheralId)
        assertTrue(DjiPeripheralId.isForeign(device.bluetoothPeripheralId))
        assertNull(DjiPeripheralId.toMacAddress(device.bluetoothPeripheralId))
        assertFalse(device.canStartLive(hasLocalServerAddress = true))
        assertEquals("StudioWiFi", device.wifiSsid)
        assertEquals("secret-wifi-password", device.wifiPassword)
        assertEquals(SettingsDjiDeviceUrlType.SERVER, device.rtmpUrlType)
        assertEquals(streamId, device.serverRtmpStreamId)
        assertEquals("rtmp://192.168.1.50:1935/live/secret-key", device.serverRtmpUrl)
        assertEquals("rtmp://custom.example/live/key", device.customRtmpUrl)
        assertTrue(device.autoRestartStream)
        assertEquals(SettingsDjiDeviceImageStabilization.ROCK_STEADY_PLUS, device.imageStabilization)
        assertEquals(SettingsDjiDeviceResolution.R720P, device.resolution)
        assertEquals(25, device.fps)
        assertEquals(8_000_000L, device.bitrate)
        assertEquals(SettingsDjiDeviceVideoCodec.H264_AVC, device.videoCodec)
        assertTrue(device.isStarted)
        assertEquals(SettingsDjiDeviceModel.OSMO_ACTION_4, device.model)

        val wifi = decoded.savedWifiNetworks.single()
        assertEquals("StudioWiFi", wifi.ssid)
        assertEquals("secret-wifi-password", wifi.password)

        val reencoded = decoded.toJson()
        assertTrue("\"futureIosFlag\":42" in reencoded, reencoded)
        assertTrue("\"futureContainerKey\":\"keep-me\"" in reencoded, reencoded)
        assertTrue("\"futureWifiField\":true" in reencoded, reencoded)
        assertTrue("\"bluetoothPeripheralId\":\"${peripheralId.toString().uppercase()}\"" in reencoded, reencoded)
        assertTrue("\"imageStabilization\":\"rockSteadyPlus\"" in reencoded, reencoded)
        assertTrue("\"videoCodec\":\"H.264/AVC\"" in reencoded, reencoded)
        assertTrue("\"model\":\"osmoAction4\"" in reencoded, reencoded)
        assertEquals(decoded, Database.fromJson(reencoded))
    }

    @Test
    fun androidPeripheralIdRoundTripsMacAddressAndRejectsForeignUuid() {
        val mac = "aa:bb:cc:12:34:ff"
        val uuid = DjiPeripheralId.fromMacAddress(mac)
        assertEquals("4E58424C-4530-4000-8000-AABBCC1234FF", uuid.toString().uppercase())
        assertEquals("AA:BB:CC:12:34:FF", DjiPeripheralId.toMacAddress(uuid))
        assertFalse(DjiPeripheralId.isForeign(uuid))

        val foreign = UUID.fromString("4E58424C-4530-4000-8001-AABBCC1234FF")
        assertTrue(DjiPeripheralId.isForeign(foreign))
        assertNull(DjiPeripheralId.toMacAddress(foreign))
        assertFalse(DjiPeripheralId.isForeign(null))

        assertFailsWith<IllegalArgumentException> { DjiPeripheralId.fromMacAddress("not-a-mac") }
    }

    @Test
    fun canStartLiveChecksPeripheralWifiAndRtmpUrl() {
        val localId = DjiPeripheralId.fromMacAddress("11:22:33:44:55:66")
        val foreignId = UUID.randomUUID()
        val base = SettingsDjiDevice(bluetoothPeripheralId = localId, wifiSsid = "Hotspot")

        assertTrue(base.canStartLive(hasLocalServerAddress = true))
        assertFalse(base.canStartLive(hasLocalServerAddress = false))
        assertTrue(base.copy(serverRtmpUrl = "rtmp://192.168.43.1:1935/live/k").canStartLive(hasLocalServerAddress = false))
        assertFalse(base.copy(serverRtmpUrl = "").canStartLive(hasLocalServerAddress = true))
        assertFalse(base.copy(wifiSsid = "").canStartLive(hasLocalServerAddress = true))
        assertFalse(base.copy(bluetoothPeripheralId = null).canStartLive(hasLocalServerAddress = true))
        assertFalse(base.copy(bluetoothPeripheralId = foreignId).canStartLive(hasLocalServerAddress = true))
        assertFalse(base.copy(rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM, customRtmpUrl = "").canStartLive(true))
        assertTrue(base.copy(rtmpUrlType = SettingsDjiDeviceUrlType.CUSTOM, customRtmpUrl = "rtmp://a/b").canStartLive(false))
    }

    @Test
    fun modelCapabilitiesMatchUpstream() {
        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_4.hasImageStabilization())
        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_5_PRO.hasImageStabilization())
        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_6.hasImageStabilization())
        assertTrue(SettingsDjiDeviceModel.OSMO_360.hasImageStabilization())
        assertFalse(SettingsDjiDeviceModel.OSMO_ACTION_3.hasImageStabilization())
        assertFalse(SettingsDjiDeviceModel.OSMO_POCKET_3.hasImageStabilization())

        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_5_PRO.hasNewProtocol())
        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_6.hasNewProtocol())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4.hasNewProtocol())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4_PRO.hasNewProtocol())
        assertTrue(SettingsDjiDeviceModel.OSMO_360.hasNewProtocol())
        assertFalse(SettingsDjiDeviceModel.OSMO_ACTION_4.hasNewProtocol())

        assertTrue(SettingsDjiDeviceModel.OSMO_ACTION_6.hasVideoCodec())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4.hasVideoCodec())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4_PRO.hasVideoCodec())
        assertFalse(SettingsDjiDeviceModel.OSMO_ACTION_5_PRO.hasVideoCodec())

        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_3.hasFps())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4.hasFps())
        assertTrue(SettingsDjiDeviceModel.OSMO_POCKET_4_PRO.hasFps())
        assertFalse(SettingsDjiDeviceModel.OSMO_ACTION_6.hasFps())
    }

    @Test
    fun validateRtmpRejectsBareKeyAndSchemelessHostAndAcceptsValidRtmpAndRtmps() {
        assertNull(StreamUrls.validateRtmp("rtmp://live.example.com/app/stream-key"))
        assertNull(StreamUrls.validateRtmp("rtmps://live.example.com:1936/app/stream-key"))
        assertNull(StreamUrls.validateRtmp("RTMP://192.168.43.1:1935/live/key"))

        assertTrue(StreamUrls.validateRtmp("bare-stream-key") != null)
        assertTrue(StreamUrls.validateRtmp("live.example.com/live/stream-key") != null)
        assertTrue(StreamUrls.validateRtmp("rtmp://live.example.com") != null)
        assertTrue(StreamUrls.validateRtmp("rtmp://live.example.com/") != null)
        assertTrue(StreamUrls.validateRtmp("rtmp:///live/key") != null)
        assertTrue(StreamUrls.validateRtmp("http://live.example.com/live/key") != null)
        assertTrue(StreamUrls.validateRtmp("srt://live.example.com:4000") != null)
        assertTrue(StreamUrls.validateRtmp("rtmp://live.example.com:99999/live/key") != null)
        assertTrue(StreamUrls.validateRtmp("rtmp://live.example.com/live/key with space") != null)
        assertTrue(StreamUrls.validateRtmp("") != null)
    }
}
