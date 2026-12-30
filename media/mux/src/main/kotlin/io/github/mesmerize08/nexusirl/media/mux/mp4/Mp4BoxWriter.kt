package io.github.mesmerize08.nexusirl.media.mux.mp4

import io.github.mesmerize08.nexusirl.media.mux.ByteWriter
import io.github.mesmerize08.nexusirl.media.mux.MuxException
import io.github.mesmerize08.nexusirl.media.mux.nal.AvcNalUnitType
import io.github.mesmerize08.nexusirl.media.mux.nal.HevcNalUnitType
import io.github.mesmerize08.nexusirl.media.mux.nal.NalUnitReader
import io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits
import java.io.ByteArrayOutputStream

/** Video codec supported by the fragmented MP4 writer. */
enum class Mp4VideoCodec {
    AVC,
    HEVC,
}

/** Configuration for a video track in an MP4 init segment. */
data class Mp4VideoTrackConfig(
    val trackId: Int,
    val codec: Mp4VideoCodec,
    val width: Int,
    val height: Int,
    val timescale: Int = DEFAULT_VIDEO_TIMESCALE,
    val rotationDegrees: Int = 0,
    val sps: List<ByteArray>,
    val pps: List<ByteArray>,
    val vps: List<ByteArray> = emptyList(),
) {
    companion object {
        const val DEFAULT_VIDEO_TIMESCALE = 90_000
    }
}

/** Configuration for an AAC audio track in an MP4 init segment. */
data class Mp4AudioTrackConfig(val trackId: Int, val sampleRate: Int, val channels: Int, val audioSpecificConfig: ByteArray)

/** One encoded sample in a track fragment run (`trun`). */
internal class FragmentSample(val data: ByteArray, val duration: Long, val isSync: Boolean, val compositionTimeOffset: Int = 0)

/** One track's contribution to a movie fragment (`traf` + its slice of `mdat`). */
internal class TrackFragment(val trackId: Int, val baseMediaDecodeTime: Long, val isVideo: Boolean, val samples: List<FragmentSample>) {
    val totalDataBytes: Long
        get() {
            var sum = 0L
            for (sample in samples) {
                sum += sample.data.size
            }
            return sum
        }
}

/** One random-access entry recorded for `tfra` at normal stop. */
internal data class RandomAccessEntry(
    val time: Long,
    val moofOffset: Long,
    val trafNumber: Int,
    val trunNumber: Int = 1,
    val sampleNumber: Int = 1,
)

/** One fragment entry recorded for building `sidx` (Android seeking) at normal stop. */
internal data class SegmentIndexEntry(val referencedSize: Long, val subsegmentDuration: Long)

/** Two-phase `sidx` write: sync [bodyBytes] at [bodyOffset] first, then switch [headerBytes] at [headerOffset]. */
internal data class SidxStagedWrite(val bodyOffset: Long, val bodyBytes: ByteArray, val headerOffset: Long, val headerBytes: ByteArray)

/** Init segment bytes together with offsets of duration fields and reserved `sidx` slot. */
internal data class InitSegment(
    val bytes: ByteArray,
    val mvhdDurationOffset: Int,
    val tkhdDurationOffsets: Map<Int, Int>,
    val mdhdDurationOffsets: Map<Int, Int>,
    val mehdOffset: Int,
    val sidxSlotOffset: Int,
    val sidxSlotSize: Int,
)

/**
 * ISO/IEC 14496-12 & 14496-15 box encoder for fragmented MP4 recordings.
 *
 * Uses version-1 (64-bit) timestamps and offsets in `mvhd`, `tkhd`, `mdhd`, `mehd`, `tfdt`,
 * and `tfra` so long recordings (> 13 hours at 90 kHz, > 4 GiB) never overflow 32-bit fields.
 */
internal object Mp4BoxWriter {
    /** Seconds between 1904-01-01 and 1970-01-01 (ISO/IEC 14496-12 epoch). */
    private const val MP4_EPOCH_OFFSET_SECONDS = 2_082_844_800L

    /** Movie header timescale (microseconds); with 64-bit `mvhd`/`mehd` v1 this lasts millennia. */
    const val MOVIE_TIMESCALE = 1_000_000

    /** Size in bytes of a version-1 `mehd` box (and its placeholder `free` box). */
    const val MEHD_V1_BOX_SIZE = 20

    /** Default reserved `free` slot right after `moov` for writing global `sidx` v1 at stop (holds 5457 fragments = ~3 h at 2 s). */
    const val DEFAULT_SIDX_SLOT_SIZE = 65_536

    /** Header size of a version-1 `sidx` box before its 12-byte reference entries. */
    const val SIDX_V1_HEADER_SIZE = 40
    const val SIDX_ENTRY_SIZE = 12

    private const val SAMPLE_FLAG_SYNC = 0x0200_0000L
    private const val SAMPLE_FLAG_NON_SYNC = 0x0101_0000L
    private const val MVHD_V1_DURATION_OFFSET = 32
    private const val TKHD_V1_DURATION_OFFSET = 36
    private const val MDHD_V1_DURATION_OFFSET = 32

    private data class BuiltTrak(val bytes: ByteArray, val tkhdDurationRelativeOffset: Int, val mdhdDurationRelativeOffset: Int)

    fun currentMp4TimeSeconds(nowMillis: Long = System.currentTimeMillis()): Long =
        (nowMillis / 1000L + MP4_EPOCH_OFFSET_SECONDS).coerceAtLeast(0L)

    /** Builds `ftyp` + `moov` (empty sample tables + `mvex`) and optional reserved `free` slot for `sidx`. */
    fun buildInitSegment(
        video: Mp4VideoTrackConfig?,
        audio: Mp4AudioTrackConfig?,
        creationTimeSeconds: Long = currentMp4TimeSeconds(),
        sidxSlotSize: Int = 0,
    ): InitSegment {
        require(video != null || audio != null) { "At least one track is required" }
        require(sidxSlotSize == 0 || sidxSlotSize >= SIDX_V1_HEADER_SIZE + SIDX_ENTRY_SIZE + 8) {
            "sidxSlotSize must be 0 or at least 60 bytes"
        }
        val ftyp = buildFtyp()
        val tracks = buildList {
            if (video != null) add(video.trackId to buildVideoTrak(video, creationTimeSeconds))
            if (audio != null) add(audio.trackId to buildAudioTrak(audio, creationTimeSeconds))
        }.sortedBy { it.first }

        val nextTrackId = (tracks.maxOf { it.first } + 1).toLong()
        val mvhd = buildMvhd(creationTimeSeconds, nextTrackId)
        val (mvex, mehdRelativeOffset) = buildMvex(video, audio)

        val moovPayload = ByteWriter(256)
        val mvhdStartInMoovPayload = moovPayload.size
        moovPayload.writeBytes(mvhd)
        val tkhdDurationOffsets = LinkedHashMap<Int, Int>()
        val mdhdDurationOffsets = LinkedHashMap<Int, Int>()
        val moovPayloadBase = ftyp.size + 8
        for ((trackId, builtTrak) in tracks) {
            val trakStart = moovPayloadBase + moovPayload.size
            tkhdDurationOffsets[trackId] = trakStart + builtTrak.tkhdDurationRelativeOffset
            mdhdDurationOffsets[trackId] = trakStart + builtTrak.mdhdDurationRelativeOffset
            moovPayload.writeBytes(builtTrak.bytes)
        }
        val mvexStartInMoovPayload = moovPayload.size
        moovPayload.writeBytes(mvex)
        val moov = box("moov", moovPayload.toByteArray())

        val out = ByteWriter(ftyp.size + moov.size + sidxSlotSize + 16)
        out.writeBytes(ftyp)
        out.writeBytes(moov)
        val sidxSlotOffset = if (sidxSlotSize > 0) {
            // Keep the sidx slot 8-byte aligned so switching its 8-byte box header never straddles a sector boundary.
            val pad = (8 - (out.size % 8)) % 8
            if (pad != 0) {
                out.writeBytes(box("free") { writeZeroes(pad) })
            }
            val offset = out.size
            out.writeBytes(box("free") { writeZeroes(sidxSlotSize - 8) })
            offset
        } else {
            -1
        }
        val mvhdDurationOffset = moovPayloadBase + mvhdStartInMoovPayload + MVHD_V1_DURATION_OFFSET
        val mehdOffset = moovPayloadBase + mvexStartInMoovPayload + mehdRelativeOffset
        return InitSegment(
            bytes = out.toByteArray(),
            mvhdDurationOffset = mvhdDurationOffset,
            tkhdDurationOffsets = tkhdDurationOffsets,
            mdhdDurationOffsets = mdhdDurationOffsets,
            mehdOffset = mehdOffset,
            sidxSlotOffset = sidxSlotOffset,
            sidxSlotSize = sidxSlotSize,
        )
    }

    /**
     * Builds a two-phase write for a version-1 `sidx` box plus a trailing 8-byte `free` box header
     * inside a reserved [slotSize]-byte `free` box directly before the first `moof`.
     *
     * Phase 1 writes the `sidx` body and trailing `free` header inside the existing `free` box
     * payload (leaving the outer `[slotSize]["free"]` header intact until synced). Phase 2 switches
     * the 8-byte `[sidxSize]["sidx"]` header at [slotOffset]. Downscales `sidx.timescale` when any
     * subsegment duration exceeds uint32 so durations never wrap modulo 2^32.
     */
    fun buildStagedSidxWriteForSlot(
        slotOffset: Long,
        referenceTrackId: Int,
        timescale: Int,
        earliestPresentationTime: Long,
        entries: List<SegmentIndexEntry>,
        slotSize: Int,
    ): SidxStagedWrite? {
        if (entries.isEmpty() || slotSize < SIDX_V1_HEADER_SIZE + SIDX_ENTRY_SIZE + 8) return null
        val maxEntries = (slotSize - 8 - SIDX_V1_HEADER_SIZE) / SIDX_ENTRY_SIZE
        if (maxEntries <= 0) return null
        val coalesced = coalesceSidxEntries(entries, maxEntries)
        val sidxSize = SIDX_V1_HEADER_SIZE + coalesced.size * SIDX_ENTRY_SIZE
        val remainingFree = slotSize - sidxSize
        if (remainingFree != 0 && remainingFree < 8) return null

        val maxDur = coalesced.maxOf { it.subsegmentDuration }
        val (sidxTimescale, scaledEpt, scaledEntries) = if (maxDur > 0xFFFF_FFFFL) {
            val targetScale = chooseDownscaledTimescale(timescale.toLong(), maxDur)
            val ept = rescaleTicks(earliestPresentationTime.coerceAtLeast(0L), timescale.toLong(), targetScale)
            val scaled = coalesced.map { e ->
                SegmentIndexEntry(
                    referencedSize = e.referencedSize,
                    subsegmentDuration = rescaleTicks(e.subsegmentDuration, timescale.toLong(), targetScale).coerceIn(1L, 0xFFFF_FFFFL),
                )
            }
            Triple(targetScale, ept, scaled)
        } else {
            Triple(timescale.toLong(), earliestPresentationTime.coerceAtLeast(0L), coalesced)
        }

        val sidx = fullBox("sidx", version = 1, flags = 0) {
            writeUInt32(referenceTrackId.toLong())
            writeUInt32(sidxTimescale)
            writeUInt64(scaledEpt)
            writeUInt64(remainingFree.toLong()) // bytes from end of sidx across trailing free box to first moof
            writeUInt16(0) // reserved
            writeUInt16(scaledEntries.size)
            for (entry in scaledEntries) {
                writeUInt32(entry.referencedSize and 0x7FFF_FFFFL) // reference_type=0 (media)
                writeUInt32(entry.subsegmentDuration.coerceIn(1L, 0xFFFF_FFFFL))
                writeUInt32(0x9000_0000L) // starts_with_SAP=1, SAP_type=1, SAP_delta_time=0
            }
        }
        val headerBytes = sidx.copyOfRange(0, 8)
        val bodyBytes = if (remainingFree == 0) {
            sidx.copyOfRange(8, sidx.size)
        } else {
            val out = ByteWriter((sidx.size - 8) + 8)
            out.writeBytes(sidx.copyOfRange(8, sidx.size))
            out.writeUInt32(remainingFree.toLong())
            out.writeUtf8Bytes("free")
            out.toByteArray()
        }
        return SidxStagedWrite(
            bodyOffset = slotOffset + 8L,
            bodyBytes = bodyBytes,
            headerOffset = slotOffset,
            headerBytes = headerBytes,
        )
    }

    private fun chooseDownscaledTimescale(originalTimescale: Long, maxDurationTicks: Long): Long {
        val minDivisor = (maxDurationTicks / 0xFFFF_FFFFL) + 1L
        // Prefer an exact integer divisor of originalTimescale so rescaling is lossless.
        var divisor = minDivisor
        while (divisor <= originalTimescale) {
            if (originalTimescale % divisor == 0L) {
                val candidate = originalTimescale / divisor
                if (rescaleTicks(maxDurationTicks, originalTimescale, candidate) <= 0xFFFF_FFFFL) {
                    return candidate.coerceAtLeast(1L)
                }
            }
            divisor++
        }
        return (originalTimescale / minDivisor).coerceAtLeast(1L)
    }

    private fun rescaleTicks(ticks: Long, fromScale: Long, toScale: Long): Long {
        if (fromScale == toScale) return ticks
        val seconds = ticks / fromScale
        val rem = ticks % fromScale
        return seconds * toScale + (rem * toScale + fromScale / 2L) / fromScale
    }

    internal fun coalesceSidxEntries(entries: List<SegmentIndexEntry>, maxEntries: Int): List<SegmentIndexEntry> {
        if (entries.size <= maxEntries && entries.all { it.referencedSize <= 0x7FFF_FFFFL }) {
            return entries
        }
        val groupSize = (entries.size + maxEntries - 1) / maxEntries
        val result = ArrayList<SegmentIndexEntry>(maxEntries)
        var i = 0
        while (i < entries.size) {
            var sumSize = 0L
            var sumDur = 0L
            var count = 0
            while (i < entries.size && count < groupSize) {
                val next = entries[i]
                if (count > 0 && (sumSize + next.referencedSize > 0x7FFF_FFFFL || sumDur + next.subsegmentDuration > 0xFFFF_FFFFL)) {
                    break
                }
                sumSize += next.referencedSize
                sumDur += next.subsegmentDuration
                count++
                i++
            }
            result.add(SegmentIndexEntry(sumSize, sumDur))
        }
        return result
    }

    /** Builds a 20-byte version-1 `mehd` box to patch into [InitSegment.mehdOffset] on normal stop. */
    fun buildMehdV1(fragmentDurationUs: Long): ByteArray = fullBox("mehd", version = 1, flags = 0) {
        writeUInt64(fragmentDurationUs.coerceAtLeast(0L))
    }

    /**
     * Builds one `moof` box for [trackFragments] whose media data will immediately follow in an
     * `mdat` box. Uses `default-base-is-moof` so every `trun.data_offset` is relative to `moof`
     * start and the fragment is position-independent.
     */
    fun buildMoof(sequenceNumber: Long, trackFragments: List<TrackFragment>): ByteArray {
        require(trackFragments.isNotEmpty()) { "Fragment must contain at least one track" }
        var totalPayloadBytes = 0L
        for (tf in trackFragments) {
            totalPayloadBytes += tf.totalDataBytes
        }
        val mdatHeaderSize = if (totalPayloadBytes + 8L > 0xFFFF_FFFFL) 16 else 8

        // First pass with dummy offsets to determine exact moof byte size (data_offset is always 4 bytes).
        val placeholderMoof = encodeMoof(sequenceNumber, trackFragments, IntArray(trackFragments.size))
        val moofSize = placeholderMoof.size

        val offsets = IntArray(trackFragments.size)
        var runningOffset = moofSize + mdatHeaderSize
        for (i in trackFragments.indices) {
            offsets[i] = runningOffset
            runningOffset += trackFragments[i].totalDataBytes.toInt()
        }
        return encodeMoof(sequenceNumber, trackFragments, offsets)
    }

    /** Builds the `mdat` box header (8 bytes for < 4 GiB, 16 bytes with largesize for >= 4 GiB). */
    fun buildMdatHeader(payloadBytes: Long): ByteArray {
        val w = ByteWriter(16)
        val total = payloadBytes + 8L
        if (total <= 0xFFFF_FFFFL) {
            w.writeUInt32(total)
            w.writeUtf8Bytes("mdat")
        } else {
            w.writeUInt32(1L)
            w.writeUtf8Bytes("mdat")
            w.writeUInt64(payloadBytes + 16L)
        }
        return w.toByteArray()
    }

    /** Builds `mfra` (64-bit `tfra` v1 per track + `mfro`) appended at normal stop for instant seeking. */
    fun buildMfra(entriesByTrack: Map<Int, List<RandomAccessEntry>>): ByteArray {
        val body = ByteWriter(128)
        for ((trackId, entries) in entriesByTrack.entries.sortedBy { it.key }) {
            if (entries.isEmpty()) continue
            body.writeBytes(buildTfraV1(trackId, entries))
        }
        val payloadWithoutMfro = body.toByteArray()
        val mfraTotalSize = 8 + payloadWithoutMfro.size + 16
        val mfro = fullBox("mfro", version = 0, flags = 0) {
            writeUInt32(mfraTotalSize.toLong())
        }
        val fullPayload = ByteWriter(payloadWithoutMfro.size + mfro.size)
        fullPayload.writeBytes(payloadWithoutMfro)
        fullPayload.writeBytes(mfro)
        return box("mfra", fullPayload.toByteArray())
    }

    /**
     * Converts an Annex-B access unit to 4-byte length-prefixed AVCC/HVCC sample data, stripping
     * out-of-band parameter sets (SPS/PPS for AVC; VPS/SPS/PPS for HEVC) so `avc1`/`hvc1` samples
     * conform strictly to ISO/IEC 14496-15. Non-Annex-B inputs are returned unchanged.
     */
    fun annexBToMp4Sample(data: ByteArray, codec: Mp4VideoCodec): ByteArray {
        val nals = getNalUnits(data)
        if (nals.isEmpty()) {
            return data
        }
        val out = ByteArrayOutputStream(data.size + nals.size)
        var written = 0
        for (nal in nals) {
            val offset = nal.dataOffset()
            val length = nal.dataLength
            if (length <= 0) continue
            val isParameterSet = when (codec) {
                Mp4VideoCodec.AVC -> {
                    val type = data[offset].toInt() and 0x1F
                    type == AvcNalUnitType.SPS || type == AvcNalUnitType.PPS
                }
                Mp4VideoCodec.HEVC -> {
                    val type = (data[offset].toInt() ushr 1) and 0x3F
                    type == HevcNalUnitType.VPS || type == HevcNalUnitType.SPS || type == HevcNalUnitType.PPS
                }
            }
            if (isParameterSet) continue
            out.write(length ushr 24)
            out.write(length ushr 16)
            out.write(length ushr 8)
            out.write(length)
            out.write(data, offset, length)
            written++
        }
        if (written == 0) {
            // Fallback if an access unit somehow contained only parameter sets.
            for (nal in nals) {
                val length = nal.dataLength
                out.write(length ushr 24)
                out.write(length ushr 16)
                out.write(length ushr 8)
                out.write(length)
                out.write(data, nal.dataOffset(), length)
            }
        }
        return out.toByteArray()
    }

    /** Strips Annex-B start codes from a single or concatenated parameter-set buffer. */
    fun extractParameterSetNals(buffers: List<ByteArray>): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        for (buf in buffers) {
            val nals = getNalUnits(buf)
            if (nals.isEmpty()) {
                if (buf.isNotEmpty()) result.add(buf)
            } else {
                for (nal in nals) {
                    result.add(buf.copyOfRange(nal.dataOffset(), nal.dataOffset() + nal.dataLength))
                }
            }
        }
        return result
    }

    private fun encodeMoof(sequenceNumber: Long, trackFragments: List<TrackFragment>, dataOffsets: IntArray): ByteArray {
        val body = ByteWriter(256)
        body.writeBytes(
            fullBox("mfhd", version = 0, flags = 0) {
                writeUInt32(sequenceNumber)
            },
        )
        for (i in trackFragments.indices) {
            body.writeBytes(buildTraf(trackFragments[i], dataOffsets[i]))
        }
        return box("moof", body.toByteArray())
    }

    private fun buildTraf(tf: TrackFragment, dataOffset: Int): ByteArray {
        val body = ByteWriter(128)
        // default-base-is-moof (0x020000); for audio also set default-sample-flags (0x000020) = sync.
        val tfhdFlags = if (tf.isVideo) 0x020000 else (0x020000 or 0x000020)
        body.writeBytes(
            fullBox("tfhd", version = 0, flags = tfhdFlags) {
                writeUInt32(tf.trackId.toLong())
                if (!tf.isVideo) {
                    writeUInt32(SAMPLE_FLAG_SYNC)
                }
            },
        )
        body.writeBytes(
            fullBox("tfdt", version = 1, flags = 0) {
                writeUInt64(tf.baseMediaDecodeTime)
            },
        )
        body.writeBytes(buildTrun(tf, dataOffset))
        return box("traf", body.toByteArray())
    }

    private fun buildTrun(tf: TrackFragment, dataOffset: Int): ByteArray {
        val hasCts = tf.isVideo && tf.samples.any { it.compositionTimeOffset != 0 }
        var flags = 0x000001 or 0x000100 or 0x000200 // data-offset + sample-duration + sample-size
        if (tf.isVideo) flags = flags or 0x000400 // sample-flags
        if (hasCts) flags = flags or 0x000800 // sample-composition-time-offsets
        // Version 1 interprets sample_composition_time_offset as signed int32.
        val version = if (hasCts) 1 else 0
        return fullBox("trun", version = version, flags = flags) {
            writeUInt32(tf.samples.size.toLong())
            writeInt32(dataOffset)
            for (sample in tf.samples) {
                require(sample.duration in 0L..0xFFFF_FFFFL) {
                    "trun sample duration out of uint32 range: ${sample.duration}"
                }
                writeUInt32(sample.duration)
                writeUInt32(sample.data.size.toLong())
                if (tf.isVideo) {
                    writeUInt32(if (sample.isSync) SAMPLE_FLAG_SYNC else SAMPLE_FLAG_NON_SYNC)
                }
                if (hasCts) {
                    writeInt32(sample.compositionTimeOffset)
                }
            }
        }
    }

    private fun buildTfraV1(trackId: Int, entries: List<RandomAccessEntry>): ByteArray = fullBox("tfra", version = 1, flags = 0) {
        writeUInt32(trackId.toLong())
        // length_size_of_traf_num=0 (1 byte), trun_num=0 (1 byte), sample_num=0 (1 byte).
        writeUInt32(0L)
        writeUInt32(entries.size.toLong())
        for (entry in entries) {
            writeUInt64(entry.time)
            writeUInt64(entry.moofOffset)
            writeUInt8(entry.trafNumber)
            writeUInt8(entry.trunNumber)
            writeUInt8(entry.sampleNumber)
        }
    }

    private fun buildFtyp(): ByteArray = box("ftyp") {
        writeUtf8Bytes("isom")
        writeUInt32(0x200L)
        writeUtf8Bytes("isom")
        writeUtf8Bytes("iso2")
        writeUtf8Bytes("iso5")
        writeUtf8Bytes("iso6")
        writeUtf8Bytes("mp41")
    }

    private fun buildMvhd(creationTimeSeconds: Long, nextTrackId: Long): ByteArray = fullBox("mvhd", version = 1, flags = 0) {
        writeUInt64(creationTimeSeconds)
        writeUInt64(creationTimeSeconds)
        writeUInt32(MOVIE_TIMESCALE.toLong())
        writeUInt64(0L) // duration is carried by fragments / mehd
        writeUInt32(0x0001_0000L) // rate 1.0
        writeUInt16(0x0100) // volume 1.0
        writeZeroes(10)
        writeIdentityMatrix()
        writeZeroes(24) // pre_defined[6]
        writeUInt32(nextTrackId)
    }

    private fun buildMvex(video: Mp4VideoTrackConfig?, audio: Mp4AudioTrackConfig?): Pair<ByteArray, Int> {
        val body = ByteWriter(96)
        // Reserve a 20-byte `free` box inside `mvex` that normal stop overwrites with `mehd` v1.
        val mehdOffsetInMvex = 8 + body.size
        body.writeBytes(box("free") { writeZeroes(MEHD_V1_BOX_SIZE - 8) })
        val trackIds = buildList {
            if (video != null) add(video.trackId)
            if (audio != null) add(audio.trackId)
        }.sorted()
        for (id in trackIds) {
            body.writeBytes(
                fullBox("trex", version = 0, flags = 0) {
                    writeUInt32(id.toLong())
                    writeUInt32(1L) // default_sample_description_index
                    writeUInt32(0L) // default_sample_duration
                    writeUInt32(0L) // default_sample_size
                    writeUInt32(0L) // default_sample_flags
                },
            )
        }
        return box("mvex", body.toByteArray()) to mehdOffsetInMvex
    }

    private fun buildVideoTrak(video: Mp4VideoTrackConfig, creationTimeSeconds: Long): BuiltTrak {
        val tkhd = fullBox("tkhd", version = 1, flags = 0x000003) {
            writeUInt64(creationTimeSeconds)
            writeUInt64(creationTimeSeconds)
            writeUInt32(video.trackId.toLong())
            writeUInt32(0L) // reserved
            writeUInt64(0L) // duration
            writeZeroes(8)
            writeUInt16(0) // layer
            writeUInt16(0) // alternate_group
            writeUInt16(0) // volume (0 for video)
            writeUInt16(0) // reserved
            writeRotationMatrix(video.rotationDegrees)
            writeUInt32(video.width.toLong() shl 16)
            writeUInt32(video.height.toLong() shl 16)
        }
        val mdhd = buildMdhd(creationTimeSeconds, video.timescale)
        val hdlr = buildHdlr("vide", "VideoHandler")
        val vmhd = fullBox("vmhd", version = 0, flags = 1) {
            writeUInt16(0) // graphicsmode
            writeZeroes(6) // opcolor[3]
        }
        val sampleEntry = when (video.codec) {
            Mp4VideoCodec.AVC -> buildVisualSampleEntry("avc1", video.width, video.height, buildAvcC(video.sps, video.pps))
            Mp4VideoCodec.HEVC -> buildVisualSampleEntry("hvc1", video.width, video.height, buildHvcC(video.vps, video.sps, video.pps))
        }
        val minf = box("minf") {
            writeBytes(vmhd)
            writeBytes(buildDinf())
            writeBytes(buildEmptyStbl(sampleEntry))
        }
        val mdia = box("mdia") {
            writeBytes(mdhd)
            writeBytes(hdlr)
            writeBytes(minf)
        }
        val trak = box("trak") {
            writeBytes(tkhd)
            writeBytes(mdia)
        }
        // Inside `trak`: 8-byte header + tkhd + 8-byte mdia header + mdhd
        return BuiltTrak(
            bytes = trak,
            tkhdDurationRelativeOffset = 8 + TKHD_V1_DURATION_OFFSET,
            mdhdDurationRelativeOffset = 8 + tkhd.size + 8 + MDHD_V1_DURATION_OFFSET,
        )
    }

    private fun buildAudioTrak(audio: Mp4AudioTrackConfig, creationTimeSeconds: Long): BuiltTrak {
        val tkhd = fullBox("tkhd", version = 1, flags = 0x000003) {
            writeUInt64(creationTimeSeconds)
            writeUInt64(creationTimeSeconds)
            writeUInt32(audio.trackId.toLong())
            writeUInt32(0L)
            writeUInt64(0L)
            writeZeroes(8)
            writeUInt16(0)
            writeUInt16(1) // alternate_group
            writeUInt16(0x0100) // volume 1.0
            writeUInt16(0)
            writeIdentityMatrix()
            writeUInt32(0L)
            writeUInt32(0L)
        }
        val mdhd = buildMdhd(creationTimeSeconds, audio.sampleRate)
        val hdlr = buildHdlr("soun", "SoundHandler")
        val smhd = fullBox("smhd", version = 0, flags = 0) {
            writeUInt16(0) // balance
            writeUInt16(0) // reserved
        }
        val sampleEntry = buildMp4aSampleEntry(audio)
        val minf = box("minf") {
            writeBytes(smhd)
            writeBytes(buildDinf())
            writeBytes(buildEmptyStbl(sampleEntry))
        }
        val mdia = box("mdia") {
            writeBytes(mdhd)
            writeBytes(hdlr)
            writeBytes(minf)
        }
        val trak = box("trak") {
            writeBytes(tkhd)
            writeBytes(mdia)
        }
        return BuiltTrak(
            bytes = trak,
            tkhdDurationRelativeOffset = 8 + TKHD_V1_DURATION_OFFSET,
            mdhdDurationRelativeOffset = 8 + tkhd.size + 8 + MDHD_V1_DURATION_OFFSET,
        )
    }

    private fun buildMdhd(creationTimeSeconds: Long, timescale: Int): ByteArray = fullBox("mdhd", version = 1, flags = 0) {
        writeUInt64(creationTimeSeconds)
        writeUInt64(creationTimeSeconds)
        writeUInt32(timescale.toLong())
        writeUInt64(0L)
        writeUInt16(0x55C4) // ISO-639-2/T "und"
        writeUInt16(0)
    }

    private fun buildHdlr(handlerType: String, name: String): ByteArray = fullBox("hdlr", version = 0, flags = 0) {
        writeUInt32(0L)
        writeUtf8Bytes(handlerType)
        writeZeroes(12)
        writeUtf8Bytes(name)
        writeUInt8(0)
    }

    private fun buildDinf(): ByteArray {
        val url = fullBox("url ", version = 0, flags = 1) {}
        val dref = fullBox("dref", version = 0, flags = 0) {
            writeUInt32(1L)
            writeBytes(url)
        }
        return box("dinf", dref)
    }

    private fun buildEmptyStbl(sampleEntry: ByteArray): ByteArray = box("stbl") {
        writeBytes(
            fullBox("stsd", version = 0, flags = 0) {
                writeUInt32(1L)
                writeBytes(sampleEntry)
            },
        )
        writeBytes(fullBox("stts", version = 0, flags = 0) { writeUInt32(0L) })
        writeBytes(fullBox("stsc", version = 0, flags = 0) { writeUInt32(0L) })
        writeBytes(
            fullBox("stsz", version = 0, flags = 0) {
                writeUInt32(0L)
                writeUInt32(0L)
            },
        )
        writeBytes(fullBox("stco", version = 0, flags = 0) { writeUInt32(0L) })
    }

    private fun buildVisualSampleEntry(type: String, width: Int, height: Int, codecConfigBox: ByteArray): ByteArray = box(type) {
        writeZeroes(6)
        writeUInt16(1) // data_reference_index
        writeZeroes(16) // pre_defined + reserved
        writeUInt16(width)
        writeUInt16(height)
        writeUInt32(0x0048_0000L) // 72 dpi horizontal
        writeUInt32(0x0048_0000L) // 72 dpi vertical
        writeUInt32(0L)
        writeUInt16(1) // frame_count
        writeZeroes(32) // compressorname
        writeUInt16(0x0018) // depth = 24
        writeUInt16(0xFFFF) // pre_defined = -1
        writeBytes(codecConfigBox)
    }

    internal fun buildAvcC(spsList: List<ByteArray>, ppsList: List<ByteArray>): ByteArray {
        val firstSps = spsList.firstOrNull() ?: ByteArray(4)
        val profile = if (firstSps.size > 1) firstSps[1].toInt() and 0xFF else 0x42
        val compat = if (firstSps.size > 2) firstSps[2].toInt() and 0xFF else 0x00
        val level = if (firstSps.size > 3) firstSps[3].toInt() and 0xFF else 0x1F
        return box("avcC") {
            writeUInt8(1) // configurationVersion
            writeUInt8(profile)
            writeUInt8(compat)
            writeUInt8(level)
            writeUInt8(0xFF) // 6 reserved 1-bits + lengthSizeMinusOne=3 (4-byte NAL lengths)
            writeUInt8(0xE0 or (spsList.size and 0x1F))
            for (sps in spsList) {
                writeUInt16(sps.size)
                writeBytes(sps)
            }
            writeUInt8(ppsList.size and 0xFF)
            for (pps in ppsList) {
                writeUInt16(pps.size)
                writeBytes(pps)
            }
        }
    }

    internal fun buildHvcC(vpsList: List<ByteArray>, spsList: List<ByteArray>, ppsList: List<ByteArray>): ByteArray {
        val info = spsList.firstOrNull()?.let { parseHevcSps(it) } ?: HevcSpsInfo()
        val arrays = buildList {
            if (vpsList.isNotEmpty()) add(HevcNalUnitType.VPS to vpsList)
            if (spsList.isNotEmpty()) add(HevcNalUnitType.SPS to spsList)
            if (ppsList.isNotEmpty()) add(HevcNalUnitType.PPS to ppsList)
        }
        return box("hvcC") {
            writeUInt8(1) // configurationVersion
            writeUInt8((info.profileSpace shl 6) or (info.tierFlag shl 5) or (info.profileIdc and 0x1F))
            writeBytes(info.profileCompatibilityFlags)
            writeBytes(info.constraintIndicatorFlags)
            writeUInt8(info.levelIdc)
            writeUInt16(0xF000) // min_spatial_segmentation_idc = 0
            writeUInt8(0xFC) // parallelismType = 0
            writeUInt8(0xFC or (info.chromaFormatIdc and 0x03))
            writeUInt8(0xF8 or (info.bitDepthLumaMinus8 and 0x07))
            writeUInt8(0xF8 or (info.bitDepthChromaMinus8 and 0x07))
            writeUInt16(0) // avgFrameRate = 0 (unspecified)
            // constantFrameRate(2)=0 | numTemporalLayers(3) | temporalIdNested(1) | lengthSizeMinusOne(2)=3
            writeUInt8(((info.numTemporalLayers and 0x07) shl 3) or ((info.temporalIdNested and 0x01) shl 2) or 3)
            writeUInt8(arrays.size)
            for ((nalType, nals) in arrays) {
                writeUInt8(0x80 or (nalType and 0x3F)) // array_completeness = 1
                writeUInt16(nals.size)
                for (nal in nals) {
                    writeUInt16(nal.size)
                    writeBytes(nal)
                }
            }
        }
    }

    private fun buildMp4aSampleEntry(audio: Mp4AudioTrackConfig): ByteArray = box("mp4a") {
        writeZeroes(6)
        writeUInt16(1) // data_reference_index
        writeZeroes(8)
        writeUInt16(audio.channels)
        writeUInt16(16) // sampleSize
        writeUInt16(0) // pre_defined
        writeUInt16(0) // reserved
        writeUInt32(audio.sampleRate.toLong() shl 16)
        writeBytes(buildEsds(audio.trackId, audio.audioSpecificConfig))
    }

    private fun buildEsds(trackId: Int, audioSpecificConfig: ByteArray): ByteArray {
        val dsi = descriptor(0x05, audioSpecificConfig)
        val decConfigPayload = ByteWriter(13 + dsi.size).apply {
            writeUInt8(0x40) // MPEG-4 Audio
            writeUInt8(0x15) // streamType = audio (5 << 2 | 1)
            writeUInt24(0) // bufferSizeDB
            writeUInt32(0L) // maxBitrate
            writeUInt32(0L) // avgBitrate
            writeBytes(dsi)
        }.toByteArray()
        val decConfig = descriptor(0x04, decConfigPayload)
        val slConfig = descriptor(0x06, byteArrayOf(0x02))
        val esPayload = ByteWriter(3 + decConfig.size + slConfig.size).apply {
            writeUInt16(trackId)
            writeUInt8(0) // flags
            writeBytes(decConfig)
            writeBytes(slConfig)
        }.toByteArray()
        val esDescriptor = descriptor(0x03, esPayload)
        return fullBox("esds", version = 0, flags = 0) {
            writeBytes(esDescriptor)
        }
    }

    private fun descriptor(tag: Int, payload: ByteArray): ByteArray {
        val w = ByteWriter(payload.size + 5)
        w.writeUInt8(tag)
        var remaining = payload.size
        val sizeBytes = ByteArray(4)
        var count = 0
        do {
            sizeBytes[count++] = (remaining and 0x7F).toByte()
            remaining = remaining ushr 7
        } while (remaining > 0)
        for (i in count - 1 downTo 0) {
            val b = sizeBytes[i].toInt() and 0x7F
            w.writeUInt8(if (i > 0) (b or 0x80) else b)
        }
        w.writeBytes(payload)
        return w.toByteArray()
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val w = ByteWriter(8 + payload.size)
        w.writeUInt32((8 + payload.size).toLong())
        w.writeUtf8Bytes(type)
        w.writeBytes(payload)
        return w.toByteArray()
    }

    private inline fun box(type: String, body: ByteWriter.() -> Unit): ByteArray {
        val content = ByteWriter(64).apply(body).toByteArray()
        return box(type, content)
    }

    private inline fun fullBox(type: String, version: Int, flags: Int, body: ByteWriter.() -> Unit): ByteArray = box(type) {
        writeUInt8(version)
        writeUInt24(flags)
        body()
    }

    private fun ByteWriter.writeZeroes(count: Int) {
        repeat(count) { writeUInt8(0) }
    }

    private fun ByteWriter.writeIdentityMatrix() = writeRotationMatrix(0)

    /** Writes a 3x3 fixed-point display matrix for clockwise [degrees] (0, 90, 180, 270). */
    private fun ByteWriter.writeRotationMatrix(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        val one = 0x0001_0000
        val negOne = -0x0001_0000
        val matrix = when (normalized) {
            90 -> intArrayOf(0, one, 0, negOne, 0, 0, 0, 0, 0x4000_0000)
            180 -> intArrayOf(negOne, 0, 0, 0, negOne, 0, 0, 0, 0x4000_0000)
            270 -> intArrayOf(0, negOne, 0, one, 0, 0, 0, 0, 0x4000_0000)
            else -> intArrayOf(one, 0, 0, 0, one, 0, 0, 0, 0x4000_0000)
        }
        for (value in matrix) {
            writeInt32(value)
        }
    }

    internal data class HevcSpsInfo(
        val profileSpace: Int = 0,
        val tierFlag: Int = 0,
        val profileIdc: Int = 1,
        val profileCompatibilityFlags: ByteArray = byteArrayOf(0x60, 0, 0, 0),
        val constraintIndicatorFlags: ByteArray = ByteArray(6),
        val levelIdc: Int = 93,
        val chromaFormatIdc: Int = 1,
        val bitDepthLumaMinus8: Int = 0,
        val bitDepthChromaMinus8: Int = 0,
        val numTemporalLayers: Int = 1,
        val temporalIdNested: Int = 1,
    )

    /** Extracts `hvcC` header fields from a raw HEVC SPS NAL unit (ISO/IEC 23008-2 §7.3.2.2.1). */
    internal fun parseHevcSps(sps: ByteArray): HevcSpsInfo {
        if (sps.size < 16) return HevcSpsInfo()
        return try {
            val reader = NalUnitReader(sps, offset = 2)
            reader.skipBits(4) // sps_video_parameter_set_id
            val maxSubLayersMinus1 = reader.readBits(3)
            val temporalIdNested = if (reader.readBit()) 1 else 0
            val profileSpace = reader.readBits(2)
            val tierFlag = if (reader.readBit()) 1 else 0
            val profileIdc = reader.readBits(5)
            val compat = ByteArray(4) { reader.readBits(8).toByte() }
            val constraints = ByteArray(6) { reader.readBits(8).toByte() }
            val levelIdc = reader.readBits(8)
            val subLayerProfilePresent = BooleanArray(maxSubLayersMinus1)
            val subLayerLevelPresent = BooleanArray(maxSubLayersMinus1)
            for (i in 0 until maxSubLayersMinus1) {
                subLayerProfilePresent[i] = reader.readBit()
                subLayerLevelPresent[i] = reader.readBit()
            }
            if (maxSubLayersMinus1 > 0) {
                for (i in maxSubLayersMinus1 until 8) {
                    reader.skipBits(2)
                }
            }
            for (i in 0 until maxSubLayersMinus1) {
                if (subLayerProfilePresent[i]) reader.skipBits(88)
                if (subLayerLevelPresent[i]) reader.skipBits(8)
            }
            readUnsignedExpGolomb(reader) // sps_seq_parameter_set_id
            val chromaFormatIdc = readUnsignedExpGolomb(reader)
            if (chromaFormatIdc == 3) {
                reader.skipBits(1) // separate_colour_plane_flag
            }
            readUnsignedExpGolomb(reader) // pic_width_in_luma_samples
            readUnsignedExpGolomb(reader) // pic_height_in_luma_samples
            if (reader.readBit()) {
                repeat(4) { readUnsignedExpGolomb(reader) } // conformance window offsets
            }
            val bitDepthLumaMinus8 = readUnsignedExpGolomb(reader)
            val bitDepthChromaMinus8 = readUnsignedExpGolomb(reader)
            HevcSpsInfo(
                profileSpace = profileSpace,
                tierFlag = tierFlag,
                profileIdc = profileIdc,
                profileCompatibilityFlags = compat,
                constraintIndicatorFlags = constraints,
                levelIdc = levelIdc,
                chromaFormatIdc = chromaFormatIdc,
                bitDepthLumaMinus8 = bitDepthLumaMinus8,
                bitDepthChromaMinus8 = bitDepthChromaMinus8,
                numTemporalLayers = maxSubLayersMinus1 + 1,
                temporalIdNested = temporalIdNested,
            )
        } catch (e: MuxException) {
            HevcSpsInfo()
        }
    }

    private fun readUnsignedExpGolomb(reader: NalUnitReader): Int {
        var leadingZeroBits = 0
        while (!reader.readBit()) {
            leadingZeroBits++
            if (leadingZeroBits > 30) throw MuxException("Exp-Golomb overflow")
        }
        var value = 0
        repeat(leadingZeroBits) {
            value = (value shl 1) or (if (reader.readBit()) 1 else 0)
        }
        return (1 shl leadingZeroBits) - 1 + value
    }
}
