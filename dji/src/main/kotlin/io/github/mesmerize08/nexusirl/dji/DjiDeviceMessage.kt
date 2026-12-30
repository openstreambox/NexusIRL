// Port of Moblin/Integrations/Dji/DjiDevice/DjiDeviceMessage.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.media.mux.ByteWriter
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceImageStabilization
import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceResolution
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class DjiPairMessagePayload(val pairPinCode: String) {
    fun encode(): ByteArray {
        val writer = ByteWriter(PAYLOAD.size + 1 + pairPinCode.length)
        writer.writeBytes(PAYLOAD)
        writer.writeBytes(djiPackString(pairPinCode))
        return writer.toByteArray()
    }

    companion object {
        val PAYLOAD = byteArrayOf(
            0x20, 0x32, 0x38, 0x34, 0x61, 0x65, 0x35, 0x62,
            0x38, 0x64, 0x37, 0x36, 0x62, 0x33, 0x33, 0x37,
            0x35, 0x61, 0x30, 0x34, 0x61, 0x36, 0x34, 0x31,
            0x37, 0x61, 0x64, 0x37, 0x31, 0x62, 0x65, 0x61,
            0x33,
        )
    }
}

class DjiPreparingToLivestreamMessagePayload {
    fun encode(): ByteArray = PAYLOAD.copyOf()

    companion object {
        val PAYLOAD = byteArrayOf(0x1A)
    }
}

class DjiSetupWifiMessagePayload(val wifiSsid: String, val wifiPassword: String) {
    fun encode(): ByteArray {
        val writer = ByteWriter()
        writer.writeBytes(djiPackString(wifiSsid))
        writer.writeBytes(djiPackString(wifiPassword))
        return writer.toByteArray()
    }
}

class DjiStartStreamingMessagePayload(
    val rtmpUrl: String,
    val resolution: SettingsDjiDeviceResolution,
    val fps: Int,
    val bitrateKbps: Int,
) {
    fun encode(): ByteArray {
        val body = ByteWriter()
        body.writeUInt8(toDjiResolution(resolution))
        body.writeUInt16Le(bitrateKbps)
        body.writeBytes(PAYLOAD_3)
        body.writeUInt8(toDjiFps(fps))
        body.writeBytes(PAYLOAD_4)
        body.writeBytes(djiPackUrl(rtmpUrl))
        val bodyBytes = body.toByteArray()
        val writer = ByteWriter(3 + bodyBytes.size)
        writer.writeUInt8(0x00)
        writer.writeUInt16Le(bodyBytes.size)
        writer.writeBytes(bodyBytes)
        return writer.toByteArray()
    }

    companion object {
        private val PAYLOAD_3 = byteArrayOf(0x02, 0x00)
        private val PAYLOAD_4 = byteArrayOf(0x00, 0x00, 0x00)
    }
}

class DjiConfirmStartStreamingMessagePayload {
    fun encode(): ByteArray = PAYLOAD.copyOf()

    companion object {
        val PAYLOAD = byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, 0x01)
    }
}

@Serializable
private data class StartStreamingJsonPayload(
    val codec: String,
    @SerialName("EnhancedRTMP")
    val enhancedRtmp: Boolean,
    val supportStopLive: Boolean,
    val watermark: Int,
    val rtmpAddress: String,
    val orientation: String,
)

private val startStreamingJson = Json { encodeDefaults = true }

class DjiStartStreamingMessagePayload2(
    val rtmpUrl: String,
    val resolution: SettingsDjiDeviceResolution,
    val fps: Int,
    val bitrateKbps: Int,
    val codec: String,
    val enhancedRtmp: Boolean,
    val middle: ByteArray,
) {
    fun encode(): ByteArray {
        val payload = StartStreamingJsonPayload(
            codec = codec,
            enhancedRtmp = enhancedRtmp,
            supportStopLive = false,
            watermark = 0,
            rtmpAddress = rtmpUrl,
            orientation = "landscape",
        )
        // Escape '/' as '\/' to match Swift JSONEncoder's exact wire output and Moblin's vectors.
        val data = startStreamingJson
            .encodeToString(StartStreamingJsonPayload.serializer(), payload)
            .replace("/", "\\/")
            .toByteArray(Charsets.UTF_8)
        val body = ByteWriter(11 + data.size)
        body.writeUInt8(toDjiResolution(resolution))
        body.writeUInt16Le(bitrateKbps)
        body.writeBytes(middle)
        body.writeUInt8(toDjiFps(fps))
        body.writeBytes(PADDING)
        body.writeUInt16Le(data.size)
        body.writeBytes(data)
        val bodyBytes = body.toByteArray()
        val writer = ByteWriter(3 + bodyBytes.size)
        writer.writeUInt8(0x01)
        writer.writeUInt16Le(bodyBytes.size)
        writer.writeBytes(bodyBytes)
        return writer.toByteArray()
    }

    companion object {
        val OSMO_ACTION_6_MIDDLE = byteArrayOf(0xFE.toByte(), 0x00)
        val OSMO_POCKET_4_MIDDLE = byteArrayOf(0x02, 0x01)
        private val PADDING = byteArrayOf(0x00, 0x00, 0x00)
    }
}

class DjiStopStreamingMessagePayload {
    fun encode(): ByteArray = PAYLOAD.copyOf()

    companion object {
        val PAYLOAD = byteArrayOf(0x01, 0x01, 0x1A, 0x00, 0x01, 0x02)
    }
}

class DjiConfigureMessagePayload(val imageStabilization: SettingsDjiDeviceImageStabilization, val oa5: Boolean) {
    fun encode(): ByteArray {
        val imageStabilizationByte = when (imageStabilization) {
            SettingsDjiDeviceImageStabilization.OFF -> 0
            SettingsDjiDeviceImageStabilization.ROCK_STEADY -> 1
            SettingsDjiDeviceImageStabilization.ROCK_STEADY_PLUS -> 3
            SettingsDjiDeviceImageStabilization.HORIZON_BALANCING -> 4
            SettingsDjiDeviceImageStabilization.HORIZON_STEADY -> 2
        }
        val byte1 = if (oa5) 0x1A else 0x08
        val writer = ByteWriter(6)
        writer.writeBytes(PAYLOAD_1)
        writer.writeUInt8(byte1)
        writer.writeBytes(PAYLOAD_2)
        writer.writeUInt8(imageStabilizationByte)
        return writer.toByteArray()
    }

    companion object {
        private val PAYLOAD_1 = byteArrayOf(0x01, 0x01)
        private val PAYLOAD_2 = byteArrayOf(0x00, 0x01)
    }
}

data class DjiStatusMessagePayload(val batteryPercentage: Int) {
    companion object {
        fun decode(payload: ByteArray): DjiStatusMessagePayload? {
            if (payload.size < 21) {
                return null
            }
            return DjiStatusMessagePayload(payload[20].toInt() and 0xFF)
        }
    }
}

fun toDjiFps(fps: Int): Int = when (fps) {
    25 -> 2
    30 -> 3
    else -> 0
}

fun toDjiResolution(resolution: SettingsDjiDeviceResolution): Int = when (resolution) {
    SettingsDjiDeviceResolution.R480P -> 0x47
    SettingsDjiDeviceResolution.R720P -> 0x04
    SettingsDjiDeviceResolution.R1080P -> 0x0A
}
