package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.nio.ByteBuffer
import kotlin.test.assertEquals

/** One sample as a player reads it. Times are in ticks of the track, [id] is its [sampleNumber]. */
internal data class ReadSample(val fragment: Int, val id: Int, val dts: Long, val pts: Long, val duration: Long)

/** Two bytes that tell samples apart, to be put at the end of each. Never zero, so no start code can come out of it. */
internal fun sampleNumber(id: Int) = byteArrayOf((id / 100 + 1).toByte(), (id % 100 + 1).toByte())

/** Reads the samples of [trackId] in file order through `tfdt` and `trun`. */
internal fun readSamples(file: ByteArray, trackId: Int): List<ReadSample> {
    val data = ByteBuffer.wrap(file)
    val samples = ArrayList<ReadSample>()
    var fragment = -1

    fun forEachBox(start: Int, end: Int, action: (type: String, payload: Int, boxEnd: Int) -> Unit) {
        var pos = start
        while (pos < end) {
            val size = data.getInt(pos)
            check(size >= 8 && pos + size <= end) { "Box of $size bytes at $pos does not fit" }
            action(String(file, pos + 4, 4, Charsets.US_ASCII), pos + 8, pos + size)
            pos += size
        }
    }
    var samplesEnd = -1
    forEachBox(0, file.size) { type, moofPayload, moofEnd ->
        if (type == "mdat") {
            assertEquals(moofEnd, samplesEnd, "Samples do not fill their mdat")
        }
        if (type == "moof") {
            fragment++
            forEachBox(moofPayload, moofEnd) { trafType, trafPayload, trafEnd ->
                var track = 0
                var dts = 0L
                if (trafType == "traf") {
                    forEachBox(trafPayload, trafEnd) { boxType, payload, _ ->
                        when (boxType) {
                            "tfhd" -> track = data.getInt(payload + 4)
                            "tfdt" -> dts = data.getLong(payload + 4)
                            "trun" -> {
                                val flags = data.getInt(payload) and 0xFFFFFF
                                var sampleData = moofPayload - 8 + data.getInt(payload + 8)
                                var pos = payload + 12
                                repeat(data.getInt(payload + 4)) {
                                    val duration = data.getInt(pos).toLong() and 0xFFFF_FFFFL
                                    val size = data.getInt(pos + 4)
                                    pos += if (flags and 0x400 != 0) 12 else 8
                                    var offset = 0
                                    if (flags and 0x800 != 0) {
                                        offset = data.getInt(pos)
                                        pos += 4
                                    }
                                    if (track == trackId) {
                                        val id = (file[sampleData + size - 2] - 1) * 100 + file[sampleData + size - 1] - 1
                                        samples.add(ReadSample(fragment, id, dts, dts + offset, duration))
                                    }
                                    dts += duration
                                    sampleData += size
                                }
                                samplesEnd = sampleData
                            }
                        }
                    }
                }
            }
        }
    }
    return samples
}
