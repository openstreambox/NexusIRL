// Port of Moblin/Integrations/Dji/DjiDevice/DjiDeviceModel.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.settings.SettingsDjiDeviceModel

/** BLE company IDs (little-endian wire bytes `[0xAA, 0x08]` and `[0xAA, 0xF7]`). */
const val DJI_COMPANY_ID = 0x08AA
const val XTRA_COMPANY_ID = 0xF7AA

private val DJI_TECHNOLOGY_CO_LTD = byteArrayOf(0xAA.toByte(), 0x08)
private val XTRA_LTD = byteArrayOf(0xAA.toByte(), 0xF7.toByte())
private val MODEL_OSMO_ACTION_2 = byteArrayOf(0x10, 0x00)
private val MODEL_OSMO_ACTION_3 = byteArrayOf(0x12, 0x00)
private val MODEL_OSMO_ACTION_4 = byteArrayOf(0x14, 0x00)
private val MODEL_OSMO_ACTION_5_PRO = byteArrayOf(0x15, 0x00)
private val MODEL_OSMO_360 = byteArrayOf(0x17, 0x00)
private val MODEL_OSMO_ACTION_6 = byteArrayOf(0x18, 0x00)
private val MODEL_OSMO_ACTION_6_VARIANT = byteArrayOf(0x18, 0x01)
private val MODEL_OSMO_POCKET_3 = byteArrayOf(0x20, 0x00)
private val MODEL_OSMO_POCKET_4 = byteArrayOf(0x21, 0x00)
private val MODEL_NONE = byteArrayOf(0x00, 0x00)
private val PRODUCT_TYPE_OSMO_POCKET_4_PRO = byteArrayOf(0xDA.toByte(), 0x00)

/**
 * Reconstructs iOS-style manufacturer data (`[companyIdLo, companyIdHi, ...data]`) from Android's
 * `ScanRecord.getManufacturerSpecificData()`, which strips the 2-byte company identifier into the
 * map key.
 */
fun manufacturerDataWithCompanyId(companyId: Int, data: ByteArray): ByteArray {
    val result = ByteArray(2 + data.size)
    result[0] = (companyId and 0xFF).toByte()
    result[1] = ((companyId ushr 8) and 0xFF).toByte()
    data.copyInto(result, destinationOffset = 2)
    return result
}

fun isDjiDevice(manufacturerData: ByteArray): Boolean {
    if (manufacturerData.size < 2) {
        return false
    }
    return matchesAt(manufacturerData, 0, DJI_TECHNOLOGY_CO_LTD) || matchesAt(manufacturerData, 0, XTRA_LTD)
}

fun djiModelFromManufacturerData(data: ByteArray): SettingsDjiDeviceModel {
    if (data.size < 4) {
        return SettingsDjiDeviceModel.UNKNOWN
    }
    return when {
        matchesAt(data, 2, MODEL_OSMO_ACTION_2) -> SettingsDjiDeviceModel.OSMO_ACTION_2
        matchesAt(data, 2, MODEL_OSMO_ACTION_3) -> SettingsDjiDeviceModel.OSMO_ACTION_3
        matchesAt(data, 2, MODEL_OSMO_ACTION_4) -> SettingsDjiDeviceModel.OSMO_ACTION_4
        matchesAt(data, 2, MODEL_OSMO_POCKET_3) -> SettingsDjiDeviceModel.OSMO_POCKET_3
        matchesAt(data, 2, MODEL_OSMO_POCKET_4) -> SettingsDjiDeviceModel.OSMO_POCKET_4
        matchesAt(data, 2, MODEL_OSMO_ACTION_5_PRO) -> SettingsDjiDeviceModel.OSMO_ACTION_5_PRO
        matchesAt(data, 2, MODEL_OSMO_360) -> SettingsDjiDeviceModel.OSMO_360
        matchesAt(data, 2, MODEL_OSMO_ACTION_6) || matchesAt(data, 2, MODEL_OSMO_ACTION_6_VARIANT) ->
            SettingsDjiDeviceModel.OSMO_ACTION_6
        matchesAt(data, 2, MODEL_NONE) -> fromNoneDevice(data)
        else -> SettingsDjiDeviceModel.UNKNOWN
    }
}

private fun fromNoneDevice(data: ByteArray): SettingsDjiDeviceModel {
    if (data.size < 14) {
        return SettingsDjiDeviceModel.UNKNOWN
    }
    return if (matchesAt(data, 12, PRODUCT_TYPE_OSMO_POCKET_4_PRO)) {
        SettingsDjiDeviceModel.OSMO_POCKET_4_PRO
    } else {
        SettingsDjiDeviceModel.UNKNOWN
    }
}

private fun matchesAt(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
    if (offset + expected.size > data.size) {
        return false
    }
    for (i in expected.indices) {
        if (data[offset + i] != expected[i]) {
            return false
        }
    }
    return true
}
