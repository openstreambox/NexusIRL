package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Inspects and repairs fragmented-MP4 files (`ftyp`, `moov`, complete `(moof, mdat)` pairs, and
 * optional `mfra`) that may have been truncated mid-write by a crash or full disk, and computes
 * crash-safe in-place `moov` duration and staged `sidx` patches.
 *
 * Only an incomplete trailing box/fragment is ever truncated; a malformed header in the interior
 * leaves the file untouched and is reported via [InspectResult.Malformed].
 */
object FragmentedMp4TailRepair {
    /** Bytes to write at `offset`, in place or right at the end of the file; sync before next patch if [syncAfter]. */
    data class Patch(val offset: Long, val bytes: ByteArray, val syncAfter: Boolean = false)

    /** Result of inspecting a fragmented MP4 file's top-level box structure. */
    sealed class InspectResult {
        /** Ends cleanly on a complete box boundary with at least one complete fragment. */
        data class Complete(val validLength: Long) : InspectResult()

        /** Contains at least one complete fragment followed by a truncated trailing box/fragment. */
        data class TruncatedTail(val validLength: Long) : InspectResult()

        /** Encountered a malformed box header; callers must leave the file unchanged. */
        data class Malformed(val offset: Long, val reason: String) : InspectResult()

        /** Contains no complete fragments yet (empty, init-only, or truncated inside fragment 1). */
        data object NoCompleteFragment : InspectResult()
    }

    private val KNOWN_TOP_LEVEL_TYPES = setOf(
        "ftyp", "moov", "free", "skip", "sidx", "moof", "mdat", "mfra", "styp", "wide", "meta", "uuid", "udta", "pdin",
    )

    private val ZERO_SIZE_FORBIDDEN_TYPES = setOf("ftyp", "moov", "moof", "sidx", "mfra", "free", "skip")

    private const val SAMPLE_IS_NON_SYNC = 0x0001_0000L
    private const val MIN_SIDX_SLOT_SIZE = (Mp4BoxWriter.SIDX_V1_HEADER_SIZE + Mp4BoxWriter.SIDX_ENTRY_SIZE + 8).toLong()

    fun inspect(channel: SeekableByteChannel): InspectResult {
        val fileSize = channel.size()
        if (fileSize < 16L) return InspectResult.NoCompleteFragment

        val header = ByteBuffer.allocate(16)
        var offset = 0L
        var sawFtyp = false
        var sawMoov = false
        var pendingMoof = false
        var expectedMdatPayload: Long? = null
        var completeFragments = 0
        var lastCompleteEnd = 0L

        while (offset < fileSize) {
            if (fileSize - offset < 8L) {
                return if (completeFragments > 0) InspectResult.TruncatedTail(lastCompleteEnd) else InspectResult.NoCompleteFragment
            }
            when (val parsed = readBoxHeaderStrict(channel, header, offset, fileSize)) {
                is HeaderRead.Malformed -> return InspectResult.Malformed(offset, parsed.reason)
                is HeaderRead.Truncated -> {
                    return if (completeFragments > 0) InspectResult.TruncatedTail(lastCompleteEnd) else InspectResult.NoCompleteFragment
                }
                is HeaderRead.Valid -> {
                    val box = parsed.header
                    if (box.type == "mdat" && pendingMoof) {
                        // The moof lists every sample's size. If the mdat claims another total, its header is
                        // wrong, and whatever it seems to cut off or swallow may be good footage.
                        val expected = expectedMdatPayload
                        val claimed = box.size - box.headerSize
                        if (expected != null && claimed != expected) {
                            return InspectResult.Malformed(offset, "mdat holds $claimed bytes but its moof lists $expected")
                        }
                    }
                    if (box.size > fileSize - offset) {
                        if (box.type !in KNOWN_TOP_LEVEL_TYPES) {
                            return InspectResult.Malformed(offset, "Unknown top-level box '${box.type}' exceeds file size")
                        }
                        if (box.type == "moof" && !isCutOffMoof(channel, header, offset + box.headerSize, fileSize)) {
                            return InspectResult.Malformed(offset, "moof at $offset runs past its own content")
                        }
                        return if (completeFragments > 0) {
                            InspectResult.TruncatedTail(lastCompleteEnd)
                        } else {
                            InspectResult.NoCompleteFragment
                        }
                    }
                    val boxEnd = offset + box.size
                    when (box.type) {
                        "ftyp" -> sawFtyp = true
                        "moov" -> sawMoov = true
                        "moof" -> {
                            pendingMoof = true
                            expectedMdatPayload = sumSampleSizes(channel, header, offset + box.headerSize, boxEnd)
                        }
                        "mdat" -> {
                            if (pendingMoof && sawFtyp && sawMoov) {
                                pendingMoof = false
                                completeFragments++
                                lastCompleteEnd = boxEnd
                            }
                        }
                        "mfra" -> {
                            if (completeFragments > 0 && !pendingMoof) {
                                lastCompleteEnd = boxEnd
                            }
                        }
                        else -> {
                            if (completeFragments > 0 && !pendingMoof) {
                                lastCompleteEnd = boxEnd
                            }
                        }
                    }
                    offset = boxEnd
                }
            }
        }

        if (completeFragments == 0) return InspectResult.NoCompleteFragment
        return if (pendingMoof || lastCompleteEnd < fileSize) {
            InspectResult.TruncatedTail(lastCompleteEnd)
        } else {
            InspectResult.Complete(lastCompleteEnd)
        }
    }

    /**
     * True if a `moof` that runs past the end of the file really was cut off there: up to that point
     * it holds nothing but its own child boxes. Meeting its `mdat` first means its size is wrong.
     */
    private fun isCutOffMoof(channel: SeekableByteChannel, header: ByteBuffer, payloadStart: Long, fileSize: Long): Boolean {
        var pos = payloadStart
        while (pos < fileSize) {
            val child = when (val read = readBoxHeaderStrict(channel, header, pos, fileSize)) {
                is HeaderRead.Truncated -> return true
                is HeaderRead.Malformed -> return false
                is HeaderRead.Valid -> read.header
            }
            if (child.type != (if (pos == payloadStart) "mfhd" else "traf")) return false
            pos += child.size
        }
        return true
    }

    /** Adds up the sample sizes of a complete `moof`, or null if any run does not list them. */
    private fun sumSampleSizes(channel: SeekableByteChannel, header: ByteBuffer, start: Long, end: Long): Long? {
        var total = 0L
        var sawRun = false
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: return null
            if (box.size > end - pos) return null
            when (box.type) {
                "traf" -> total += sumSampleSizes(channel, header, pos + box.headerSize, pos + box.size) ?: return null
                "trun" -> total += readTrun(channel, pos + box.headerSize, pos + box.size)?.sizeSum ?: return null
                else -> {
                    pos += box.size
                    continue
                }
            }
            sawRun = true
            pos += box.size
        }
        return if (sawRun) total else null
    }

    fun findLastCompleteLength(channel: SeekableByteChannel): Long? = when (val result = inspect(channel)) {
        is InspectResult.Complete -> result.validLength
        is InspectResult.TruncatedTail -> result.validLength
        is InspectResult.Malformed, InspectResult.NoCompleteFragment -> null
    }

    /** Truncates a trailing incomplete fragment in place; returns true only if the file was shortened. */
    fun trimTrailingIncompleteFragment(channel: SeekableByteChannel): Boolean {
        val result = inspect(channel) as? InspectResult.TruncatedTail ?: return false
        if (result.validLength < channel.size()) {
            channel.truncate(result.validLength)
            return true
        }
        return false
    }

    /**
     * Scans complete `moof` boxes up to [validLength] and returns in-place patches for version-1
     * `mvhd`, `tkhd`, `mdhd`, the reserved `free`/`mehd` slot inside `mvex`, and a two-phase
     * crash-safe `sidx` index in the reserved slot (unless its index was already switched on).
     *
     * Presentation timestamps and durations include `trun` composition-time offsets.
     */
    fun computeDurationPatches(channel: SeekableByteChannel, validLength: Long = channel.size()): List<Patch> {
        if (validLength < 16L) return emptyList()
        val header = ByteBuffer.allocate(16)
        var offset = 0L
        var moovRange: LongRange? = null
        var slotStart = -1L
        var slotSize = 0L
        var sawMoof = false
        var typeAfterLastFragment: String? = null
        var lastType: String? = null
        val completeMoofs = ArrayList<Triple<Long, Long, Long>>() // (payloadStart, moofEnd, fragmentTotalBytes)
        var pendingMoofStart = -1L
        var pendingMoofPayloadStart = -1L
        var pendingMoofEnd = -1L

        while (offset + 8L <= validLength) {
            val box = readBoxHeader(channel, header, offset, validLength) ?: break
            if (box.size > validLength - offset) break
            val boxEnd = offset + box.size
            when (box.type) {
                "moov" -> moovRange = (offset + box.headerSize) until boxEnd
                "moof" -> {
                    sawMoof = true
                    pendingMoofStart = offset
                    pendingMoofPayloadStart = offset + box.headerSize
                    pendingMoofEnd = boxEnd
                }
                "mdat" -> {
                    if (pendingMoofStart >= 0L) {
                        val totalBytes = boxEnd - pendingMoofStart
                        completeMoofs.add(Triple(pendingMoofPayloadStart, pendingMoofEnd, totalBytes))
                        pendingMoofStart = -1L
                    }
                }
            }
            if (!sawMoof) {
                // The slot is the box directly before the first moof. Its type may be half switched to `sidx`.
                val usable = moovRange != null && box.size >= MIN_SIDX_SLOT_SIZE && box.size <= Int.MAX_VALUE.toLong()
                slotStart = if (usable && FragmentIndex.isUnfinishedSlotType(box.type)) offset else -1L
                slotSize = box.size
            }
            if (box.type == "mdat") typeAfterLastFragment = null else typeAfterLastFragment = typeAfterLastFragment ?: box.type
            lastType = box.type
            offset = boxEnd
        }

        val moov = moovRange ?: return emptyList()
        if (completeMoofs.isEmpty()) return emptyList()

        // Parse moov layout (mvhd v1, each trak's tkhd v1 / mdhd v1 timescale, and mvex free/mehd).
        var mvhdTimescale = 0L
        var mvhdDurationOffset = -1L
        var mehdOffset = -1L
        val trackTimescales = LinkedHashMap<Int, Long>()
        val tkhdDurationOffsets = LinkedHashMap<Int, Long>()
        val mdhdDurationOffsets = LinkedHashMap<Int, Long>()

        var pos = moov.first
        val moovEnd = moov.last + 1
        while (pos + 8L <= moovEnd) {
            val box = readBoxHeader(channel, header, pos, moovEnd) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            when (box.type) {
                "mvhd" -> {
                    val data = readBytes(channel, payloadStart, (boxEnd - payloadStart).toInt().coerceAtMost(40))
                    if (data.size >= 32 && data[0].toInt() == 1) {
                        mvhdTimescale = readUInt32(data, 20)
                        mvhdDurationOffset = payloadStart + 24L
                    }
                }
                "trak" -> parseTrak(channel, header, payloadStart, boxEnd, trackTimescales, tkhdDurationOffsets, mdhdDurationOffsets)
                "mvex" -> mehdOffset = findMehdSlot(channel, header, payloadStart, boxEnd)
            }
            pos = boxEnd
        }

        if (mvhdTimescale <= 0L || mvhdDurationOffset < 0L || trackTimescales.isEmpty()) return emptyList()

        // Compute presentation end tick per track and per-fragment timing across complete moofs.
        val trackEndTicks = LinkedHashMap<Int, Long>()
        val refTrackId = trackTimescales.keys.first()
        val refTimescale = trackTimescales[refTrackId] ?: return emptyList()
        val fragments = ArrayList<IndexedFragment>(completeMoofs.size)

        for ((moofPayloadStart, moofEnd, fragmentTotalBytes) in completeMoofs) {
            val fragTimings = LinkedHashMap<Int, FragmentTrackTiming>()
            scanMoofTrackDurations(channel, header, moofPayloadStart, moofEnd, trackEndTicks, fragTimings)
            val refTiming = fragTimings[refTrackId]
            val other = fragTimings.entries.firstOrNull()
            val otherScale = other?.let { trackTimescales[it.key] } ?: refTimescale
            fragments.add(
                IndexedFragment(
                    byteCount = fragmentTotalBytes,
                    startPtsTicks = refTiming?.startPtsTicks
                        ?: rescaleTicks(other?.value?.startPtsTicks ?: 0L, otherScale, refTimescale),
                    endPtsTicks = refTiming?.endPtsTicks ?: rescaleTicks(other?.value?.endPtsTicks ?: 0L, otherScale, refTimescale),
                    hasReferenceTrack = refTiming != null,
                    startsWithSyncSample = refTiming?.startsWithSyncSample == true,
                ),
            )
        }
        if (trackEndTicks.isEmpty()) return emptyList()

        var maxMovieDuration = 0L
        val patches = ArrayList<Patch>()
        for ((trackId, endTicks) in trackEndTicks) {
            val timescale = trackTimescales[trackId] ?: continue
            if (timescale <= 0L || endTicks <= 0L) continue
            val movieTicks = rescaleTicks(endTicks, timescale, mvhdTimescale)
            if (movieTicks > maxMovieDuration) maxMovieDuration = movieTicks
            tkhdDurationOffsets[trackId]?.let { off -> patches.add(Patch(off, encodeUInt64(movieTicks))) }
            mdhdDurationOffsets[trackId]?.let { off -> patches.add(Patch(off, encodeUInt64(endTicks))) }
        }
        if (maxMovieDuration <= 0L) return emptyList()
        patches.add(Patch(mvhdDurationOffset, encodeUInt64(maxMovieDuration)))
        if (mehdOffset >= 0L) {
            patches.add(Patch(mehdOffset, Mp4BoxWriter.buildMehdV1(maxMovieDuration)))
        }

        val index = if (slotStart >= 0L) FragmentIndex.build(fragments) else null
        if (index != null) {
            Mp4BoxWriter.buildStagedSidxWriteForSlot(
                slotOffset = slotStart,
                referenceTrackId = refTrackId,
                timescale = refTimescale.toInt(),
                earliestPresentationTime = index.earliestPtsTicks,
                entries = index.entries,
                slotSize = slotSize.toInt(),
            )?.let { staged ->
                if (typeAfterLastFragment != "free" && lastType != "free") {
                    patches.add(Patch(validLength, Mp4BoxWriter.buildIndexEndMarker()))
                }
                patches.add(Patch(staged.bodyOffset, staged.bodyBytes, syncAfter = true))
                patches.add(Patch(staged.typeOffset, staged.typeBytes, syncAfter = true))
            }
        }
        return patches
    }

    private data class FragmentTrackTiming(val startPtsTicks: Long, val endPtsTicks: Long, val startsWithSyncSample: Boolean)

    private data class TrunSummary(
        val decodeDurationSum: Long,
        val minPtsOffset: Long,
        val maxEndPtsOffset: Long,
        /** Null when the run leaves sample sizes to defaults this scanner does not resolve. */
        val sizeSum: Long?,
        /** Flags of the first sample, or null when the run leaves them to `tfhd`/`trex`. */
        val firstSampleFlags: Long?,
        val hasSamples: Boolean,
    )

    private fun parseTrak(
        channel: SeekableByteChannel,
        header: ByteBuffer,
        start: Long,
        end: Long,
        trackTimescales: MutableMap<Int, Long>,
        tkhdDurationOffsets: MutableMap<Int, Long>,
        mdhdDurationOffsets: MutableMap<Int, Long>,
    ) {
        var trackId = -1
        var tkhdDurOff = -1L
        var mdhdTimescale = -1L
        var mdhdDurOff = -1L
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            when (box.type) {
                "tkhd" -> {
                    val data = readBytes(channel, payloadStart, (boxEnd - payloadStart).toInt().coerceAtMost(40))
                    if (data.size >= 36 && data[0].toInt() == 1) {
                        trackId = readUInt32(data, 20).toInt()
                        tkhdDurOff = payloadStart + 28L
                    }
                }
                "mdia" -> {
                    var mPos = payloadStart
                    while (mPos + 8L <= boxEnd) {
                        val mBox = readBoxHeader(channel, header, mPos, boxEnd) ?: break
                        val mPayload = mPos + mBox.headerSize
                        val mEnd = mPos + mBox.size
                        if (mBox.type == "mdhd") {
                            val data = readBytes(channel, mPayload, (mEnd - mPayload).toInt().coerceAtMost(40))
                            if (data.size >= 32 && data[0].toInt() == 1) {
                                mdhdTimescale = readUInt32(data, 20)
                                mdhdDurOff = mPayload + 24L
                            }
                        }
                        mPos = mEnd
                    }
                }
            }
            pos = boxEnd
        }
        if (trackId > 0 && mdhdTimescale > 0L) {
            trackTimescales[trackId] = mdhdTimescale
            if (tkhdDurOff >= 0L) tkhdDurationOffsets[trackId] = tkhdDurOff
            if (mdhdDurOff >= 0L) mdhdDurationOffsets[trackId] = mdhdDurOff
        }
    }

    private fun findMehdSlot(channel: SeekableByteChannel, header: ByteBuffer, start: Long, end: Long): Long {
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            if ((box.type == "free" || box.type == "mehd") && box.size == Mp4BoxWriter.MEHD_V1_BOX_SIZE.toLong()) {
                return pos
            }
            pos += box.size
        }
        return -1L
    }

    private fun scanMoofTrackDurations(
        channel: SeekableByteChannel,
        header: ByteBuffer,
        start: Long,
        end: Long,
        trackEndTicks: MutableMap<Int, Long>,
        fragTimings: MutableMap<Int, FragmentTrackTiming>,
    ) {
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            if (box.type == "traf") {
                scanTraf(channel, header, payloadStart, boxEnd, trackEndTicks, fragTimings)
            }
            pos = boxEnd
        }
    }

    private fun scanTraf(
        channel: SeekableByteChannel,
        header: ByteBuffer,
        start: Long,
        end: Long,
        trackEndTicks: MutableMap<Int, Long>,
        fragTimings: MutableMap<Int, FragmentTrackTiming>,
    ) {
        var trackId = -1
        var baseDecodeTime = 0L
        var decodeCursor = 0L
        var minPts = Long.MAX_VALUE
        var maxEndPts = 0L
        var sawSamples = false
        var defaultSampleFlags = 0L
        var firstSampleFlags: Long? = null
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            val len = (boxEnd - payloadStart).toInt()
            when (box.type) {
                "tfhd" -> {
                    val data = readBytes(channel, payloadStart, len.coerceAtMost(32))
                    if (data.size >= 8) {
                        trackId = readUInt32(data, 4).toInt()
                        defaultSampleFlags = readTfhdDefaultSampleFlags(data) ?: 0L
                    }
                }
                "tfdt" -> {
                    val data = readBytes(channel, payloadStart, len.coerceAtMost(16))
                    if (data.size >= 12 && data[0].toInt() == 1) {
                        baseDecodeTime = readUInt64(data, 4)
                    } else if (data.size >= 8 && data[0].toInt() == 0) {
                        baseDecodeTime = readUInt32(data, 4)
                    }
                }
                "trun" -> {
                    val trun = readTrun(channel, payloadStart, boxEnd)
                    if (trun != null && trun.hasSamples) {
                        if (!sawSamples) firstSampleFlags = trun.firstSampleFlags
                        sawSamples = true
                        val runMinPts = baseDecodeTime + decodeCursor + trun.minPtsOffset
                        val runMaxEndPts = baseDecodeTime + decodeCursor + trun.maxEndPtsOffset
                        if (runMinPts < minPts) minPts = runMinPts
                        if (runMaxEndPts > maxEndPts) maxEndPts = runMaxEndPts
                        decodeCursor += trun.decodeDurationSum
                    }
                }
            }
            pos = boxEnd
        }
        if (trackId > 0) {
            val startPts = if (sawSamples) minPts.coerceAtLeast(0L) else baseDecodeTime
            val endPts = maxOf(baseDecodeTime + decodeCursor, maxEndPts)
            val isSync = ((firstSampleFlags ?: defaultSampleFlags) and SAMPLE_IS_NON_SYNC) == 0L
            fragTimings[trackId] = FragmentTrackTiming(startPts, endPts, startsWithSyncSample = sawSamples && isSync)
            val prev = trackEndTicks[trackId] ?: 0L
            if (endPts > prev) trackEndTicks[trackId] = endPts
        }
    }

    private fun readTfhdDefaultSampleFlags(data: ByteArray): Long? {
        val flags = readUInt32(data, 0).toInt() and 0xFFFFFF
        if (flags and 0x000020 == 0) return null
        var idx = 8
        if (flags and 0x000001 != 0) idx += 8 // base_data_offset
        if (flags and 0x000002 != 0) idx += 4 // sample_description_index
        if (flags and 0x000008 != 0) idx += 4 // default_sample_duration
        if (flags and 0x000010 != 0) idx += 4 // default_sample_size
        return if (idx + 4 <= data.size) readUInt32(data, idx) else null
    }

    private fun readTrun(channel: SeekableByteChannel, payloadStart: Long, boxEnd: Long): TrunSummary? {
        val len = boxEnd - payloadStart
        if (len !in 8L..1_048_576L) return null
        return summarizeTrun(readBytes(channel, payloadStart, len.toInt()))
    }

    private fun summarizeTrun(data: ByteArray): TrunSummary {
        val empty = TrunSummary(0L, 0L, 0L, sizeSum = null, firstSampleFlags = null, hasSamples = false)
        if (data.size < 8) return empty
        val version = data[0].toInt() and 0xFF
        val flags = ((data[1].toInt() and 0xFF) shl 16) or ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val count = readUInt32(data, 4).toInt()
        var idx = 8
        if (flags and 0x000001 != 0) idx += 4 // data_offset
        var firstSampleFlags: Long? = null
        if (flags and 0x000004 != 0) {
            if (idx + 4 <= data.size) firstSampleFlags = readUInt32(data, idx)
            idx += 4
        }
        val hasDuration = flags and 0x000100 != 0
        val hasSize = flags and 0x000200 != 0
        val hasFlags = flags and 0x000400 != 0
        val hasCts = flags and 0x000800 != 0
        val stride = (if (hasDuration) 4 else 0) + (if (hasSize) 4 else 0) + (if (hasFlags) 4 else 0) + (if (hasCts) 4 else 0)
        if (count <= 0 || stride == 0) return empty

        var dtsCursor = 0L
        var minPts = Long.MAX_VALUE
        var maxEndPts = Long.MIN_VALUE
        var samplesRead = 0
        var sizeSum = 0L
        for (i in 0 until count) {
            if (idx + stride > data.size) break
            var cursor = idx
            val dur = if (hasDuration) {
                val d = readUInt32(data, cursor)
                cursor += 4
                d
            } else {
                0L
            }
            if (hasSize) {
                sizeSum += readUInt32(data, cursor)
                cursor += 4
            }
            if (hasFlags) {
                if (i == 0 && firstSampleFlags == null) firstSampleFlags = readUInt32(data, cursor)
                cursor += 4
            }
            val cts = if (hasCts) {
                if (version == 1) readInt32(data, cursor).toLong() else readUInt32(data, cursor)
            } else {
                0L
            }
            val pts = dtsCursor + cts
            if (pts < minPts) minPts = pts
            val endPts = pts + dur
            if (endPts > maxEndPts) maxEndPts = endPts
            dtsCursor += dur
            samplesRead++
            idx += stride
        }
        if (samplesRead == 0) return empty
        return TrunSummary(
            decodeDurationSum = dtsCursor,
            minPtsOffset = minPts,
            maxEndPtsOffset = maxEndPts,
            sizeSum = if (hasSize && samplesRead == count) sizeSum else null,
            firstSampleFlags = firstSampleFlags,
            hasSamples = true,
        )
    }

    private data class BoxHeader(val type: String, val size: Long, val headerSize: Long)

    private sealed class HeaderRead {
        data class Valid(val header: BoxHeader) : HeaderRead()
        data object Truncated : HeaderRead()
        data class Malformed(val reason: String) : HeaderRead()
    }

    private fun readBoxHeaderStrict(channel: SeekableByteChannel, header: ByteBuffer, offset: Long, limit: Long): HeaderRead {
        if (offset + 8L > limit) return HeaderRead.Truncated
        (header as Buffer).clear()
        (header as Buffer).limit(8)
        channel.position(offset)
        if (readFully(channel, header) < 8) return HeaderRead.Truncated
        (header as Buffer).flip()
        val size32 = header.int.toLong() and 0xFFFF_FFFFL
        val typeBytes = byteArrayOf(header.get(), header.get(), header.get(), header.get())
        for (b in typeBytes) {
            val v = b.toInt() and 0xFF
            if (v !in 0x20..0x7E) {
                return HeaderRead.Malformed("Non-printable box type byte 0x${v.toString(16)} at $offset")
            }
        }
        val type = String(typeBytes, Charsets.US_ASCII)
        return when (size32) {
            0L -> {
                if (type in ZERO_SIZE_FORBIDDEN_TYPES) {
                    HeaderRead.Malformed("Zero-sized '$type' box at $offset")
                } else {
                    HeaderRead.Valid(BoxHeader(type, limit - offset, 8L))
                }
            }
            1L -> {
                if (offset + 16L > limit) return HeaderRead.Truncated
                (header as Buffer).clear()
                (header as Buffer).limit(8)
                if (readFully(channel, header) < 8) return HeaderRead.Truncated
                (header as Buffer).flip()
                val size64 = header.long
                if (size64 < 16L) {
                    HeaderRead.Malformed("Invalid 64-bit box size $size64 for '$type' at $offset")
                } else {
                    HeaderRead.Valid(BoxHeader(type, size64, 16L))
                }
            }
            else -> {
                if (size32 < 8L) {
                    HeaderRead.Malformed("Invalid 32-bit box size $size32 for '$type' at $offset")
                } else {
                    HeaderRead.Valid(BoxHeader(type, size32, 8L))
                }
            }
        }
    }

    private fun readBoxHeader(channel: SeekableByteChannel, header: ByteBuffer, offset: Long, limit: Long): BoxHeader? =
        (readBoxHeaderStrict(channel, header, offset, limit) as? HeaderRead.Valid)?.header

    private fun readBytes(channel: SeekableByteChannel, offset: Long, count: Int): ByteArray {
        val bytes = ByteArray(count)
        val buf = ByteBuffer.wrap(bytes)
        channel.position(offset)
        val read = readFully(channel, buf)
        return if (read == count) bytes else bytes.copyOf(read)
    }

    private fun readFully(channel: SeekableByteChannel, buffer: ByteBuffer): Int {
        var total = 0
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer)
            if (read <= 0) break
            total += read
        }
        return total
    }

    private fun readInt32(data: ByteArray, offset: Int): Int = ((data[offset].toInt() and 0xFF) shl 24) or
        ((data[offset + 1].toInt() and 0xFF) shl 16) or
        ((data[offset + 2].toInt() and 0xFF) shl 8) or
        (data[offset + 3].toInt() and 0xFF)

    private fun readUInt32(data: ByteArray, offset: Int): Long = readInt32(data, offset).toLong() and 0xFFFF_FFFFL

    private fun readUInt64(data: ByteArray, offset: Int): Long = (readUInt32(data, offset) shl 32) or readUInt32(data, offset + 4)

    private fun encodeUInt64(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    private fun rescaleTicks(ticks: Long, fromScale: Long, toScale: Long): Long {
        if (fromScale == toScale) return ticks
        val seconds = ticks / fromScale
        val rem = ticks % fromScale
        return seconds * toScale + (rem * toScale + fromScale / 2L) / fromScale
    }
}
