package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.channels.WritableByteChannel

/** Thrown when buffered samples reach the duration or byte cap; everything buffered so far is already written. */
class FragmentBufferLimitException(message: String) : IOException(message)

/** What one flush put on disk, so a recorder can log how far the file is behind the camera. */
data class FragmentWritten(val number: Int, val lastPresentationUs: Long, val bytes: Long, val writeNanos: Long)

/**
 * Streaming fragmented MP4 (ISO/IEC 14496-12) writer designed for crash-safe recording.
 *
 * Writes `ftyp` + `moov` followed by self-contained `moof` + `mdat` fragments roughly every
 * [targetFragmentDurationUs] (1 s by default), whether or not a keyframe is there: a crash loses
 * what is not written yet, and keyframes can be several seconds apart. A keyframe always starts a
 * new fragment unless the current one began with a keyframe moments ago, and the seek index lists
 * only fragments that start with a keyframe.
 *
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
    /** Hard cap on how much media can buffer in one fragment (time). */
    private val maxPendingFragmentDurationUs: Long = DEFAULT_MAX_PENDING_FRAGMENT_DURATION_US,
    /** Hard cap on how much media can buffer in one fragment (bytes). */
    private val maxPendingFragmentBytes: Long = DEFAULT_MAX_PENDING_FRAGMENT_BYTES,
    /** Optional hook for each fragment once it is written and synced. */
    private val onFragmentWritten: ((FragmentWritten) -> Unit)? = null,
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
    private var hasIndexEndMarker = false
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

    // Timeline state committed ONLY after a fragment is written and synced.
    private var originUs: Long = Long.MIN_VALUE
    private var videoHasEmitted = false
    private var videoReorderDelayTicks: Long = 0L
    private var videoNextDtsTicks: Long = 0L
    private var videoLastDurationTicks: Long = 0L
    private var videoMaxEndPtsTicks: Long = 0L
    private var audioHasEmitted = false
    private var audioNextDtsTicks: Long = 0L
    private var audioLastDurationTicks: Long = 0L
    private var audioMaxEndPtsTicks: Long = 0L

    private val pendingVideo = ArrayList<QueuedSample>()
    private val pendingAudio = ArrayList<QueuedSample>()
    private var pendingBytes: Long = 0L

    /** True while the last picture in [pendingVideo] is to start the next fragment, see [cutHeldFragment]. */
    private var cutHeld = false

    private val randomAccess = LinkedHashMap<Int, ArrayList<RandomAccessEntry>>()
    private val indexedFragments = ArrayList<IndexedFragment>()

    /**
     * A fragment that began with a keyframe is cut at the next one from 75% of the target duration
     * on, so keyframes that land slightly early never double the fragment.
     */
    private val minKeyframeCutUs: Long = (targetFragmentDurationUs * 3L) / 4L
    private var lastKeyFrameUs = Long.MIN_VALUE
    private var keyFrameIntervalUs = 0L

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
        var holdCut = false

        if (cutHeld && (!isKeyFrame || pendingVideo.last().isKeyFrame)) {
            // A picture shown after B-frames is followed directly by one of them, a keyframe too.
            val heldUs = pendingVideo.last().presentationUs
            cutHeldFragment(nextVideoStartUs = if (presentationUs > heldUs) heldUs else null)
        }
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
            if (!pendingVideo[0].isKeyFrame || presentationUs - fragmentStartUs >= minKeyframeCutUs) {
                // With HEVC the pictures after a keyframe may be shown before it. An H.264 one is the earliest.
                val mayNotBeEarliest = track.codec == Mp4VideoCodec.HEVC
                if (mayNotBeEarliest && !exceedsPendingBytes(payload.size.toLong())) {
                    holdCut = true
                } else {
                    flushFragment(cutUs = presentationUs, nextVideoStartUs = if (mayNotBeEarliest) null else presentationUs)
                }
            }
        } else if (isDueWithoutKeyFrame(presentationUs)) {
            // With reordered frames the smallest timestamp of the next fragment is not known yet. Without
            // any so far this could be the first one: the picture after it tells.
            if (hasReorderedFrames() || exceedsPendingBytes(payload.size.toLong())) {
                flushFragment(cutUs = presentationUs, nextVideoStartUs = null)
            } else {
                holdCut = true
            }
        } else {
            enforcePendingBufferLimit(payload.size.toLong(), presentationUs - pendingVideo.minOf { it.presentationUs })
        }
        if (isKeyFrame) {
            if (lastKeyFrameUs != Long.MIN_VALUE) keyFrameIntervalUs = presentationUs - lastKeyFrameUs
            lastKeyFrameUs = presentationUs
        }

        pendingVideo.add(QueuedSample(payload, presentationUs, isKeyFrame))
        pendingBytes += payload.size.toLong()
        cutHeld = holdCut
    }

    /**
     * Writes everything before the last picture, which was due to start a new fragment but waited for
     * the one after it. [nextVideoStartUs] is null if the last picture may not be the earliest of the
     * new fragment. Whatever else writes the buffer meanwhile (stop, a keyframe after an ordinary
     * picture, sound without pictures) simply takes the waiting picture along.
     */
    @Throws(IOException::class)
    private fun cutHeldFragment(nextVideoStartUs: Long?) {
        val next = pendingVideo.removeAt(pendingVideo.lastIndex)
        pendingBytes -= next.data.size.toLong()
        flushFragment(cutUs = next.presentationUs, nextVideoStartUs = nextVideoStartUs)
        pendingVideo.add(next)
        pendingBytes += next.data.size.toLong()
    }

    /**
     * True if the fragment is long enough to be written although [presentationUs] is no keyframe.
     *
     * The frame must be later than everything buffered: only then is every frame still to come later
     * as well, and the two fragments do not interleave. When a keyframe is due within a quarter
     * of the target anyway, it is worth waiting for, which saves a sync on slow storage.
     */
    private fun isDueWithoutKeyFrame(presentationUs: Long): Boolean {
        var startUs = Long.MAX_VALUE
        var lastUs = Long.MIN_VALUE
        for (sample in pendingVideo) {
            startUs = minOf(startUs, sample.presentationUs)
            lastUs = maxOf(lastUs, sample.presentationUs)
        }
        val spanUs = presentationUs - startUs
        if (spanUs < targetFragmentDurationUs || presentationUs <= lastUs) return false
        val graceUs = targetFragmentDurationUs / 4L
        val untilKeyFrameUs = lastKeyFrameUs + keyFrameIntervalUs - presentationUs
        val keyFrameIsNear = keyFrameIntervalUs > 0L && untilKeyFrameUs in 0L..graceUs
        return !keyFrameIsNear || spanUs >= targetFragmentDurationUs + graceUs
    }

    private fun hasReorderedFrames(): Boolean =
        videoReorderDelayTicks > 0L || pendingVideo.zipWithNext().any { (a, b) -> b.presentationUs < a.presentationUs }

    @Throws(IOException::class)
    private fun writeAudioSample(data: ByteArray, presentationUs: Long) {
        if (pendingVideo.isNotEmpty()) {
            val firstAudioUs = pendingAudio.firstOrNull()?.presentationUs ?: presentationUs
            if (presentationUs - firstAudioUs >= 2L * targetFragmentDurationUs) {
                // Video cuts the fragments, but none has arrived for a while. Do not leave the sound at risk.
                flushFragment(cutUs = null, nextVideoStartUs = null)
            } else {
                enforcePendingBufferLimit(data.size.toLong(), presentationUs - firstAudioUs)
            }
        }
        val copy = data.copyOf()
        pendingAudio.add(QueuedSample(copy, presentationUs, isKeyFrame = true))
        pendingBytes += copy.size.toLong()
        // When no video samples are buffered (audio-only recording, or audio-only start before video
        // arrives), cut fragments on audio duration so nothing buffers unboundedly and audio is crash-safe.
        if (pendingVideo.isEmpty() && pendingAudio.size >= 2) {
            val spanUs = presentationUs - pendingAudio[0].presentationUs
            if (spanUs >= targetFragmentDurationUs) {
                val splitUs = presentationUs
                val nextAudio = pendingAudio.removeAt(pendingAudio.lastIndex)
                pendingBytes -= nextAudio.data.size.toLong()
                flushAudioBefore(splitUs, knownNextAudioUs = nextAudio.presentationUs)
                pendingAudio.add(nextAudio)
                pendingBytes += nextAudio.data.size.toLong()
            }
        }
    }

    /**
     * Last resort against unbounded buffering: writes what is buffered and ends the recording
     * cleanly via [FragmentBufferLimitException].
     */
    @Throws(IOException::class)
    private fun enforcePendingBufferLimit(incomingBytes: Long, spanUs: Long) {
        if (cutHeld && exceedsPendingBytes(incomingBytes)) {
            // Most of it only waits for the next picture.
            cutHeldFragment(nextVideoStartUs = null)
        }
        val exceedsTime = maxPendingFragmentDurationUs > 0L && spanUs >= maxPendingFragmentDurationUs
        if (!exceedsTime && !exceedsPendingBytes(incomingBytes)) return
        flushFragment(cutUs = null, nextVideoStartUs = null)
        writeFailed = true
        val reason = if (exceedsTime) {
            "Pending fragment reached ${spanUs / 1_000L} ms (limit ${maxPendingFragmentDurationUs / 1_000L} ms)"
        } else {
            "Pending fragment reached $pendingBytes bytes (limit $maxPendingFragmentBytes bytes)"
        }
        throw FragmentBufferLimitException(reason)
    }

    private fun exceedsPendingBytes(incomingBytes: Long): Boolean =
        maxPendingFragmentBytes > 0L && pendingBytes + incomingBytes > maxPendingFragmentBytes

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
            flushFragment(cutUs = null, nextVideoStartUs = null)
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
        for (sample in toFlush) {
            pendingBytes -= sample.data.size.toLong()
        }
        if (toFlush.isEmpty()) return
        emitFragment(emptyList(), nextVideoStartUs = null, audioSamples = toFlush, nextAudioUs = nextAudioUs)
    }

    /**
     * Flushes the current buffered fragment. Audio samples at or after [cutUs] stay queued for the
     * next fragment so audio and video cut cleanly together at the same point in time.
     * [nextVideoStartUs] is the next fragment's earliest frame, where already known.
     */
    @Throws(IOException::class)
    private fun flushFragment(cutUs: Long?, nextVideoStartUs: Long?) {
        val videoToFlush = ArrayList(pendingVideo)
        pendingVideo.clear()
        cutHeld = false

        val audioToFlush: List<QueuedSample>
        val nextAudioUs: Long?
        if (cutUs != null && pendingAudio.isNotEmpty()) {
            val splitIndex = pendingAudio.indexOfFirst { it.presentationUs >= cutUs }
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
        for (sample in videoToFlush) {
            pendingBytes -= sample.data.size.toLong()
        }
        for (sample in audioToFlush) {
            pendingBytes -= sample.data.size.toLong()
        }

        if (videoToFlush.isEmpty() && audioToFlush.isEmpty()) return
        emitFragment(videoToFlush, nextVideoStartUs, audioToFlush, nextAudioUs, laterVideoFollows = cutUs != null)
    }

    @Throws(IOException::class)
    private fun emitFragment(
        videoSamples: List<QueuedSample>,
        nextVideoStartUs: Long?,
        audioSamples: List<QueuedSample>,
        nextAudioUs: Long?,
        laterVideoFollows: Boolean = false,
    ) {
        val (candidateOriginUs, candidateInitReorderDelay) = computeInitialOrigin(videoSamples, audioSamples)

        val trackFragments = ArrayList<TrackFragment>(2)
        val pendingAccessEntries = ArrayList<Pair<Int, RandomAccessEntry>>(2)

        val videoCfg = videoTrack
        val builtVideo = if (videoCfg != null && videoSamples.isNotEmpty()) {
            val built = buildVideoTrackFragment(
                cfg = videoCfg,
                samples = videoSamples,
                nextStartUs = nextVideoStartUs,
                laterVideoFollows = laterVideoFollows,
                fragmentOriginUs = candidateOriginUs,
                initialReorderDelayTicks = candidateInitReorderDelay,
            )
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
            built
        } else {
            null
        }

        val audioCfg = audioTrack
        val builtAudio = if (audioCfg != null && audioSamples.isNotEmpty()) {
            val built = buildAudioTrackFragment(audioCfg, audioSamples, nextAudioUs, candidateOriginUs)
            trackFragments.add(built.fragment)
            pendingAccessEntries.add(
                audioCfg.trackId to RandomAccessEntry(
                    time = built.fragment.baseMediaDecodeTime,
                    moofOffset = 0L,
                    trafNumber = trackFragments.size,
                    sampleNumber = 1,
                ),
            )
            built
        } else {
            null
        }

        if (trackFragments.isEmpty()) return

        val candidateInitLayout: InitSegment? = if (!initWritten) {
            val slotSize = if (channel is SeekableByteChannel) Mp4BoxWriter.DEFAULT_SIDX_SLOT_SIZE else 0
            Mp4BoxWriter.buildInitSegment(videoTrack, audioTrack, creationTimeSeconds, sidxSlotSize = slotSize)
        } else {
            null
        }
        val initBytesToWrite = candidateInitLayout?.bytes

        val seq = sequenceNumber + 1L
        val moof = Mp4BoxWriter.buildMoof(seq, trackFragments)
        var mdatPayloadBytes = 0L
        for (tf in trackFragments) {
            mdatPayloadBytes += tf.totalDataBytes
        }
        val mdatHeader = Mp4BoxWriter.buildMdatHeader(mdatPayloadBytes)

        val moofOffset = bytesWritten + (initBytesToWrite?.size ?: 0)
        val writeStartNanos = System.nanoTime()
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

        val writeNanos = System.nanoTime() - writeStartNanos

        // Commit ALL timeline, layout, and index state ONLY after write + sync succeeded.
        if (originUs == Long.MIN_VALUE) {
            originUs = candidateOriginUs
            videoReorderDelayTicks = candidateInitReorderDelay
        }
        if (builtVideo != null) {
            videoReorderDelayTicks = builtVideo.newReorderDelayTicks
            videoLastDurationTicks = builtVideo.newLastDurationTicks
            videoNextDtsTicks = builtVideo.newNextDtsTicks
            if (builtVideo.endPtsTicks > videoMaxEndPtsTicks) {
                videoMaxEndPtsTicks = builtVideo.endPtsTicks
            }
            videoHasEmitted = true
        }
        if (builtAudio != null) {
            audioLastDurationTicks = builtAudio.newLastDurationTicks
            audioNextDtsTicks = builtAudio.newNextDtsTicks
            if (builtAudio.endPtsTicks > audioMaxEndPtsTicks) {
                audioMaxEndPtsTicks = builtAudio.endPtsTicks
            }
            audioHasEmitted = true
        }
        if (candidateInitLayout != null) {
            initLayout = candidateInitLayout
            initWritten = true
            onSegmentWritten?.invoke(true, candidateInitLayout.bytes)
        }
        sequenceNumber = seq
        lastGoodFileLength = bytesWritten
        flushedFragments++
        for ((trackId, entry) in pendingAccessEntries) {
            randomAccess[trackId]?.add(entry.copy(moofOffset = moofOffset))
        }
        val fragmentTotalBytes = moof.size.toLong() + mdatHeader.size.toLong() + mdatPayloadBytes
        recordIndexedFragment(builtVideo, builtAudio, fragmentTotalBytes)
        onFragmentWritten?.invoke(
            FragmentWritten(
                number = flushedFragments,
                lastPresentationUs = (videoSamples.ifEmpty { audioSamples }).maxOf { it.presentationUs },
                bytes = fragmentTotalBytes,
                writeNanos = writeNanos,
            ),
        )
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

    private fun computeInitialOrigin(videoSamples: List<QueuedSample>, audioSamples: List<QueuedSample>): Pair<Long, Long> {
        if (originUs != Long.MIN_VALUE) return originUs to videoReorderDelayTicks

        val videoCfg = videoTrack
        var videoMinStartUs = Long.MAX_VALUE
        var reorderDelayTicks = 0L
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
            reorderDelayTicks = maxDelayTicks
            val delayUs = (maxDelayTicks * 1_000_000L + videoCfg.timescale / 2) / videoCfg.timescale
            videoMinStartUs = firstVideoUs - delayUs
        }

        val audioMinStartUs = audioSamples.firstOrNull()?.presentationUs ?: Long.MAX_VALUE
        return minOf(videoMinStartUs, audioMinStartUs) to reorderDelayTicks
    }

    private data class BuiltVideoFragment(
        val fragment: TrackFragment,
        val firstSyncIndex: Int,
        val firstSyncPtsTicks: Long,
        val startPtsTicks: Long,
        val endPtsTicks: Long,
        val newReorderDelayTicks: Long,
        val newLastDurationTicks: Long,
        val newNextDtsTicks: Long,
    )

    private data class BuiltAudioFragment(
        val fragment: TrackFragment,
        val startPtsTicks: Long,
        val endPtsTicks: Long,
        val newLastDurationTicks: Long,
        val newNextDtsTicks: Long,
    )

    private fun buildVideoTrackFragment(
        cfg: Mp4VideoTrackConfig,
        samples: List<QueuedSample>,
        nextStartUs: Long?,
        laterVideoFollows: Boolean,
        fragmentOriginUs: Long,
        initialReorderDelayTicks: Long,
    ): BuiltVideoFragment {
        val timescale = cfg.timescale.toLong()
        val ptsTicks = LongArray(samples.size) { i ->
            usToTicks(samples[i].presentationUs - fragmentOriginUs, timescale)
        }
        val sortedPts = ptsTicks.copyOf().also { it.sort() }

        var effectiveReorderDelay = initialReorderDelayTicks
        if (!videoHasEmitted && effectiveReorderDelay == 0L) {
            var maxDelay = 0L
            for (i in ptsTicks.indices) {
                val delay = sortedPts[i] - ptsTicks[i]
                if (delay > maxDelay) maxDelay = delay
            }
            // Clamp by sortedPts[0] so baseMediaDecodeTime stays >= 0 even when video starts after audio.
            effectiveReorderDelay = minOf(maxDelay, sortedPts[0].coerceAtLeast(0L))
        }

        // Frames missing between B-frames need a longer delay than the first fragment showed. No frame
        // may be decoded after its own or a later frame's PTS: players move the whole picture track
        // by the largest negative composition offset, away from the sound.
        val latestDts = ptsTicks.copyOf()
        for (i in latestDts.size - 2 downTo 0) {
            latestDts[i] = minOf(latestDts[i], latestDts[i + 1] - 1L)
        }

        // Assign strictly monotonic DTS from sorted PTS shifted by the track's reorder delay.
        val dtsTicks = LongArray(samples.size)
        for (i in samples.indices) {
            val targetDts = minOf(sortedPts[i] - effectiveReorderDelay, latestDts[i])
            dtsTicks[i] = when {
                i == 0 && !videoHasEmitted -> targetDts.coerceAtLeast(0L)
                i == 0 -> maxOf(videoNextDtsTicks, targetDts)
                else -> maxOf(dtsTicks[i - 1] + 1L, targetDts)
            }
        }

        val baseDts = dtsTicks[0]
        val defaultDuration = inferVideoFallbackDuration(dtsTicks, timescale)
        val nextFragmentDts = if (nextStartUs != null) {
            usToTicks(nextStartUs - fragmentOriginUs, timescale) - effectiveReorderDelay
        } else {
            null
        }
        val nextStartUnknown = laterVideoFollows && nextFragmentDts == null
        // Keep 32-bit trun sample_duration bounded; large jumps (> 60 s, e.g. 15 h) are carried by the next fragment's 64-bit tfdt.
        val maxInterFragmentDuration = minOf(0x7FFF_FFFFL, timescale * MAX_INTER_FRAGMENT_GAP_SECONDS)

        val outSamples = ArrayList<FragmentSample>(samples.size)
        var firstSyncIndex = -1
        var firstSyncPts = baseDts
        var lastDur = videoLastDurationTicks
        var minPts = Long.MAX_VALUE
        var maxEndPts = 0L
        for (i in samples.indices) {
            val rawDuration = when {
                i + 1 < samples.size -> (dtsTicks[i + 1] - dtsTicks[i]).coerceAtLeast(1L)
                nextFragmentDts != null &&
                    nextFragmentDts > dtsTicks[i] &&
                    (nextFragmentDts - dtsTicks[i]) <= maxInterFragmentDuration -> nextFragmentDts - dtsTicks[i]
                // The next fragment must be able to start right after the last PTS of this one.
                nextStartUnknown -> minOf(defaultDuration, sortedPts.last() + 1L - dtsTicks[i])
                else -> defaultDuration
            }
            val duration = rawDuration.coerceIn(1L, 0xFFFF_FFFFL)
            val ctsOffset = (ptsTicks[i] - dtsTicks[i]).toInt()
            val samplePts = dtsTicks[i] + ctsOffset.toLong()
            if (samplePts < minPts) minPts = samplePts
            val sampleEndPts = samplePts + duration
            if (sampleEndPts > maxEndPts) maxEndPts = sampleEndPts
            val sample = samples[i]
            if (firstSyncIndex < 0 && sample.isKeyFrame) {
                firstSyncIndex = i
                firstSyncPts = ptsTicks[i]
            }
            outSamples.add(FragmentSample(sample.data, duration, sample.isKeyFrame, ctsOffset))
            lastDur = if (i == samples.lastIndex && nextStartUnknown) defaultDuration else duration
        }

        val totalDuration = outSamples.sumOf { it.duration }
        val endPts = maxOf(baseDts + totalDuration, maxEndPts)

        return BuiltVideoFragment(
            fragment = TrackFragment(cfg.trackId, baseDts, isVideo = true, samples = outSamples),
            firstSyncIndex = firstSyncIndex,
            firstSyncPtsTicks = firstSyncPts,
            startPtsTicks = minPts.coerceAtLeast(0L),
            endPtsTicks = endPts,
            newReorderDelayTicks = effectiveReorderDelay,
            newLastDurationTicks = lastDur,
            newNextDtsTicks = baseDts + totalDuration,
        )
    }

    private fun inferVideoFallbackDuration(dtsTicks: LongArray, timescale: Long): Long {
        if (dtsTicks.size >= 2) {
            val span = dtsTicks[dtsTicks.lastIndex] - dtsTicks[0]
            val avg = span / (dtsTicks.size - 1)
            if (avg > 0L) return avg.coerceAtMost(0x7FFF_FFFFL)
        }
        if (videoLastDurationTicks > 0L) return videoLastDurationTicks
        return timescale / 30L // 33.3 ms fallback for a single-frame recording
    }

    private fun buildAudioTrackFragment(
        cfg: Mp4AudioTrackConfig,
        samples: List<QueuedSample>,
        nextAudioUs: Long?,
        fragmentOriginUs: Long,
    ): BuiltAudioFragment {
        val timescale = cfg.sampleRate.toLong()
        val dtsTicks = LongArray(samples.size)
        for (i in samples.indices) {
            val targetTick = usToTicks(samples[i].presentationUs - fragmentOriginUs, timescale).coerceAtLeast(0L)
            dtsTicks[i] = when {
                i == 0 && !audioHasEmitted -> targetTick
                i == 0 -> maxOf(audioNextDtsTicks, targetTick)
                else -> maxOf(dtsTicks[i - 1] + 1L, targetTick)
            }
        }
        val baseDts = dtsTicks[0]
        val defaultDuration = inferAudioFallbackDuration(dtsTicks)
        val nextTick = nextAudioUs?.let { usToTicks(it - fragmentOriginUs, timescale) }
        val maxInterFragmentDuration = minOf(0x7FFF_FFFFL, timescale * MAX_INTER_FRAGMENT_GAP_SECONDS)

        val outSamples = ArrayList<FragmentSample>(samples.size)
        var lastDur = audioLastDurationTicks
        for (i in samples.indices) {
            val rawDuration = when {
                i + 1 < samples.size -> (dtsTicks[i + 1] - dtsTicks[i]).coerceAtLeast(1L)
                nextTick != null &&
                    nextTick > dtsTicks[i] &&
                    (nextTick - dtsTicks[i]) <= maxInterFragmentDuration -> nextTick - dtsTicks[i]
                else -> defaultDuration
            }
            val duration = rawDuration.coerceIn(1L, 0xFFFF_FFFFL)
            outSamples.add(FragmentSample(samples[i].data, duration, isSync = true))
            lastDur = duration
        }

        val totalDuration = outSamples.sumOf { it.duration }
        val endTicks = baseDts + totalDuration
        return BuiltAudioFragment(
            fragment = TrackFragment(cfg.trackId, baseDts, isVideo = false, samples = outSamples),
            startPtsTicks = baseDts,
            endPtsTicks = endTicks,
            newLastDurationTicks = lastDur,
            newNextDtsTicks = endTicks,
        )
    }

    private fun inferAudioFallbackDuration(dtsTicks: LongArray): Long {
        if (dtsTicks.size >= 2) {
            val span = dtsTicks[dtsTicks.lastIndex] - dtsTicks[0]
            val avg = span / (dtsTicks.size - 1)
            if (avg > 0L) return avg.coerceAtMost(0x7FFF_FFFFL)
        }
        if (audioLastDurationTicks > 0L) return audioLastDurationTicks
        return DEFAULT_AAC_FRAME_SAMPLES
    }

    private fun appendMfraAndPatchDuration() {
        val mfra = Mp4BoxWriter.buildMfra(randomAccess)
        try {
            writeAll(Mp4BoxWriter.buildIndexEndMarker())
            writeAll(mfra)
            if (syncOnFlush) {
                forceChannel()
            }
            lastGoodFileLength = bytesWritten
            hasIndexEndMarker = true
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
        val videoDurationTicks = if (videoHasEmitted) videoMaxEndPtsTicks else 0L
        val audioDurationTicks = if (audioHasEmitted) audioMaxEndPtsTicks else 0L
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

    private fun recordIndexedFragment(builtVideo: BuiltVideoFragment?, builtAudio: BuiltAudioFragment?, fragmentTotalBytes: Long) {
        val video = videoTrack
        val fragment = when {
            builtVideo != null -> IndexedFragment(
                byteCount = fragmentTotalBytes,
                startPtsTicks = builtVideo.startPtsTicks,
                endPtsTicks = builtVideo.endPtsTicks,
                hasReferenceTrack = true,
                startsWithSyncSample = builtVideo.firstSyncIndex == 0,
            )
            builtAudio != null -> {
                val audioScale = audioTrack?.sampleRate?.toLong() ?: return
                val refScale = video?.timescale?.toLong() ?: audioScale
                IndexedFragment(
                    byteCount = fragmentTotalBytes,
                    startPtsTicks = usToTicks(ticksToUs(builtAudio.startPtsTicks, audioScale), refScale),
                    endPtsTicks = usToTicks(ticksToUs(builtAudio.endPtsTicks, audioScale), refScale),
                    hasReferenceTrack = video == null,
                    startsWithSyncSample = video == null,
                )
            }
            else -> return
        }
        indexedFragments.add(fragment)
    }

    private fun writeSidxBestEffort(seekable: SeekableByteChannel, layout: InitSegment) {
        if (layout.sidxSlotOffset < 0 || layout.sidxSlotSize <= 0) return
        val refTrackId = videoTrack?.trackId ?: audioTrack?.trackId ?: return
        val refTimescale = videoTrack?.timescale ?: audioTrack?.sampleRate ?: return
        val index = FragmentIndex.build(indexedFragments) ?: return
        val staged = Mp4BoxWriter.buildStagedSidxWriteForSlot(
            slotOffset = layout.sidxSlotOffset.toLong(),
            referenceTrackId = refTrackId,
            timescale = refTimescale,
            earliestPresentationTime = index.earliestPtsTicks,
            entries = index.entries,
            slotSize = layout.sidxSlotSize,
        ) ?: return
        if (!hasIndexEndMarker) {
            seekable.position(lastGoodFileLength)
            try {
                writeAll(Mp4BoxWriter.buildIndexEndMarker())
            } catch (e: IOException) {
                rollbackToLastGoodLength()
                throw e
            }
            lastGoodFileLength = bytesWritten
            hasIndexEndMarker = true
        }
        // The body must be on disk before the type change makes players read it.
        writeAt(seekable, staged.bodyOffset, staged.bodyBytes)
        if (syncOnFlush) {
            forceChannel()
        }
        writeAt(seekable, staged.typeOffset, staged.typeBytes)
    }

    private fun writeAt(seekable: SeekableByteChannel, offset: Long, bytes: ByteArray) {
        seekable.position(offset)
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            val n = seekable.write(buf)
            if (n <= 0) {
                throw IOException("Zero-byte write to MP4 output channel at offset $offset")
            }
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
        const val DEFAULT_FRAGMENT_DURATION_US = 1_000_000L
        const val DEFAULT_MAX_PENDING_FRAGMENT_DURATION_US = 8_000_000L
        const val DEFAULT_MAX_PENDING_FRAGMENT_BYTES = 32L * 1024L * 1024L
        private const val MAX_INTER_FRAGMENT_GAP_SECONDS = 60L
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
