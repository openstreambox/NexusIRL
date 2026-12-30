// Port of Moblin/Various/Settings/SettingsDjiDevice.swift and SettingsWiFi in
// Moblin/Various/Settings/Settings.swift @6c649424f.
@file:OptIn(ExperimentalSerializationApi::class)

package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SUuid
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreserving
import io.github.mesmerize08.nexusirl.core.codable.SwiftPreservingSerializer
import io.github.mesmerize08.nexusirl.core.codable.SwiftRawValueEnum
import io.github.mesmerize08.nexusirl.core.codable.SwiftRawValueEnumSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonObject
import java.util.Locale
import java.util.UUID

/** Upstream `SettingsDjiDeviceUrlType`. */
@Serializable(with = SettingsDjiDeviceUrlType.Serializer::class)
enum class SettingsDjiDeviceUrlType(override val rawValue: String) : SwiftRawValueEnum {
    SERVER("Server"),
    CUSTOM("Custom"),
    ;

    object Serializer : SwiftRawValueEnumSerializer<SettingsDjiDeviceUrlType>("SettingsDjiDeviceUrlType", entries, SERVER)
}

/** Upstream `SettingsDjiDeviceImageStabilization`. */
@Serializable(with = SettingsDjiDeviceImageStabilization.Serializer::class)
enum class SettingsDjiDeviceImageStabilization(override val rawValue: String, val displayName: String) : SwiftRawValueEnum {
    OFF("off", "Off"),
    ROCK_STEADY("rockSteady", "RockSteady"),
    ROCK_STEADY_PLUS("rockSteadyPlus", "RockSteady+"),
    HORIZON_BALANCING("horizonBalancing", "HorizonBalancing"),
    HORIZON_STEADY("horizonSteady", "HorizonSteady"),
    ;

    object Serializer : SwiftRawValueEnumSerializer<SettingsDjiDeviceImageStabilization>(
        "SettingsDjiDeviceImageStabilization",
        entries,
        OFF,
    )
}

/** Upstream `SettingsDjiDeviceResolution`. */
@Serializable(with = SettingsDjiDeviceResolution.Serializer::class)
enum class SettingsDjiDeviceResolution(override val rawValue: String) : SwiftRawValueEnum {
    R1080P("1080p"),
    R720P("720p"),
    R480P("480p"),
    ;

    object Serializer : SwiftRawValueEnumSerializer<SettingsDjiDeviceResolution>("SettingsDjiDeviceResolution", entries, R1080P)
}

/** Upstream `SettingsDjiDeviceModel`. */
@Serializable(with = SettingsDjiDeviceModel.Serializer::class)
enum class SettingsDjiDeviceModel(override val rawValue: String, val displayName: String) : SwiftRawValueEnum {
    OSMO_ACTION_2("osmoAction2", "Osmo Action 2"),
    OSMO_ACTION_3("osmoAction3", "Osmo Action 3"),
    OSMO_ACTION_4("osmoAction4", "Osmo Action 4"),
    OSMO_ACTION_5_PRO("osmoAction5Pro", "Osmo Action 5 Pro"),
    OSMO_ACTION_6("osmoAction6", "Osmo Action 6"),
    OSMO_POCKET_3("osmoPocket3", "Osmo Pocket 3"),
    OSMO_POCKET_4("osmoPocket4", "Osmo Pocket 4"),
    OSMO_POCKET_4_PRO("osmoPocket4Pro", "Osmo Pocket 4 Pro"),
    OSMO_360("osmo360", "Osmo 360"),
    UNKNOWN("unknown", "Unknown"),
    ;

    fun hasImageStabilization(): Boolean = when (this) {
        OSMO_ACTION_4, OSMO_ACTION_5_PRO, OSMO_ACTION_6, OSMO_360 -> true
        OSMO_ACTION_2, OSMO_ACTION_3, OSMO_POCKET_3, OSMO_POCKET_4, OSMO_POCKET_4_PRO, UNKNOWN -> false
    }

    fun hasNewProtocol(): Boolean = when (this) {
        OSMO_ACTION_5_PRO, OSMO_ACTION_6, OSMO_POCKET_4, OSMO_POCKET_4_PRO, OSMO_360 -> true
        OSMO_ACTION_2, OSMO_ACTION_3, OSMO_ACTION_4, OSMO_POCKET_3, UNKNOWN -> false
    }

    fun hasVideoCodec(): Boolean = when (this) {
        OSMO_ACTION_6, OSMO_POCKET_4, OSMO_POCKET_4_PRO -> true
        OSMO_ACTION_2, OSMO_ACTION_3, OSMO_ACTION_4, OSMO_ACTION_5_PRO, OSMO_POCKET_3, OSMO_360, UNKNOWN -> false
    }

    fun hasFps(): Boolean = when (this) {
        OSMO_POCKET_3, OSMO_POCKET_4, OSMO_POCKET_4_PRO -> true
        OSMO_ACTION_2, OSMO_ACTION_3, OSMO_ACTION_4, OSMO_ACTION_5_PRO, OSMO_ACTION_6, OSMO_360, UNKNOWN -> false
    }

    object Serializer : SwiftRawValueEnumSerializer<SettingsDjiDeviceModel>("SettingsDjiDeviceModel", entries, UNKNOWN)
}

/** Upstream `SettingsDjiDeviceVideoCodec`. */
@Serializable(with = SettingsDjiDeviceVideoCodec.Serializer::class)
enum class SettingsDjiDeviceVideoCodec(override val rawValue: String) : SwiftRawValueEnum {
    H265_HEVC("H.265/HEVC"),
    H264_AVC("H.264/AVC"),
    ;

    fun toDjiCodec(): String = when (this) {
        H264_AVC -> "AVC"
        H265_HEVC -> "HEVC"
    }

    fun toDjiEnhancedRtmp(): Boolean = when (this) {
        H264_AVC -> false
        H265_HEVC -> true
    }

    object Serializer : SwiftRawValueEnumSerializer<SettingsDjiDeviceVideoCodec>(
        "SettingsDjiDeviceVideoCodec",
        entries,
        H265_HEVC,
    )
}

/**
 * Encodes an Android BLE MAC address inside Moblin's `bluetoothPeripheralId` UUID field using a
 * fixed 10-byte prefix (`4E58424C-4530-4000-8000-`) and the 6-byte MAC address in the last 6 bytes.
 *
 * A UUID without this prefix came from another platform (such as iOS CoreBluetooth, whose per-phone
 * peripheral UUID has no meaning on Android): keep it in settings for round trips, show that the
 * camera must be picked again, and never try to connect to it.
 */
object DjiPeripheralId {
    private const val PREFIX_MSB = 0x4E58424C_45304000L
    private const val PREFIX_LSB_TOP = 0x8000L
    private const val MAC_MASK = 0x0000FFFF_FFFFFFFFL
    private val macPattern = Regex("^[0-9a-fA-F]{2}(:[0-9a-fA-F]{2}){5}$")

    fun fromMacAddress(address: String): UUID {
        require(macPattern.matches(address)) { "Invalid Bluetooth MAC address: $address" }
        var mac = 0L
        for (part in address.split(':')) {
            mac = (mac shl 8) or part.toLong(16)
        }
        return UUID(PREFIX_MSB, (PREFIX_LSB_TOP shl 48) or (mac and MAC_MASK))
    }

    fun toMacAddress(id: UUID?): String? {
        if (id == null) {
            return null
        }
        if (id.mostSignificantBits != PREFIX_MSB || (id.leastSignificantBits ushr 48) != PREFIX_LSB_TOP) {
            return null
        }
        val mac = id.leastSignificantBits and MAC_MASK
        val parts = Array(6) { index ->
            val shift = (5 - index) * 8
            String.format(Locale.US, "%02X", (mac ushr shift) and 0xFFL)
        }
        return parts.joinToString(":")
    }

    /** True when [id] is set but does not carry Android's MAC prefix (e.g. imported from iOS). */
    fun isForeign(id: UUID?): Boolean = id != null && toMacAddress(id) == null
}

/** Upstream `djiDeviceBitrates`. */
val DJI_DEVICE_BITRATES: List<Long> = listOf(
    20_000_000L,
    16_000_000L,
    12_000_000L,
    10_000_000L,
    8_000_000L,
    6_000_000L,
    4_000_000L,
    2_000_000L,
)

/** Upstream `djiDeviceFpss`. */
val DJI_DEVICE_FPSS: List<Int> = listOf(25, 30)

/** Upstream `SettingsDjiDevice`. Secrets (`wifiPassword`, `serverRtmpUrl`, `customRtmpUrl`) go through SecretStore. */
@KeepGeneratedSerializer
@Serializable(with = SettingsDjiDevice.Serializer::class)
data class SettingsDjiDevice(
    val id: SUuid = UUID.randomUUID(),
    val name: String = BASE_NAME,
    val bluetoothPeripheralName: String? = null,
    val bluetoothPeripheralId: SUuid? = null,
    val wifiSsid: String = "",
    val wifiPassword: String = "",
    val rtmpUrlType: SettingsDjiDeviceUrlType = SettingsDjiDeviceUrlType.SERVER,
    val serverRtmpStreamId: SUuid = UUID.randomUUID(),
    val serverRtmpUrl: String? = null,
    val customRtmpUrl: String = "",
    val autoRestartStream: Boolean = false,
    val imageStabilization: SettingsDjiDeviceImageStabilization = SettingsDjiDeviceImageStabilization.OFF,
    val resolution: SettingsDjiDeviceResolution = SettingsDjiDeviceResolution.R1080P,
    val fps: Int = 30,
    val bitrate: Long = 6_000_000L,
    val videoCodec: SettingsDjiDeviceVideoCodec = SettingsDjiDeviceVideoCodec.H265_HEVC,
    val isStarted: Boolean = false,
    val model: SettingsDjiDeviceModel = SettingsDjiDeviceModel.UNKNOWN,
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsDjiDevice>(generatedSerializer())

    /**
     * Upstream `SettingsDjiDevice.canStartLive`, adapted for Android: rejects foreign (iOS)
     * peripheral IDs so the user must pick the camera on this phone before starting.
     */
    fun canStartLive(hasLocalServerAddress: Boolean): Boolean {
        if (DjiPeripheralId.toMacAddress(bluetoothPeripheralId) == null) {
            return false
        }
        if (wifiSsid.isEmpty()) {
            return false
        }
        return when (rtmpUrlType) {
            SettingsDjiDeviceUrlType.SERVER -> {
                val fixed = serverRtmpUrl
                if (fixed != null) fixed.isNotEmpty() else hasLocalServerAddress
            }
            SettingsDjiDeviceUrlType.CUSTOM -> customRtmpUrl.isNotEmpty()
        }
    }

    companion object {
        const val BASE_NAME = "My device"
    }
}

/** Upstream `SettingsDjiDevices`. */
@KeepGeneratedSerializer
@Serializable(with = SettingsDjiDevices.Serializer::class)
data class SettingsDjiDevices(
    val devices: List<SettingsDjiDevice> = emptyList(),
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsDjiDevices>(generatedSerializer())
}

/** Upstream `SettingsWiFi` (`Database.savedWifiNetworks`). [password] is stored in SecretStore. */
@KeepGeneratedSerializer
@Serializable(with = SettingsWiFi.Serializer::class)
data class SettingsWiFi(
    val ssid: String = "",
    val password: String = "",
    @Transient override var extra: JsonObject = JsonObject(emptyMap()),
) : SwiftPreserving {
    object Serializer : SwiftPreservingSerializer<SettingsWiFi>(generatedSerializer())
}
