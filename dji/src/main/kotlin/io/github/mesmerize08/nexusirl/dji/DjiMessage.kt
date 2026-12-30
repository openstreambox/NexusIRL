// Port of Moblin/Integrations/Dji/DjiMessage.swift @6c649424f.
package io.github.mesmerize08.nexusirl.dji

import io.github.mesmerize08.nexusirl.media.mux.ByteReader
import io.github.mesmerize08.nexusirl.media.mux.ByteWriter
import io.github.mesmerize08.nexusirl.media.mux.MuxException

private const val FIRST_BYTE = 0x55
private const val VERSION = 0x04
private const val HEADER_SIZE = 4
private const val MIN_MESSAGE_LENGTH = 13
private const val MAX_MESSAGE_LENGTH = 255

/** Thrown when encoding or decoding an invalid, oversized or corrupt DJI frame. */
class DjiMessageException(message: String) : Exception(message)

/**
 * Reflected CRC-8 matching CrcSwift(initialCrc=0xEE, polynom=0x31, xor=0x00, refIn=true, refOut=true).
 * Reflected initial value is bit-reverse(0xEE) = 0x77; reflected polynomial is bit-reverse(0x31) = 0x8C.
 */
fun djiCrc8(data: ByteArray, length: Int = data.size): Int {
    var crc = 0x77
    for (i in 0 until length) {
        crc = crc xor (data[i].toInt() and 0xFF)
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x8C else crc ushr 1
        }
    }
    return crc and 0xFF
}

/**
 * Reflected CRC-16 matching CrcSwift(initialCrc=0x496C, polynom=0x1021, xor=0x0000, refIn=true, refOut=true).
 * Reflected initial value is bit-reverse(0x496C) = 0x3692; reflected polynomial is bit-reverse(0x1021) = 0x8408.
 */
fun djiCrc16(data: ByteArray, length: Int = data.size): Int {
    var crc = 0x3692
    for (i in 0 until length) {
        crc = crc xor (data[i].toInt() and 0xFF)
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
        }
    }
    return crc and 0xFFFF
}

fun djiPackString(value: String): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    if (bytes.size > 0xFF) {
        throw DjiMessageException("String exceeds maximum 255 bytes")
    }
    val result = ByteArray(1 + bytes.size)
    result[0] = bytes.size.toByte()
    bytes.copyInto(result, destinationOffset = 1)
    return result
}

fun djiPackUrl(url: String): ByteArray {
    val bytes = url.toByteArray(Charsets.UTF_8)
    if (bytes.size > 0xFF) {
        throw DjiMessageException("URL exceeds maximum 255 bytes")
    }
    val result = ByteArray(2 + bytes.size)
    result[0] = bytes.size.toByte()
    result[1] = 0
    bytes.copyInto(result, destinationOffset = 2)
    return result
}

/** One framed DJI DUML message over BLE (FFF5 outbound, FFF4 inbound). */
class DjiMessage(val target: Int, val id: Int, val type: Int, val payload: ByteArray) {
    val encodedLength: Int
        get() = MIN_MESSAGE_LENGTH + payload.size

    fun encode(): ByteArray {
        val totalLength = encodedLength
        if (totalLength > MAX_MESSAGE_LENGTH) {
            throw DjiMessageException("DJI frame length $totalLength exceeds maximum $MAX_MESSAGE_LENGTH bytes")
        }
        val writer = ByteWriter(totalLength)
        writer.writeUInt8(FIRST_BYTE)
        writer.writeUInt8(totalLength)
        writer.writeUInt8(VERSION)
        val header = writer.toByteArray()
        writer.writeUInt8(djiCrc8(header))
        writer.writeUInt16Le(target)
        writer.writeUInt16Le(id)
        writer.writeUInt24Le(type)
        writer.writeBytes(payload)
        val body = writer.toByteArray()
        writer.writeUInt16Le(djiCrc16(body))
        return writer.toByteArray()
    }

    override fun equals(other: Any?): Boolean = other is DjiMessage &&
        target == other.target &&
        id == other.id &&
        type == other.type &&
        payload.contentEquals(other.payload)

    override fun hashCode(): Int {
        var result = target
        result = 31 * result + id
        result = 31 * result + type
        result = 31 * result + payload.contentHashCode()
        return result
    }

    /** Never dumps payload bytes (may hold Wi-Fi credentials or RTMP stream keys). */
    override fun toString(): String =
        "DjiMessage(target=0x${target.toString(16)}, id=0x${id.toString(16)}, type=0x${type.toString(16)}, bytes=${payload.size})"

    companion object {
        const val MIN_LENGTH = MIN_MESSAGE_LENGTH
        const val MAX_LENGTH = MAX_MESSAGE_LENGTH
        const val MAX_PAYLOAD_LENGTH = MAX_MESSAGE_LENGTH - MIN_MESSAGE_LENGTH

        fun decode(data: ByteArray): DjiMessage {
            if (data.size < MIN_MESSAGE_LENGTH) {
                throw DjiMessageException("Message too short")
            }
            val reader = ByteReader(data)
            try {
                if (reader.readUInt8() != FIRST_BYTE) {
                    throw DjiMessageException("Bad first byte")
                }
                val length = reader.readUInt8()
                if (data.size != length) {
                    throw DjiMessageException("Bad length")
                }
                if (reader.readUInt8() != VERSION) {
                    throw DjiMessageException("Bad version")
                }
                val headerCrc = reader.readUInt8()
                val calculatedHeaderCrc = djiCrc8(data, 3)
                if (headerCrc != calculatedHeaderCrc) {
                    throw DjiMessageException("Calculated header CRC $calculatedHeaderCrc does not match received CRC $headerCrc")
                }
                val target = reader.readUInt16Le()
                val id = reader.readUInt16Le()
                val type = reader.readUInt24Le()
                val payload = reader.readBytes(reader.bytesAvailable - 2)
                val crc = reader.readUInt16Le()
                val calculatedCrc = djiCrc16(data, data.size - 2)
                if (crc != calculatedCrc) {
                    throw DjiMessageException("Calculated CRC $calculatedCrc does not match received CRC $crc")
                }
                return DjiMessage(target = target, id = id, type = type, payload = payload)
            } catch (e: MuxException) {
                throw DjiMessageException(e.message ?: "Truncated message")
            }
        }
    }
}

/**
 * Reassembles incoming DJI frames from BLE notifications, supporting both single-packet messages
 * and frames fragmented across multiple notifications when the negotiated ATT MTU is small.
 * Corrupt bytes are discarded without poisoning subsequent valid frames.
 */
class DjiFrameAssembler {
    private var buffer = ByteArray(0)

    fun reset() {
        buffer = ByteArray(0)
    }

    fun feed(chunk: ByteArray): List<DjiMessage> {
        if (chunk.isEmpty()) {
            return emptyList()
        }
        // Fast path: a complete valid frame in one notification replaces any stale partial state.
        runCatching { DjiMessage.decode(chunk) }.getOrNull()?.let { message ->
            buffer = ByteArray(0)
            return listOf(message)
        }
        val combined = ByteArray(buffer.size + chunk.size)
        buffer.copyInto(combined, 0)
        chunk.copyInto(combined, buffer.size)
        val decoded = mutableListOf<DjiMessage>()
        var offset = 0
        while (offset < combined.size) {
            if ((combined[offset].toInt() and 0xFF) != FIRST_BYTE) {
                offset += 1
                continue
            }
            val remaining = combined.size - offset
            if (remaining < HEADER_SIZE) {
                break
            }
            val length = combined[offset + 1].toInt() and 0xFF
            val version = combined[offset + 2].toInt() and 0xFF
            val headerCrc = combined[offset + 3].toInt() and 0xFF
            val headerSlice = combined.copyOfRange(offset, offset + 3)
            if (length < MIN_MESSAGE_LENGTH || version != VERSION || headerCrc != djiCrc8(headerSlice)) {
                offset += 1
                continue
            }
            if (remaining < length) {
                break
            }
            val frame = combined.copyOfRange(offset, offset + length)
            val message = runCatching { DjiMessage.decode(frame) }.getOrNull()
            if (message != null) {
                decoded += message
                offset += length
            } else {
                offset += 1
            }
        }
        val tailLength = combined.size - offset
        buffer = if (tailLength in 1 until 256) {
            combined.copyOfRange(offset, combined.size)
        } else {
            ByteArray(0)
        }
        return decoded
    }
}
