// Port of MoblinTests/Moblin/Integrations/Dji/DjiDevice/DjiDeviceSuite.swift @6c649424f,
// plus CRC, framing, model detection, stabilization, codec and frame-rate vectors.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceImageStabilization
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceResolution
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpstreamDjiDeviceSuiteTest {
    @Test
    fun startStreamingOsmoPocket4() {
        val payload = DjiStartStreamingMessagePayload2(
            rtmpUrl = "rtmp://192.168.1.59/live/1",
            resolution = SettingsDjiDeviceResolution.R1080P,
            fps = 30,
            bitrateKbps = 5000,
            codec = "HEVC",
            enhancedRtmp = true,
            middle = DjiStartStreamingMessagePayload2.OSMO_POCKET_4_MIDDLE,
        )
        val encoded = payload.encode()
        assertEquals(161, encoded.size)
        assertEquals(1, encoded[0].toInt() and 0xFF)
        assertEquals(158, (encoded[1].toInt() and 0xFF) or ((encoded[2].toInt() and 0xFF) shl 8))
        assertEquals("0a88130201030000009300", encoded.copyOfRange(3, 14).toHex())
        val obj = Json.parseToJsonElement(encoded.copyOfRange(14, 161).decodeToString()).jsonObject
        assertEquals(true, obj.getValue("EnhancedRTMP").jsonPrimitive.boolean)
        assertEquals("HEVC", obj.getValue("codec").jsonPrimitive.content)
        assertEquals("landscape", obj.getValue("orientation").jsonPrimitive.content)
        assertEquals("rtmp://192.168.1.59/live/1", obj.getValue("rtmpAddress").jsonPrimitive.content)
        assertEquals(false, obj.getValue("supportStopLive").jsonPrimitive.boolean)
        assertEquals(0, obj.getValue("watermark").jsonPrimitive.int)
    }

    @Test
    fun startStreamingOsmoAction6() {
        val payload = DjiStartStreamingMessagePayload2(
            rtmpUrl = "rtmp://192.168.1.59/live/123456789",
            resolution = SettingsDjiDeviceResolution.R720P,
            fps = 30,
            bitrateKbps = 7000,
            codec = "AVC",
            enhancedRtmp = false,
            middle = DjiStartStreamingMessagePayload2.OSMO_ACTION_6_MIDDLE,
        )
        val encoded = payload.encode()
        assertEquals(169, encoded.size)
        assertEquals(1, encoded[0].toInt() and 0xFF)
        assertEquals(166, (encoded[1].toInt() and 0xFF) or ((encoded[2].toInt() and 0xFF) shl 8))
        assertEquals("04581bfe00030000009b00", encoded.copyOfRange(3, 14).toHex())
        val obj = Json.parseToJsonElement(encoded.copyOfRange(14, 169).decodeToString()).jsonObject
        assertEquals(false, obj.getValue("EnhancedRTMP").jsonPrimitive.boolean)
        assertEquals("AVC", obj.getValue("codec").jsonPrimitive.content)
        assertEquals("landscape", obj.getValue("orientation").jsonPrimitive.content)
        assertEquals("rtmp://192.168.1.59/live/123456789", obj.getValue("rtmpAddress").jsonPrimitive.content)
        assertEquals(false, obj.getValue("supportStopLive").jsonPrimitive.boolean)
        assertEquals(0, obj.getValue("watermark").jsonPrimitive.int)
    }

    @Test
    fun startStreamingOsmoAction4() {
        val payload = DjiStartStreamingMessagePayload(
            rtmpUrl = "rtmp://110.144.9.240:1935/publish/live",
            resolution = SettingsDjiDeviceResolution.R1080P,
            fps = 30,
            bitrateKbps = 6000,
        )
        assertEquals(
            "0031000a7017020003000000260072746d703a2f2f3131302e3134342e392e3234303a313933352f7075626c6973682f6c697665",
            payload.encode().toHex(),
        )
    }

    @Test
    fun modelOsmoAction6() {
        val data = byteArrayOf(
            0xAA.toByte(), 0x08, 0x18, 0x00, 0xFA.toByte(), 0x0C, 0x9A.toByte(), 0xE6.toByte(),
            0xA0.toByte(), 0x97.toByte(), 0x56, 0x00,
        )
        assertTrue(isDjiDevice(data))
        assertEquals(SettingsDjiDeviceModel.OSMO_ACTION_6, djiModelFromManufacturerData(data))
    }

    @Test
    fun modelOsmoPocket4Pro() {
        var data = byteArrayOf(
            0xAA.toByte(), 0x08, 0x00, 0x00, 0x00, 0xCF.toByte(), 0x00, 0x04,
            0x76, 0xEA.toByte(), 0x8B.toByte(), 0x20, 0xDA.toByte(), 0x00, 0x00, 0x10,
        )
        assertTrue(isDjiDevice(data))
        assertEquals(SettingsDjiDeviceModel.OSMO_POCKET_4_PRO, djiModelFromManufacturerData(data))
        data = byteArrayOf(
            0xAA.toByte(), 0x08, 0x00, 0x00, 0x00, 0xC1.toByte(), 0x00, 0x04,
            0xFD.toByte(), 0x9C.toByte(), 0xD3.toByte(), 0x20, 0xDA.toByte(), 0x00, 0x00, 0x40,
        )
        assertEquals(SettingsDjiDeviceModel.OSMO_POCKET_4_PRO, djiModelFromManufacturerData(data))
    }

    @Test
    fun allKnownModelsAndCompanyIdsAreRecognized() {
        val cases = listOf(
            byteArrayOf(0x10, 0x00) to SettingsDjiDeviceModel.OSMO_ACTION_2,
            byteArrayOf(0x12, 0x00) to SettingsDjiDeviceModel.OSMO_ACTION_3,
            byteArrayOf(0x14, 0x00) to SettingsDjiDeviceModel.OSMO_ACTION_4,
            byteArrayOf(0x15, 0x00) to SettingsDjiDeviceModel.OSMO_ACTION_5_PRO,
            byteArrayOf(0x17, 0x00) to SettingsDjiDeviceModel.OSMO_360,
            byteArrayOf(0x18, 0x00) to SettingsDjiDeviceModel.OSMO_ACTION_6,
            byteArrayOf(0x18, 0x01) to SettingsDjiDeviceModel.OSMO_ACTION_6,
            byteArrayOf(0x20, 0x00) to SettingsDjiDeviceModel.OSMO_POCKET_3,
            byteArrayOf(0x21, 0x00) to SettingsDjiDeviceModel.OSMO_POCKET_4,
            byteArrayOf(0x99.toByte(), 0x00) to SettingsDjiDeviceModel.UNKNOWN,
        )
        for ((payload, expected) in cases) {
            val djiData = manufacturerDataWithCompanyId(DJI_COMPANY_ID, payload)
            assertTrue(isDjiDevice(djiData))
            assertEquals(expected, djiModelFromManufacturerData(djiData))

            val xtraData = manufacturerDataWithCompanyId(XTRA_COMPANY_ID, payload)
            assertTrue(isDjiDevice(xtraData))
            assertEquals(expected, djiModelFromManufacturerData(xtraData))
        }
        assertFalse(isDjiDevice(manufacturerDataWithCompanyId(0x004C, byteArrayOf(0x14, 0x00))))
        assertFalse(isDjiDevice(byteArrayOf(0xAA.toByte())))
        assertEquals(SettingsDjiDeviceModel.UNKNOWN, djiModelFromManufacturerData(byteArrayOf(0xAA.toByte(), 0x08, 0x14)))
        assertEquals(
            SettingsDjiDeviceModel.UNKNOWN,
            djiModelFromManufacturerData(byteArrayOf(0xAA.toByte(), 0x08, 0x00, 0x00, 0x01)),
        )
    }

    @Test
    fun crc8AndCrc16MatchKnownDjiVectorsAndRejectCorruption() {
        val message = DjiMessage(
            target = DjiDevice.PREPARING_TO_LIVESTREAM_TARGET,
            id = DjiDevice.PREPARING_TO_LIVESTREAM_TRANSACTION_ID,
            type = DjiDevice.PREPARING_TO_LIVESTREAM_TYPE,
            payload = DjiPreparingToLivestreamMessagePayload().encode(),
        )
        val encoded = message.encode()
        assertEquals(14, encoded.size)
        // Header: 55 0E 04 -> CRC8 = 0x66
        assertEquals("550e0466", encoded.copyOfRange(0, 4).toHex())
        assertEquals(0xDF11, (encoded[12].toInt() and 0xFF) or ((encoded[13].toInt() and 0xFF) shl 8))
        assertEquals(message, DjiMessage.decode(encoded))

        // Corrupting any byte causes decode to fail.
        for (i in encoded.indices) {
            val corrupted = encoded.copyOf()
            corrupted[i] = (corrupted[i].toInt() xor 0x01).toByte()
            assertFailsWith<DjiMessageException>("byte $i") { DjiMessage.decode(corrupted) }
        }
        assertFailsWith<DjiMessageException> { DjiMessage.decode(encoded.copyOfRange(0, 12)) }
        assertFailsWith<DjiMessageException> { DjiMessage.decode(encoded + byteArrayOf(0)) }

        // toString must never expose secret payload contents.
        val wifi = DjiMessage(
            target = DjiDevice.SETUP_WIFI_TARGET,
            id = DjiDevice.SETUP_WIFI_TRANSACTION_ID,
            type = DjiDevice.SETUP_WIFI_TYPE,
            payload = DjiSetupWifiMessagePayload("MyNet", "super-secret-password").encode(),
        )
        assertFalse("super-secret-password" in wifi.toString())
        assertFalse("MyNet" in wifi.toString())
    }

    @Test
    fun configurePayloadEncodesEveryStabilizationAndModelByte() {
        val expected = listOf(
            SettingsDjiDeviceImageStabilization.OFF to 0,
            SettingsDjiDeviceImageStabilization.ROCK_STEADY to 1,
            SettingsDjiDeviceImageStabilization.ROCK_STEADY_PLUS to 3,
            SettingsDjiDeviceImageStabilization.HORIZON_BALANCING to 4,
            SettingsDjiDeviceImageStabilization.HORIZON_STEADY to 2,
        )
        for ((mode, modeByte) in expected) {
            assertContentEquals(
                byteArrayOf(0x01, 0x01, 0x08, 0x00, 0x01, modeByte.toByte()),
                DjiConfigureMessagePayload(mode, oa5 = false).encode(),
            )
            assertContentEquals(
                byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, modeByte.toByte()),
                DjiConfigureMessagePayload(mode, oa5 = true).encode(),
            )
        }
    }

    @Test
    fun resolutionFpsAndStatusPayloadsMatchUpstream() {
        assertEquals(0x47, toDjiResolution(SettingsDjiDeviceResolution.R480P))
        assertEquals(0x04, toDjiResolution(SettingsDjiDeviceResolution.R720P))
        assertEquals(0x0A, toDjiResolution(SettingsDjiDeviceResolution.R1080P))
        assertEquals(2, toDjiFps(25))
        assertEquals(3, toDjiFps(30))
        assertEquals(0, toDjiFps(60))

        assertNull(DjiStatusMessagePayload.decode(ByteArray(20)))
        val statusBytes = ByteArray(21).also { it[20] = 73 }
        assertEquals(DjiStatusMessagePayload(73), DjiStatusMessagePayload.decode(statusBytes))
    }

    @Test
    fun frameAssemblerHandlesFragmentedAndCorruptChunks() {
        val assembler = DjiFrameAssembler()
        val frame = DjiMessage(
            target = DjiDevice.START_STREAMING_TARGET,
            id = DjiDevice.START_STREAMING_TRANSACTION_ID,
            type = DjiDevice.START_STREAMING_TYPE,
            payload = ByteArray(35) { it.toByte() },
        ).encode()

        // Prefix noise + split into 20-byte MTU chunks.
        val noisy = byteArrayOf(0x12, 0x55, 0x04, 0x00, 0xFF.toByte()) + frame
        val received = mutableListOf<DjiMessage>()
        var i = 0
        while (i < noisy.size) {
            received += assembler.feed(noisy.copyOfRange(i, minOf(i + 20, noisy.size)))
            i += 20
        }
        assertEquals(1, received.size)
        assertEquals(DjiDevice.START_STREAMING_TRANSACTION_ID, received.single().id)
        assertEquals(35, received.single().payload.size)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
