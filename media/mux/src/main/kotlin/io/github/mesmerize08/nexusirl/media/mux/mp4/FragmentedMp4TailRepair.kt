package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel

/**
 * Finds the end of the last complete fragmented-MP4 unit (`ftyp`, `moov`, complete `(moof, mdat)`
 * pairs, and optional `mfra`) in a file that may have been truncated mid-write by a crash or full
 * disk, and computes in-place `moov` duration patches so Android's MediaStore / MediaExtractor
 * report the recovered duration immediately.
 */
object FragmentedMp4TailRepair {
    /** One in-place byte patch (`offset` in the file -> replacement bytes). */
    data class Patch(val offset: Long, val bytes: ByteArray)

    fun findLastCompleteLength(channel: SeekableByteChannel): Long? {
        val fileSize = channel.size()
        if (fileSize < 16L) return null

        val header = ByteBuffer.allocate(16)
        var offset = 0L
        var sawFtyp = false
        var sawMoov = false
        var pendingMoof = false
        var completeFragments = 0
        var lastCompleteEnd = 0L

        while (offset + 8L <= fileSize) {
            val box = readBoxHeader(channel, header, offset, fileSize) ?: break
            if (box.size > fileSize - offset) {
                // This box was truncated mid-write.
                break
            }
            val boxEnd = offset + box.size
            when (box.type) {
                "ftyp" -> sawFtyp = true
                "moov" -> sawMoov = true
                "moof" -> pendingMoof = true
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

        return if (completeFragments > 0) lastCompleteEnd else null
    }

    /** Truncates a trailing incomplete fragment in place; returns true if the file was shortened. */
    fun trimTrailingIncompleteFragment(channel: SeekableByteChannel): Boolean {
        val currentSize = channel.size()
        val validLength = findLastCompleteLength(channel) ?: return false
        if (validLength < currentSize) {
            channel.truncate(validLength)
            return true
        }
        return false
    }

    /**
     * Scans complete `moof` boxes up to [validLength] and returns in-place patches for version-1
     * `mvhd`, `tkhd`, `mdhd`, and the reserved `free`/`mehd` slot inside `mvex`. Returns empty
     * when the file is not a recognizable version-1 fragmented MP4 or has no complete fragments.
     */
    fun computeDurationPatches(channel: SeekableByteChannel, validLength: Long = channel.size()): List<Patch> {
        if (validLength < 16L) return emptyList()
        val header = ByteBuffer.allocate(16)
        var offset = 0L
        var moovRange: LongRange? = null
        var sidxSlotOffset = -1L
        var sidxSlotSize = 0
        var firstMoofOffset = -1L
        val completeMoofs = ArrayList<Triple<Long, Long, Long>>() // (payloadStart, moofEnd, fragmentTotalBytes)
        var pendingMoofStart = -1L
        var pendingMoofPayloadStart = -1L
        var pendingMoofEnd = -1L

        while (offset + 8L <= validLength) {
            val box = readBoxHeader(channel, header, offset, validLength) ?: break
            if (box.size > validLength - offset) break
            when (box.type) {
                "moov" -> moovRange = (offset + box.headerSize) until (offset + box.size)
                "free" -> {
                    if (moovRange != null &&
                        firstMoofOffset < 0L &&
                        sidxSlotOffset < 0L &&
                        box.size >= (Mp4BoxWriter.SIDX_V1_HEADER_SIZE + Mp4BoxWriter.SIDX_ENTRY_SIZE + 8).toLong() &&
                        box.size <= Int.MAX_VALUE.toLong()
                    ) {
                        sidxSlotOffset = offset
                        sidxSlotSize = box.size.toInt()
                    }
                }
                "moof" -> {
                    if (firstMoofOffset < 0L) firstMoofOffset = offset
                    pendingMoofStart = offset
                    pendingMoofPayloadStart = offset + box.headerSize
                    pendingMoofEnd = offset + box.size
                }
                "mdat" -> {
                    if (pendingMoofStart >= 0L) {
                        val totalBytes = (offset + box.size) - pendingMoofStart
                        completeMoofs.add(Triple(pendingMoofPayloadStart, pendingMoofEnd, totalBytes))
                        pendingMoofStart = -1L
                    }
                }
            }
            offset += box.size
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

        // Compute end tick per track and per-fragment sidx entries across complete moofs.
        val trackEndTicks = LinkedHashMap<Int, Long>()
        val refTrackId = trackTimescales.keys.first()
        val refTimescale = trackTimescales[refTrackId] ?: return emptyList()
        val sidxEntries = ArrayList<SegmentIndexEntry>(completeMoofs.size)
        var earliestPtsTicks = -1L

        for ((moofPayloadStart, moofEnd, fragmentTotalBytes) in completeMoofs) {
            val fragDurations = LinkedHashMap<Int, Pair<Long, Long>>() // trackId -> (baseDecodeTime, durationSum)
            scanMoofTrackDurations(channel, header, moofPayloadStart, moofEnd, trackEndTicks, fragDurations)
            val refEntry = fragDurations[refTrackId]
            val segDur = if (refEntry != null) {
                if (earliestPtsTicks < 0L) earliestPtsTicks = refEntry.first
                refEntry.second
            } else {
                val otherEntry = fragDurations.entries.firstOrNull()
                if (otherEntry != null) {
                    val otherScale = trackTimescales[otherEntry.key] ?: refTimescale
                    if (earliestPtsTicks < 0L) earliestPtsTicks = rescaleTicks(otherEntry.value.first, otherScale, refTimescale)
                    rescaleTicks(otherEntry.value.second, otherScale, refTimescale)
                } else {
                    1L
                }
            }
            sidxEntries.add(SegmentIndexEntry(fragmentTotalBytes, segDur.coerceAtLeast(1L)))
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
        if (sidxSlotOffset >= 0L && sidxSlotOffset + sidxSlotSize == firstMoofOffset && sidxEntries.isNotEmpty()) {
            Mp4BoxWriter.buildSidxPatchForSlot(
                referenceTrackId = refTrackId,
                timescale = refTimescale.toInt(),
                earliestPresentationTime = earliestPtsTicks.coerceAtLeast(0L),
                entries = sidxEntries,
                slotSize = sidxSlotSize,
            )?.let { sidxPatch ->
                patches.add(Patch(sidxSlotOffset, sidxPatch))
            }
        }
        return patches
    }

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
        fragDurations: MutableMap<Int, Pair<Long, Long>>,
    ) {
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            if (box.type == "traf") {
                scanTraf(channel, header, payloadStart, boxEnd, trackEndTicks, fragDurations)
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
        fragDurations: MutableMap<Int, Pair<Long, Long>>,
    ) {
        var trackId = -1
        var baseDecodeTime = 0L
        var durationSum = 0L
        var pos = start
        while (pos + 8L <= end) {
            val box = readBoxHeader(channel, header, pos, end) ?: break
            val payloadStart = pos + box.headerSize
            val boxEnd = pos + box.size
            val len = (boxEnd - payloadStart).toInt()
            when (box.type) {
                "tfhd" -> {
                    val data = readBytes(channel, payloadStart, len.coerceAtMost(12))
                    if (data.size >= 8) {
                        trackId = readUInt32(data, 4).toInt()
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
                    if (len in 8..1_048_576) {
                        val data = readBytes(channel, payloadStart, len)
                        durationSum += sumTrunDurations(data)
                    }
                }
            }
            pos = boxEnd
        }
        if (trackId > 0) {
            fragDurations[trackId] = baseDecodeTime to durationSum
            val endTick = baseDecodeTime + durationSum
            val prev = trackEndTicks[trackId] ?: 0L
            if (endTick > prev) trackEndTicks[trackId] = endTick
        }
    }

    private fun sumTrunDurations(data: ByteArray): Long {
        if (data.size < 8) return 0L
        val flags = ((data[1].toInt() and 0xFF) shl 16) or ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val count = readUInt32(data, 4).toInt()
        var idx = 8
        if (flags and 0x000001 != 0) idx += 4 // data_offset
        if (flags and 0x000004 != 0) idx += 4 // first_sample_flags
        val hasDuration = flags and 0x000100 != 0
        val hasSize = flags and 0x000200 != 0
        val hasFlags = flags and 0x000400 != 0
        val hasCts = flags and 0x000800 != 0
        val stride = (if (hasDuration) 4 else 0) + (if (hasSize) 4 else 0) + (if (hasFlags) 4 else 0) + (if (hasCts) 4 else 0)
        if (!hasDuration || stride == 0) return 0L
        var sum = 0L
        for (i in 0 until count) {
            if (idx + stride > data.size) break
            sum += readUInt32(data, idx)
            idx += stride
        }
        return sum
    }

    private data class BoxHeader(val type: String, val size: Long, val headerSize: Long)

    private fun readBoxHeader(channel: SeekableByteChannel, header: ByteBuffer, offset: Long, limit: Long): BoxHeader? {
        if (offset + 8L > limit) return null
        (header as Buffer).clear()
        (header as Buffer).limit(8)
        channel.position(offset)
        if (readFully(channel, header) < 8) return null
        (header as Buffer).flip()
        val size32 = header.int.toLong() and 0xFFFF_FFFFL
        val type = String(byteArrayOf(header.get(), header.get(), header.get(), header.get()), Charsets.US_ASCII)
        return when (size32) {
            0L -> BoxHeader(type, limit - offset, 8L)
            1L -> {
                if (offset + 16L > limit) return null
                (header as Buffer).clear()
                (header as Buffer).limit(8)
                if (readFully(channel, header) < 8) return null
                (header as Buffer).flip()
                val size64 = header.long
                if (size64 < 16L) return null
                BoxHeader(type, size64, 16L)
            }
            else -> if (size32 < 8L) null else BoxHeader(type, size32, 8L)
        }
    }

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

    private fun readUInt32(data: ByteArray, offset: Int): Long = ((data[offset].toLong() and 0xFF) shl 24) or
        ((data[offset + 1].toLong() and 0xFF) shl 16) or
        ((data[offset + 2].toLong() and 0xFF) shl 8) or
        (data[offset + 3].toLong() and 0xFF)

    private fun readUInt64(data: ByteArray, offset: Int): Long = (readUInt32(data, offset) shl 32) or readUInt32(data, offset + 4)

    private fun encodeUInt64(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    private fun rescaleTicks(ticks: Long, fromScale: Long, toScale: Long): Long {
        val seconds = ticks / fromScale
        val rem = ticks % fromScale
        return seconds * toScale + (rem * toScale + fromScale / 2L) / fromScale
    }
}
