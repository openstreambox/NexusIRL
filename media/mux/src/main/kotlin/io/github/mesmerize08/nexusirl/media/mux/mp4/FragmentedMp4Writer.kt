package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * Streaming fragmented MP4 (ISO/IEC 14496-12) writer designed for crash-safe recording.
 *
 * Writes `ftyp` + `moov` followed by self-contained `moof` + `mdat` fragments roughly every
 * [targetFragmentDurationUs] (2 s by default), starting each video fragment on a keyframe.
 * Supports H.264, HEVC, AAC, reordered B-frames (reconstructing strictly monotonic DTS and
 * composition offsets), rotation matrices, 64-bit timestamps/offsets, video-only/audio-only
 * recordings, and delayed track starts.
 *
 * On normal [stop], flushes any remaining samples, appends a 64-bit `mfra` random-access index,
 * and (when the output channel is seekable) writes the total duration into the reserved `mehd`
 * box inside `mvex`. On a write error (e.g. disk full), truncates any half-written fragment back
 * to the end of the last complete fragment so everything written so far stays playable.
 */
class FragmentedMp4Writer(
    private val channel: WritableByteChannel,
    private val targetFragmentDurationUs: Long = DEFAULT_FRAGMENT_DURATION_US,
    private val syncOnFlush: Boolean = true,
    private val creationTimeSeconds: Long = Mp4BoxWriter.currentMp4TimeSeconds(),
    /** Optional hook notified with the init segment and each complete fragment (foundation for replay). */
    private val onSegmentWritten: ((isInit: Boolean, bytes: ByteArray) -> Unit)? = null,
) {
    private data class QueuedSample(val data: ByteArray, val presentationUs: Long, val isKeyFrame: Boolean)

    private var videoTrack: Mp4VideoTrackConfig? = null
    private var audioTrack: Mp4AudioTrackConfig? = null
    private var nextTrackId = 1

    private var started = false
    private var stopped = false
    private var writeFailed = false
    private var initWritten = false
    private var initLayout: InitSegment? = null

    private var sequenceNumber = 0L
    private var bytesWritten = 0L
    private var lastGoodFileLength = 0L

    /** Number of complete `moof`+`mdat` fragments flushed cleanly to the channel. */
    var flushedFragments: Int = 0
        private set

    /** True once at least one complete fragment (with init segment) is safely on disk. */
    val hasPlayableOutput: Boolean
        get() = flushedFragments > 0

    // Timeline state established when the first fragment is flushed.
    private var originUs: Long = Long.MIN_VALUE
    private var videoHasEmitted = false
    private var videoReorderDelayTicks: Long = 0L
    private var videoNextDtsTicks: Long = 0L
    private var videoLastDurationTicks: Long = 0L
    private var audioHasEmitted = false
    private var audioNextDtsTicks: Long = 0L
    private var audioLastDurationTicks: Long = 0L

    private val pendingVideo = ArrayList<QueuedSample>()
    private val pendingAudio = ArrayList<QueuedSample>()

    private val randomAccess = LinkedHashMap<Int, ArrayList<RandomAccessEntry>>()
    private val sidxEntries = ArrayList<SegmentIndexEntry>()
    private var sidxEarliestPtsTicks: Long = -1L

    /**
     * Cut on a keyframe once a fragment reaches 75% of the target duration (1.5 s for a 2 s target)
     * so 2 s keyframe intervals that land slightly early (e.g. 1.95 s) never double to 4 s.
     */
    private val minKeyframeCutUs: Long = (targetFragmentDurationUs * 3L) / 4L

    fun addVideoTrack(
        codec: Mp4VideoCodec,
        width: Int,
        height: Int,
        sps: List<ByteArray>,
        pps: List<ByteArray>,
        vps: List<ByteArray> = emptyList(),
        rotationDegrees: Int = 0,
    ): Int {
        check(!started) { "Cannot add tracks after start()" }
        check(videoTrack == null) { "Video track already added" }
        val trackId = nextTrackId++
        videoTrack = Mp4VideoTrackConfig(
            trackId = trackId,
            codec = codec,
            width = width,
            height = height,
            rotationDegrees = rotationDegrees,
            sps = sps,
            pps = pps,
            vps = vps,
        )
        randomAccess[trackId] = ArrayList()
        return trackId
    }

    fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray): Int {
        check(!started) { "Cannot add tracks after start()" }
        check(audioTrack == null) { "Audio track already added" }
        val trackId = nextTrackId++
        audioTrack = Mp4AudioTrackConfig(
            trackId = trackId,
            sampleRate = sampleRate,
            channels = channels,
            audioSpecificConfig = audioSpecificConfig.copyOf(),
        )
        randomAccess[trackId] = ArrayList()
        return trackId
    }

    /** Updates rotation degrees on the video track before [start] (matches MediaMuxer.setOrientationHint). */
    fun setOrientationHint(degrees: Int) {
        check(!started) { "Cannot set orientation after start()" }
        val normalized = ((degrees % 360) + 360) % 360
        require(normalized == 0 || normalized == 90 || normalized == 180 || normalized == 270) {
            "Rotation must be 0, 90, 180, or 270 degrees, got $degrees"
        }
        videoTrack = videoTrack?.copy(rotationDegrees = normalized)
    }

    fun start() {
        check(!started) { "Already started" }
        check(videoTrack != null || audioTrack != null) { "Add at least one track before start()" }
        started = true
    }

    @Throws(IOException::class)
    fun writeSample(trackId: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
        check(started && !stopped) { "Writer is not running" }
        when (trackId) {
            videoTrack?.trackId -> writeVideoSample(data, presentationUs, isKeyFrame)
            audioTrack?.trackId -> writeAudioSample(data, presentationUs)
            else -> throw IllegalArgumentException("Unknown track id $trackId")
        }
    }

    @Throws(IOException::class)
    private fun writeVideoSample(data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
        val track = videoTrack ?: return
        val payload = Mp4BoxWriter.annexBToMp4Sample(data, track.codec)

        if (pendingVideo.isEmpty()) {
            // If audio-only samples already accumulated before the first video keyframe, flush the
            // audio strictly before this keyframe so this video fragment starts cleanly on the keyframe.
            if (isKeyFrame && pendingAudio.isNotEmpty()) {
                val firstAudioUs = pendingAudio[0].presentationUs
                if (presentationUs - firstAudioUs >= 100_000L) {
                    flushAudioBefore(presentationUs)
                }
            }
        } else if (isKeyFrame) {
            val fragmentStartUs = pendingVideo.minOf { it.presentationUs }
            if (presentationUs - fragmentStartUs >= minKeyframeCutUs) {
                flushFragment(nextVideoKeyFrameUs = presentationUs)
            }
        }

        pendingVideo.add(QueuedSample(payload, presentationUs, isKeyFrame))
    }

    @Throws(IOException::class)
    private fun writeAudioSample(data: ByteArray, presentationUs: Long) {
        pendingAudio.add(QueuedSample(data.copyOf(), presentationUs, isKeyFrame = true))
        // When no video samples are buffered (audio-only recording, or audio-only start before video
        // arrives), cut fragments on audio duration so nothing buffers unboundedly and audio is crash-safe.
        if (pendingVideo.isEmpty() && pendingAudio.size >= 2) {
            val spanUs = presentationUs - pendingAudio[0].presentationUs
            if (spanUs >= targetFragmentDurationUs) {
                val splitUs = presentationUs
                val nextAudio = pendingAudio.removeAt(pendingAudio.lastIndex)
                flushAudioBefore(splitUs, knownNextAudioUs = nextAudio.presentationUs)
                pendingAudio.add(nextAudio)
            }
        }
    }

    /**
     * Flushes buffered samples, appends the 64-bit `mfra` seek index, and patches `mehd` duration.
     */
    @Throws(IOException::class)
    fun stop() {
        if (!started || stopped) return
        stopped = true
        if (writeFailed) {
            if (flushedFragments > 0) {
                patchMehdDurationBestEffort()
                return
            }
            throw IOException("Recording failed before any fragment was written")
        }
        if (pendingVideo.isNotEmpty() || pendingAudio.isNotEmpty()) {
            flushFragment(nextVideoKeyFrameUs = null)
        }
        if (flushedFragments > 0) {
            appendMfraAndPatchDuration()
        }
    }

    /** Flushes any buffered audio with timestamp < [cutoffUs] as an audio-only fragment. */
    @Throws(IOException::class)
    private fun flushAudioBefore(cutoffUs: Long, knownNextAudioUs: Long? = null) {
        val splitIndex = pendingAudio.indexOfFirst { it.presentationUs >= cutoffUs }
        val toFlush: List<QueuedSample>
        val nextAudioUs: Long?
        if (splitIndex == -1) {
            toFlush = ArrayList(pendingAudio)
            pendingAudio.clear()
            nextAudioUs = knownNextAudioUs
        } else if (splitIndex == 0) {
            return
        } else {
            toFlush = ArrayList(pendingAudio.subList(0, splitIndex))
            pendingAudio.subList(0, splitIndex).clear()
            nextAudioUs = pendingAudio.firstOrNull()?.presentationUs ?: knownNextAudioUs
        }
        if (toFlush.isEmpty()) return
        emitFragment(emptyList(), nextVideoKeyFrameUs = null, audioSamples = toFlush, nextAudioUs = nextAudioUs)
    }

    /**
     * Flushes the current buffered fragment. When [nextVideoKeyFrameUs] is non-null, audio samples
     * at or after that keyframe stay queued for the next fragment so audio and video cut cleanly
     * together at the same point in time.
     */
    @Throws(IOException::class)
    private fun flushFragment(nextVideoKeyFrameUs: Long?) {
        val videoToFlush = ArrayList(pendingVideo)
        pendingVideo.clear()

        val audioToFlush: List<QueuedSample>
        val nextAudioUs: Long?
        if (nextVideoKeyFrameUs != null && pendingAudio.isNotEmpty()) {
            val splitIndex = pendingAudio.indexOfFirst { it.presentationUs >= nextVideoKeyFrameUs }
            if (splitIndex == -1) {
                audioToFlush = ArrayList(pendingAudio)
                pendingAudio.clear()
                nextAudioUs = null
            } else {
                audioToFlush = ArrayList(pendingAudio.subList(0, splitIndex))
                pendingAudio.subList(0, splitIndex).clear()
                nextAudioUs = pendingAudio.firstOrNull()?.presentationUs
            }
        } else {
            audioToFlush = ArrayList(pendingAudio)
            pendingAudio.clear()
            nextAudioUs = null
        }

        if (videoToFlush.isEmpty() && audioToFlush.isEmpty()) return
        emitFragment(videoToFlush, nextVideoKeyFrameUs, audioToFlush, nextAudioUs)
    }

    @Throws(IOException::class)
    private fun emitFragment(
        videoSamples: List<QueuedSample>,
        nextVideoKeyFrameUs: Long?,
        audioSamples: List<QueuedSample>,
        nextAudioUs: Long?,
    ) {
        ensureOriginInitialized(videoSamples, audioSamples)

        val trackFragments = ArrayList<TrackFragment>(2)
        val pendingAccessEntries = ArrayList<Pair<Int, RandomAccessEntry>>(2)

        val videoCfg = videoTrack
        if (videoCfg != null && videoSamples.isNotEmpty()) {
            val built = buildVideoTrackFragment(videoCfg, videoSamples, nextVideoKeyFrameUs)
            trackFragments.add(built.fragment)
            if (built.firstSyncIndex >= 0) {
                pendingAccessEntries.add(
                    videoCfg.trackId to RandomAccessEntry(
                        time = built.firstSyncPtsTicks,
                        moofOffset = 0L, // filled with actual moofOffset below
                        trafNumber = trackFragments.size,
                        sampleNumber = built.firstSyncIndex + 1,
                    ),
                )
            }
        }

        val audioCfg = audioTrack
        if (audioCfg != null && audioSamples.isNotEmpty()) {
            val built = buildAudioTrackFragment(audioCfg, audioSamples, nextAudioUs)
            trackFragments.add(built)
            pendingAccessEntries.add(
                audioCfg.trackId to RandomAccessEntry(
                    time = built.baseMediaDecodeTime,
                    moofOffset = 0L,
                    trafNumber = trackFragments.size,
                    sampleNumber = 1,
                ),
            )
        }

        if (trackFragments.isEmpty()) return

        val initBytesToWrite: ByteArray? = if (!initWritten) {
            val slotSize = if (channel is SeekableByteChannel) Mp4BoxWriter.DEFAULT_SIDX_SLOT_SIZE else 0
            val init = Mp4BoxWriter.buildInitSegment(videoTrack, audioTrack, creationTimeSeconds, sidxSlotSize = slotSize)
            initLayout = init
            init.bytes
        } else {
            null
        }

        val seq = sequenceNumber + 1L
        val moof = Mp4BoxWriter.buildMoof(seq, trackFragments)
        var mdatPayloadBytes = 0L
        for (tf in trackFragments) {
            mdatPayloadBytes += tf.totalDataBytes
        }
        val mdatHeader = Mp4BoxWriter.buildMdatHeader(mdatPayloadBytes)

        val moofOffset = bytesWritten + (initBytesToWrite?.size ?: 0)
        try {
            if (initBytesToWrite != null) {
                writeAll(initBytesToWrite)
            }
            writeAll(moof)
            writeAll(mdatHeader)
            for (tf in trackFragments) {
                for (sample in tf.samples) {
                    writeAll(sample.data)
                }
            }
            if (syncOnFlush) {
                forceChannel()
            }
        } catch (e: IOException) {
            writeFailed = true
            rollbackToLastGoodLength()
            throw e
        }

        if (initBytesToWrite != null) {
            initWritten = true
            onSegmentWritten?.invoke(true, initBytesToWrite)
        }
        sequenceNumber = seq
        lastGoodFileLength = bytesWritten
        flushedFragments++
        for ((trackId, entry) in pendingAccessEntries) {
            randomAccess[trackId]?.add(entry.copy(moofOffset = moofOffset))
        }
        val fragmentTotalBytes = moof.size.toLong() + mdatHeader.size.toLong() + mdatPayloadBytes
        recordSidxFragment(trackFragments, fragmentTotalBytes)
        if (onSegmentWritten != null) {
            val fragmentBytes = ByteArray(moof.size + mdatHeader.size + mdatPayloadBytes.toInt())
            var pos = 0
            moof.copyInto(fragmentBytes, pos)
            pos += moof.size
            mdatHeader.copyInto(fragmentBytes, pos)
            pos += mdatHeader.size
            for (tf in trackFragments) {
                for (sample in tf.samples) {
                    sample.data.copyInto(fragmentBytes, pos)
                    pos += sample.data.size
                }
            }
            onSegmentWritten.invoke(false, fragmentBytes)
        }
    }

    private fun ensureOriginInitialized(videoSamples: List<QueuedSample>, audioSamples: List<QueuedSample>) {
        if (originUs != Long.MIN_VALUE) return

        val videoCfg = videoTrack
        var videoMinStartUs = Long.MAX_VALUE
        if (videoCfg != null && videoSamples.isNotEmpty()) {
            val firstVideoUs = videoSamples.minOf { it.presentationUs }
            // Compute B-frame reorder delay in ticks so DTS <= PTS on every frame in fragment 1
            // while keeping baseMediaDecodeTime >= 0 and preserving exact A/V alignment.
            val rawPtsTicks = LongArray(videoSamples.size) {
                usToTicks(videoSamples[it].presentationUs - firstVideoUs, videoCfg.timescale.toLong())
            }
            val sortedPtsTicks = rawPtsTicks.copyOf().also { it.sort() }
            var maxDelayTicks = 0L
            for (i in rawPtsTicks.indices) {
                val delay = sortedPtsTicks[i] - rawPtsTicks[i]
                if (delay > maxDelayTicks) maxDelayTicks = delay
            }
            videoReorderDelayTicks = maxDelayTicks
            val delayUs = (maxDelayTicks * 1_000_000L + videoCfg.timescale / 2) / videoCfg.timescale
            videoMinStartUs = firstVideoUs - delayUs
        }

        val audioMinStartUs = audioSamples.firstOrNull()?.presentationUs ?: Long.MAX_VALUE
        originUs = minOf(videoMinStartUs, audioMinStartUs)
    }

    private data class BuiltVideoFragment(val fragment: TrackFragment, val firstSyncIndex: Int, val firstSyncPtsTicks: Long)

    private fun buildVideoTrackFragment(cfg: Mp4VideoTrackConfig, samples: List<QueuedSample>, nextKeyFrameUs: Long?): BuiltVideoFragment {
        val timescale = cfg.timescale.toLong()
        val ptsTicks = LongArray(samples.size) { i ->
            usToTicks(samples[i].presentationUs - originUs, timescale)
        }
        val sortedPts = ptsTicks.copyOf().also { it.sort() }

        if (!videoHasEmitted && videoReorderDelayTicks == 0L) {
            var maxDelay = 0L
            for (i in ptsTicks.indices) {
                val delay = sortedPts[i] - ptsTicks[i]
                if (delay > maxDelay) maxDelay = delay
            }
            // Clamp by sortedPts[0] so baseMediaDecodeTime stays >= 0 even when video starts after audio.
            videoReorderDelayTicks = minOf(maxDelay, sortedPts[0].coerceAtLeast(0L))
        }

        // Assign strictly monotonic DTS from sorted PTS shifted by the track's reorder delay.
        val dtsTicks = LongArray(samples.size)
        for (i in samples.indices) {
            val targetDts = sortedPts[i] - videoReorderDelayTicks
            dtsTicks[i] = when {
                i == 0 && !videoHasEmitted -> targetDts.coerceAtLeast(0L)
                i == 0 -> maxOf(videoNextDtsTicks, targetDts)
                else -> maxOf(dtsTicks[i - 1] + 1L, targetDts)
            }
        }

        val baseDts = dtsTicks[0]
        val defaultDuration = inferVideoFallbackDuration(dtsTicks, timescale)
        val nextFragmentDts = if (nextKeyFrameUs != null) {
            usToTicks(nextKeyFrameUs - originUs, timescale) - videoReorderDelayTicks
        } else {
            null
        }

        val outSamples = ArrayList<FragmentSample>(samples.size)
        var firstSyncIndex = -1
        var firstSyncPts = baseDts
        for (i in samples.indices) {
            val duration = when {
                i + 1 < samples.size -> (dtsTicks[i + 1] - dtsTicks[i]).coerceAtLeast(1L)
                nextFragmentDts != null && nextFragmentDts > dtsTicks[i] -> nextFragmentDts - dtsTicks[i]
                else -> defaultDuration
            }
            val ctsOffset = (ptsTicks[i] - dtsTicks[i]).toInt()
            val sample = samples[i]
            if (firstSyncIndex < 0 && sample.isKeyFrame) {
                firstSyncIndex = i
                firstSyncPts = ptsTicks[i]
            }
            outSamples.add(FragmentSample(sample.data, duration, sample.isKeyFrame, ctsOffset))
            videoLastDurationTicks = duration
        }

        val totalDuration = outSamples.sumOf { it.duration }
        videoNextDtsTicks = baseDts + totalDuration
        videoHasEmitted = true

        return BuiltVideoFragment(
            fragment = TrackFragment(cfg.trackId, baseDts, isVideo = true, samples = outSamples),
            firstSyncIndex = firstSyncIndex,
            firstSyncPtsTicks = firstSyncPts,
        )
    }

    private fun inferVideoFallbackDuration(dtsTicks: LongArray, timescale: Long): Long {
        if (dtsTicks.size >= 2) {
            val span = dtsTicks[dtsTicks.lastIndex] - dtsTicks[0]
            val avg = span / (dtsTicks.size - 1)
            if (avg > 0L) return avg
        }
        if (videoLastDurationTicks > 0L) return videoLastDurationTicks
        return timescale / 30L // 33.3 ms fallback for a single-frame recording
    }

    private fun buildAudioTrackFragment(cfg: Mp4AudioTrackConfig, samples: List<QueuedSample>, nextAudioUs: Long?): TrackFragment {
        val timescale = cfg.sampleRate.toLong()
        val dtsTicks = LongArray(samples.size)
        for (i in samples.indices) {
            val targetTick = usToTicks(samples[i].presentationUs - originUs, timescale).coerceAtLeast(0L)
            dtsTicks[i] = when {
                i == 0 && !audioHasEmitted -> targetTick
                i == 0 -> maxOf(audioNextDtsTicks, targetTick)
                else -> maxOf(dtsTicks[i - 1] + 1L, targetTick)
            }
        }
        val baseDts = dtsTicks[0]
        val defaultDuration = inferAudioFallbackDuration(dtsTicks)
        val nextTick = nextAudioUs?.let { usToTicks(it - originUs, timescale) }

        val outSamples = ArrayList<FragmentSample>(samples.size)
        for (i in samples.indices) {
            val duration = when {
                i + 1 < samples.size -> (dtsTicks[i + 1] - dtsTicks[i]).coerceAtLeast(1L)
                nextTick != null && nextTick > dtsTicks[i] -> nextTick - dtsTicks[i]
                else -> defaultDuration
            }
            outSamples.add(FragmentSample(samples[i].data, duration, isSync = true))
            audioLastDurationTicks = duration
        }

        val totalDuration = outSamples.sumOf { it.duration }
        audioNextDtsTicks = baseDts + totalDuration
        audioHasEmitted = true

        return TrackFragment(cfg.trackId, baseDts, isVideo = false, samples = outSamples)
    }

    private fun inferAudioFallbackDuration(dtsTicks: LongArray): Long {
        if (dtsTicks.size >= 2) {
            val span = dtsTicks[dtsTicks.lastIndex] - dtsTicks[0]
            val avg = span / (dtsTicks.size - 1)
            if (avg > 0L) return avg
        }
        if (audioLastDurationTicks > 0L) return audioLastDurationTicks
        return DEFAULT_AAC_FRAME_SAMPLES
    }

    private fun appendMfraAndPatchDuration() {
        val mfra = Mp4BoxWriter.buildMfra(randomAccess)
        try {
            writeAll(mfra)
            if (syncOnFlush) {
                forceChannel()
            }
            lastGoodFileLength = bytesWritten
        } catch (e: IOException) {
            writeFailed = true
            rollbackToLastGoodLength()
            throw e
        }
        patchMehdDurationBestEffort()
    }

    private fun patchMehdDurationBestEffort() {
        // Best-effort in-place patch of mvhd/tkhd/mdhd/mehd durations inside already-allocated moov bytes.
        // Android MediaExtractor and MediaStore read mdhd/mvhd duration; ffprobe reads mehd/fragments.
        val seekable = channel as? SeekableByteChannel ?: return
        val layout = initLayout ?: return
        val videoDurationTicks = if (videoHasEmitted) videoNextDtsTicks else 0L
        val audioDurationTicks = if (audioHasEmitted) audioNextDtsTicks else 0L
        val videoDurationUs = videoTrack?.let { cfg ->
            if (videoHasEmitted) ticksToUs(videoDurationTicks, cfg.timescale.toLong()) else 0L
        } ?: 0L
        val audioDurationUs = audioTrack?.let { cfg ->
            if (audioHasEmitted) ticksToUs(audioDurationTicks, cfg.sampleRate.toLong()) else 0L
        } ?: 0L
        val totalDurationUs = maxOf(videoDurationUs, audioDurationUs)
        if (totalDurationUs <= 0L) return
        try {
            val savedPos = seekable.position()
            writeAt(seekable, layout.mvhdDurationOffset.toLong(), encodeUInt64(totalDurationUs))
            videoTrack?.let { cfg ->
                if (videoDurationTicks > 0L) {
                    layout.tkhdDurationOffsets[cfg.trackId]?.let { off ->
                        writeAt(seekable, off.toLong(), encodeUInt64(videoDurationUs))
                    }
                    layout.mdhdDurationOffsets[cfg.trackId]?.let { off ->
                        writeAt(seekable, off.toLong(), encodeUInt64(videoDurationTicks))
                    }
                }
            }
            audioTrack?.let { cfg ->
                if (audioDurationTicks > 0L) {
                    layout.tkhdDurationOffsets[cfg.trackId]?.let { off ->
                        writeAt(seekable, off.toLong(), encodeUInt64(audioDurationUs))
                    }
                    layout.mdhdDurationOffsets[cfg.trackId]?.let { off ->
                        writeAt(seekable, off.toLong(), encodeUInt64(audioDurationTicks))
                    }
                }
            }
            writeAt(seekable, layout.mehdOffset.toLong(), Mp4BoxWriter.buildMehdV1(totalDurationUs))
            writeSidxBestEffort(seekable, layout)
            seekable.position(savedPos)
            if (syncOnFlush) {
                forceChannel()
            }
        } catch (e: IOException) {
            // Optional metadata patch failed; the fragments and mfra are already complete on disk.
        }
    }

    private fun recordSidxFragment(trackFragments: List<TrackFragment>, fragmentTotalBytes: Long) {
        val refVideo = videoTrack
        val refAudio = audioTrack
        val refTimescale = refVideo?.timescale ?: refAudio?.sampleRate ?: return
        val refTrackId = refVideo?.trackId ?: refAudio?.trackId ?: return
        val refFragment = trackFragments.firstOrNull { it.trackId == refTrackId }
        val durationTicks = if (refFragment != null) {
            if (sidxEarliestPtsTicks < 0L) {
                val firstCts = refFragment.samples.firstOrNull()?.compositionTimeOffset ?: 0
                sidxEarliestPtsTicks = (refFragment.baseMediaDecodeTime + firstCts).coerceAtLeast(0L)
            }
            refFragment.samples.sumOf { it.duration }
        } else {
            // Audio-only leading fragment in a video+audio recording: convert audio duration to video timescale.
            val other = trackFragments.firstOrNull() ?: return
            val otherScale = refAudio?.sampleRate?.toLong() ?: return
            val otherDur = other.samples.sumOf { it.duration }
            val otherUs = ticksToUs(otherDur, otherScale)
            if (sidxEarliestPtsTicks < 0L) {
                sidxEarliestPtsTicks = usToTicks(ticksToUs(other.baseMediaDecodeTime, otherScale), refTimescale.toLong())
            }
            usToTicks(otherUs, refTimescale.toLong())
        }
        sidxEntries.add(SegmentIndexEntry(fragmentTotalBytes, durationTicks.coerceAtLeast(1L)))
    }

    private fun writeSidxBestEffort(seekable: SeekableByteChannel, layout: InitSegment) {
        if (layout.sidxSlotOffset < 0 || layout.sidxSlotSize <= 0 || sidxEntries.isEmpty()) return
        val refTrackId = videoTrack?.trackId ?: audioTrack?.trackId ?: return
        val refTimescale = videoTrack?.timescale ?: audioTrack?.sampleRate ?: return
        val patch = Mp4BoxWriter.buildSidxPatchForSlot(
            referenceTrackId = refTrackId,
            timescale = refTimescale,
            earliestPresentationTime = sidxEarliestPtsTicks.coerceAtLeast(0L),
            entries = sidxEntries,
            slotSize = layout.sidxSlotSize,
        ) ?: return
        writeAt(seekable, layout.sidxSlotOffset.toLong(), patch)
    }

    private fun writeAt(seekable: SeekableByteChannel, offset: Long, bytes: ByteArray) {
        seekable.position(offset)
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            seekable.write(buf)
        }
    }

    private fun encodeUInt64(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    @Throws(IOException::class)
    private fun writeAll(bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            val n = channel.write(buf)
            if (n <= 0) {
                throw IOException("Zero-byte write to MP4 output channel")
            }
            bytesWritten += n
        }
    }

    @Throws(IOException::class)
    private fun forceChannel() {
        // Sync both data and inode size/metadata so power loss preserves every flushed fragment.
        (channel as? FileChannel)?.force(true)
    }

    private fun rollbackToLastGoodLength() {
        val seekable = channel as? SeekableByteChannel ?: return
        try {
            seekable.truncate(lastGoodFileLength)
            seekable.position(lastGoodFileLength)
            bytesWritten = lastGoodFileLength
        } catch (e: IOException) {
            // Best-effort rollback; FragmentedMp4TailRepair also handles trailing partial boxes.
        }
    }

    companion object {
        const val DEFAULT_FRAGMENT_DURATION_US = 2_000_000L
        private const val DEFAULT_AAC_FRAME_SAMPLES = 1024L

        /** Strips Annex-B start codes from parameter-set buffers (`csd-0`, `csd-1`). */
        fun extractParameterSetNals(buffers: List<ByteArray>): List<ByteArray> = Mp4BoxWriter.extractParameterSetNals(buffers)

        /** Overflow-safe rounded conversion from microseconds to track timescale ticks. */
        internal fun usToTicks(deltaUs: Long, timescale: Long): Long {
            val seconds = deltaUs / 1_000_000L
            val remUs = deltaUs % 1_000_000L
            val remTicks = if (remUs >= 0L) {
                (remUs * timescale + 500_000L) / 1_000_000L
            } else {
                (remUs * timescale - 500_000L) / 1_000_000L
            }
            return seconds * timescale + remTicks
        }

        /** Overflow-safe rounded conversion from track timescale ticks to microseconds. */
        internal fun ticksToUs(ticks: Long, timescale: Long): Long {
            val seconds = ticks / timescale
            val remTicks = ticks % timescale
            return seconds * 1_000_000L + (remTicks * 1_000_000L + timescale / 2L) / timescale
        }
    }
}
