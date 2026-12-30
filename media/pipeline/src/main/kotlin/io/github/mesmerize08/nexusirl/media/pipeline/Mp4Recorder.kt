// Recording to MP4 (upstream Moblin/Media/HaishinKit/Media/Recorder.swift on AVAssetWriter).
package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaFormat
import android.util.Log
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.io.FileDescriptor
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A [MediaSink] that writes a crash-safe fragmented MP4 file on a dedicated writer thread.
 *
 * Encoder and audio callbacks only copy each packet into a queue bounded in bytes and seconds and
 * return immediately, never blocking on file writes, fsync, or index updates. When storage slows
 * down and the queue fills, only the recording ends cleanly (`onWriteFailure`), keeping everything
 * already flushed playable while streaming, preview, and shared audio continue untouched.
 *
 * Supports video+audio, video-only ([setNoAudio] or Opus audio), and audio-only ([setNoVideo]).
 * While waiting for the first video keyframe (e.g. during B-frame encoder startup latency), AAC
 * frames are held in memory and written from the first picture onward, so sound begins with it.
 * When no picture has come after [VIDEO_WAIT_US], the recording goes on with sound only, held
 * seconds included, and `onVideoMissing` tells the user; later video is ignored, because the
 * tracks of the file are fixed by then.
 */
class Mp4Recorder(
    private val muxer: Mp4Muxer,
    private val width: Int,
    private val height: Int,
    /** Video from an encoder with B-frames: in decode order, so presentation times go back and forth. */
    private val reorderedVideo: Boolean = false,
    /** Called once (off any lock) if a write, queue overflow, or fragment limit fails mid-recording. */
    private val onWriteFailure: (() -> Unit)? = null,
    /** Called (off any lock) when >2 s elapses without a keyframe (e.g. low-fps capture). */
    private val onRequestKeyFrame: (() -> Unit)? = null,
    /** Called once (off any lock) when the recording goes on with sound only, as no video arrived. */
    private val onVideoMissing: (() -> Unit)? = null,
    /** Called by the writer thread after [Mp4Muxer.release] to close the caller-owned descriptor safely. */
    private val onClose: (() -> Unit)? = null,
    private val maxQueueBytes: Long = DEFAULT_MAX_QUEUE_BYTES,
    private val maxQueueDurationUs: Long = DEFAULT_MAX_QUEUE_DURATION_US,
    private val stopTimeoutMs: Long = DEFAULT_STOP_TIMEOUT_MS,
) : MediaSink {
    constructor(
        fileDescriptor: FileDescriptor,
        width: Int,
        height: Int,
        reorderedVideo: Boolean = false,
        onWriteFailure: (() -> Unit)? = null,
        onRequestKeyFrame: (() -> Unit)? = null,
        onVideoMissing: (() -> Unit)? = null,
        onClose: (() -> Unit)? = null,
    ) : this(
        muxer = FragmentedMp4Muxer(fileDescriptor),
        width = width,
        height = height,
        reorderedVideo = reorderedVideo,
        onWriteFailure = onWriteFailure,
        onRequestKeyFrame = onRequestKeyFrame,
        onVideoMissing = onVideoMissing,
        onClose = onClose,
    )

    private sealed class AudioTrackState {
        data object Pending : AudioTrackState()
        data object Absent : AudioTrackState()
        data class Ready(val sampleRate: Int, val channels: Int, val asc: ByteArray) : AudioTrackState()
    }

    private sealed class VideoTrackState {
        data object Pending : VideoTrackState()
        data object Absent : VideoTrackState()
        data class Ready(val mime: String, val csd: List<ByteArray>) : VideoTrackState()
    }

    private sealed class WriteCommand {
        data class AddVideoTrack(val mime: String, val csd: List<ByteArray>) : WriteCommand()
        data class AddAudioTrack(val sampleRate: Int, val channels: Int, val asc: ByteArray) : WriteCommand()
        data object StartMuxer : WriteCommand()
        data class AudioSample(val data: ByteArray, val presentationUs: Long) : WriteCommand()
        data class VideoSample(val data: ByteArray, val presentationUs: Long, val isKeyFrame: Boolean) : WriteCommand()
        data object Finish : WriteCommand()
    }

    private class PreRollAudio(val data: ByteArray, val presentationUs: Long)

    private val queueLock = ReentrantLock()
    private val queueChanged = queueLock.newCondition()

    private var audioState: AudioTrackState = AudioTrackState.Pending
    private var videoState: VideoTrackState = VideoTrackState.Pending
    private var hasVideoTrack = false
    private var hasAudioTrack = false
    private var started = false
    private var accepting = true
    private var stopped = false
    private var finishQueued = false
    private var notifiedFailure = false
    private var releasedWithoutWriter = false

    private var writerThread: Thread? = null
    private var writerDone = false
    private var writerFinishedCleanly = false
    private var closedAction: (() -> Unit)? = null

    private val queue = ArrayDeque<WriteCommand>()
    private var queuedBytes = 0L
    private val videoTsQueue = ArrayDeque<Long>()
    private val audioTsQueue = ArrayDeque<Long>()

    private val preRollAudio = ArrayDeque<PreRollAudio>()
    private var preRollAudioBytes = 0L
    private var firstHeldAudioUs = Long.MIN_VALUE

    private var gotKeyFrame = false
    private var firstVideoUs = Long.MAX_VALUE
    private var lastVideoUs = Long.MIN_VALUE
    private var lastKeyFrameUs = Long.MIN_VALUE
    private var lastKeyFrameRequestUs = Long.MIN_VALUE
    private var lastAudioUs = Long.MIN_VALUE
    private var lastSourceLogUs = Long.MIN_VALUE

    /**
     * A write, queue overflow, or finalising failed: the file ends early, or cannot be played. A
     * [stop] that timed out is not a failure yet: everything may still reach the file.
     */
    @Volatile
    var failed = false
        private set

    /** True if [stop] hit its bounded wait while storage was still stuck; [whenClosed] tells when the file is done. */
    @Volatile
    var stopTimedOut = false
        private set

    /** True once at least one complete playable fragment is safely flushed to storage. */
    @Volatile
    var hasPlayableOutput = false
        private set

    /** Video frames written to the muxer, for the UI and tests. */
    @Volatile
    var videoFrames = 0L
        private set

    /** Audio frames written to the muxer, for single-track verification and tests. */
    @Volatile
    var audioFrames = 0L
        private set

    /** Most recent video source timestamp handed to the recorder (microseconds on source clock). */
    @Volatile
    var lastVideoSourceUs = Long.MIN_VALUE
        private set

    /** Most recent audio source timestamp handed to the recorder (microseconds on source clock). */
    @Volatile
    var lastAudioSourceUs = Long.MIN_VALUE
        private set

    /** Marks the recording as video-only when audio cannot start (e.g. microphone unavailable). */
    fun setNoAudio() {
        queueLock.withLock {
            if (audioState is AudioTrackState.Pending) {
                audioState = AudioTrackState.Absent
                preRollAudio.clear()
                preRollAudioBytes = 0L
                maybeStartLocked()
            }
        }
    }

    /** Marks the recording as audio-only when no video track will be attached. */
    fun setNoVideo() {
        var notify = false
        queueLock.withLock {
            if (videoState is VideoTrackState.Pending) {
                videoState = VideoTrackState.Absent
                maybeStartLocked()
                if (started && accepting && hasAudioTrack && preRollAudio.isNotEmpty()) {
                    notify = drainPreRollAudioLocked(minUs = Long.MIN_VALUE)
                }
            }
        }
        if (notify) {
            onWriteFailure?.invoke()
        }
    }

    override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) {
        if (config.isOpus) {
            // Recordings get their own AAC encoder, even next to an Opus stream (SharedAudio);
            // should Opus arrive anyway, keep a video-only file rather than fail.
            setNoAudio()
            return
        }
        val audioSpecificConfig = config.encode()
        queueLock.withLock {
            if (audioState is AudioTrackState.Pending) {
                audioState = AudioTrackState.Ready(sampleRate, config.channels, audioSpecificConfig)
                maybeStartLocked()
            }
        }
    }

    override fun setVideoConfig(config: MpegTsVideoConfig) {
        val (mime, csd) = when (config) {
            is MpegTsVideoConfig.Avc -> {
                val sps = config.sequenceParameterSet ?: return
                val pps = config.pictureParameterSet ?: return
                MediaFormat.MIMETYPE_VIDEO_AVC to listOf(START_CODE + sps, START_CODE + pps)
            }
            is MpegTsVideoConfig.Hevc -> {
                val vps = config.videoParameterSet ?: return
                val sps = config.sequenceParameterSet ?: return
                val pps = config.pictureParameterSet ?: return
                MediaFormat.MIMETYPE_VIDEO_HEVC to listOf(START_CODE + vps + START_CODE + sps + START_CODE + pps)
            }
        }
        queueLock.withLock {
            if (videoState is VideoTrackState.Pending) {
                videoState = VideoTrackState.Ready(mime, csd)
                maybeStartLocked()
            }
        }
    }

    private fun maybeStartLocked() {
        if (started || stopped || !accepting) return
        val audio = audioState
        val video = videoState
        if (audio is AudioTrackState.Pending || video is VideoTrackState.Pending) return
        if (audio is AudioTrackState.Absent && video is VideoTrackState.Absent) return
        // The tracks are fixed once the file starts, so a video track waits for its first keyframe.
        if (video is VideoTrackState.Ready && !gotKeyFrame) return

        hasVideoTrack = video is VideoTrackState.Ready
        hasAudioTrack = audio is AudioTrackState.Ready
        started = true
        if (video is VideoTrackState.Ready) {
            queue.addLast(WriteCommand.AddVideoTrack(video.mime, video.csd))
        }
        if (audio is AudioTrackState.Ready) {
            queue.addLast(WriteCommand.AddAudioTrack(audio.sampleRate, audio.channels, audio.asc))
        }
        queue.addLast(WriteCommand.StartMuxer)
        startWriterThreadLocked()
        queueChanged.signalAll()
    }

    private fun startWriterThreadLocked() {
        if (writerThread != null) return
        val thread = Thread(::runWriter, "mp4-recorder-writer").apply {
            isDaemon = true
        }
        writerThread = thread
        thread.start()
    }

    override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) {
        val us = presentationTimeStamp.toMicroseconds()
        var notify = false
        var videoMissing = false
        queueLock.withLock {
            if (!accepting || stopped) return
            if (audioState !is AudioTrackState.Ready) return
            lastAudioSourceUs = us

            // While video is configured or still initializing (e.g. B-frame startup latency before
            // INFO_OUTPUT_FORMAT_CHANGED / first IDR), keep a bounded pre-roll of AAC frames so
            // audio begins immediately with the first video keyframe instead of leaving a silent lead.
            if (videoState !is VideoTrackState.Absent && !gotKeyFrame) {
                if (preRollAudio.isNotEmpty() && us <= preRollAudio.last().presentationUs) {
                    return
                }
                if (firstHeldAudioUs == Long.MIN_VALUE) {
                    firstHeldAudioUs = us
                }
                val copy = frame.copyOf()
                preRollAudio.addLast(PreRollAudio(copy, us))
                preRollAudioBytes += copy.size.toLong()
                while (preRollAudio.size > 1 && preRollAudioBytes > PRE_ROLL_AUDIO_MAX_BYTES) {
                    preRollAudioBytes -= preRollAudio.removeFirst().data.size.toLong()
                }
                if (us - firstHeldAudioUs < VIDEO_WAIT_US) return
                videoState = VideoTrackState.Absent
                videoMissing = true
                maybeStartLocked()
                notify = drainPreRollAudioLocked(minUs = Long.MIN_VALUE)
            } else {
                if (!started || !hasAudioTrack) return
                if (hasVideoTrack && us < firstVideoUs) return
                if (us <= lastAudioUs) return
                lastAudioUs = us
                notify = enqueueSampleLocked(WriteCommand.AudioSample(frame.copyOf(), us), us, isVideo = false)
            }
        }
        if (videoMissing) {
            runCatching { Log.w(TAG, "No video after ${VIDEO_WAIT_US / 1_000_000} s; recording sound only") }
            onVideoMissing?.invoke()
        }
        if (notify) {
            onWriteFailure?.invoke()
        }
    }

    override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
        val us = presentationTimeStamp.toMicroseconds()
        var notify = false
        var requestKey = false
        var logLine: String? = null
        queueLock.withLock {
            if (!accepting || stopped || videoState !is VideoTrackState.Ready || audioState is AudioTrackState.Pending) return
            if ((!reorderedVideo && us <= lastVideoUs) || (gotKeyFrame && us < firstVideoUs)) {
                return
            }
            var firstKeyFrameNow = false
            if (!gotKeyFrame) {
                if (!isSync) return
                gotKeyFrame = true
                firstVideoUs = us
                firstKeyFrameNow = true
                maybeStartLocked()
            }
            if (isSync) {
                lastKeyFrameUs = us
                lastKeyFrameRequestUs = us
            } else if (onRequestKeyFrame != null &&
                us - lastKeyFrameUs >= KEY_FRAME_REQUEST_INTERVAL_US &&
                us - lastKeyFrameRequestUs >= KEY_FRAME_REQUEST_COOLDOWN_US
            ) {
                lastKeyFrameRequestUs = us
                requestKey = true
            }
            lastVideoUs = us
            lastVideoSourceUs = us
            if (firstKeyFrameNow || lastSourceLogUs == Long.MIN_VALUE || us - lastSourceLogUs >= SOURCE_PTS_LOG_INTERVAL_US) {
                lastSourceLogUs = us
                val audioRel = if (lastAudioSourceUs != Long.MIN_VALUE) lastAudioSourceUs - firstVideoUs else Long.MIN_VALUE
                logLine = "sourcePts videoRelUs=${us - firstVideoUs} audioRelUs=$audioRel videoUs=$us firstVideoUs=$firstVideoUs " +
                    "nowUs=${System.nanoTime() / 1_000}"
            }

            notify = enqueueSampleLocked(WriteCommand.VideoSample(accessUnit.copyOf(), us, isSync), us, isVideo = true)
            if (!notify && firstKeyFrameNow && hasAudioTrack && preRollAudio.isNotEmpty()) {
                notify = drainPreRollAudioLocked(minUs = firstVideoUs)
            }
        }
        if (logLine != null) {
            runCatching { Log.d(TAG, logLine) }
        }
        if (requestKey && !notify) {
            onRequestKeyFrame?.invoke()
        }
        if (notify) {
            onWriteFailure?.invoke()
        }
    }

    private fun drainPreRollAudioLocked(minUs: Long): Boolean {
        var overflowNotify = false
        // Held on purpose, so the held seconds do not count as time that storage is behind.
        val queuedAtUs = preRollAudio.lastOrNull()?.presentationUs ?: return false
        while (preRollAudio.isNotEmpty()) {
            val item = preRollAudio.removeFirst()
            preRollAudioBytes -= item.data.size.toLong()
            if (item.presentationUs < minUs || item.presentationUs <= lastAudioUs) continue
            lastAudioUs = item.presentationUs
            if (enqueueSampleLocked(WriteCommand.AudioSample(item.data, item.presentationUs), queuedAtUs, isVideo = false)) {
                overflowNotify = true
                break
            }
        }
        preRollAudio.clear()
        preRollAudioBytes = 0L
        return overflowNotify
    }

    /** [queuedAtUs] is the time on the sample clock at which the sample came in: its own, unless it was held. */
    private fun enqueueSampleLocked(cmd: WriteCommand, queuedAtUs: Long, isVideo: Boolean): Boolean {
        val sampleBytes = when (cmd) {
            is WriteCommand.VideoSample -> cmd.data.size.toLong()
            is WriteCommand.AudioSample -> cmd.data.size.toLong()
            else -> 0L
        }
        val tsDeque = if (isVideo) videoTsQueue else audioTsQueue
        val projectedSpanUs = if (tsDeque.isNotEmpty()) (queuedAtUs - tsDeque.first()).coerceAtLeast(0L) else 0L
        val exceedsBytes = maxQueueBytes > 0L && queuedBytes + sampleBytes > maxQueueBytes
        val exceedsDuration = maxQueueDurationUs > 0L && projectedSpanUs > maxQueueDurationUs
        if (exceedsBytes || exceedsDuration) {
            // Queue full due to slow storage: stop only recording cleanly without blocking callers.
            accepting = false
            failed = true
            dropQueuedSamplesLocked()
            enqueueFinishLocked()
            return takeFailureNotificationLocked()
        }
        queue.addLast(cmd)
        queuedBytes += sampleBytes
        tsDeque.addLast(queuedAtUs)
        queueChanged.signalAll()
        return false
    }

    private fun dropQueuedSamplesLocked() {
        val setup = ArrayDeque<WriteCommand>()
        while (queue.isNotEmpty()) {
            when (val cmd = queue.removeFirst()) {
                is WriteCommand.AddVideoTrack, is WriteCommand.AddAudioTrack, is WriteCommand.StartMuxer, is WriteCommand.Finish -> {
                    setup.addLast(cmd)
                }
                is WriteCommand.VideoSample, is WriteCommand.AudioSample -> Unit
            }
        }
        queue.addAll(setup)
        queuedBytes = 0L
        videoTsQueue.clear()
        audioTsQueue.clear()
    }

    private fun enqueueFinishLocked() {
        if (!finishQueued) {
            finishQueued = true
            queue.addLast(WriteCommand.Finish)
            queueChanged.signalAll()
        }
    }

    private fun takeFailureNotificationLocked(): Boolean {
        if (notifiedFailure || onWriteFailure == null) return false
        notifiedFailure = true
        return true
    }

    private fun runWriter() {
        var videoTrack = -1
        var audioTrack = -1
        var muxerStarted = false
        var writeErrored = false

        try {
            while (true) {
                val cmd = queueLock.withLock {
                    while (queue.isEmpty()) {
                        try {
                            queueChanged.await()
                        } catch (e: InterruptedException) {
                            // Keep draining until Finish arrives.
                        }
                    }
                    val next = queue.removeFirst()
                    when (next) {
                        is WriteCommand.VideoSample -> {
                            queuedBytes = (queuedBytes - next.data.size.toLong()).coerceAtLeast(0L)
                            if (videoTsQueue.isNotEmpty()) videoTsQueue.removeFirst()
                        }
                        is WriteCommand.AudioSample -> {
                            queuedBytes = (queuedBytes - next.data.size.toLong()).coerceAtLeast(0L)
                            if (audioTsQueue.isNotEmpty()) audioTsQueue.removeFirst()
                        }
                        else -> Unit
                    }
                    next
                }

                when (cmd) {
                    is WriteCommand.AddVideoTrack -> {
                        videoTrack = muxer.addVideoTrack(cmd.mime, width, height, cmd.csd)
                    }
                    is WriteCommand.AddAudioTrack -> {
                        audioTrack = muxer.addAudioTrack(cmd.sampleRate, cmd.channels, cmd.asc)
                    }
                    is WriteCommand.StartMuxer -> {
                        muxer.start()
                        muxerStarted = true
                    }
                    is WriteCommand.VideoSample -> {
                        if (muxerStarted && videoTrack >= 0) {
                            muxer.writeSample(videoTrack, cmd.data, cmd.presentationUs, cmd.isKeyFrame)
                            videoFrames++
                            if (muxer.hasPlayableOutput) hasPlayableOutput = true
                        }
                    }
                    is WriteCommand.AudioSample -> {
                        if (muxerStarted && audioTrack >= 0) {
                            muxer.writeSample(audioTrack, cmd.data, cmd.presentationUs, true)
                            audioFrames++
                            if (muxer.hasPlayableOutput) hasPlayableOutput = true
                        }
                    }
                    is WriteCommand.Finish -> break
                }
            }
        } catch (e: Exception) {
            writeErrored = true
            failed = true
            val notify = queueLock.withLock {
                accepting = false
                dropQueuedSamplesLocked()
                takeFailureNotificationLocked()
            }
            if (notify) {
                onWriteFailure?.invoke()
            }
        } finally {
            var finished = muxerStarted
            try {
                if (muxerStarted) {
                    muxer.stop()
                }
            } catch (e: Exception) {
                finished = false
                failed = true
            } finally {
                if (muxer.hasPlayableOutput) {
                    hasPlayableOutput = true
                }
                runCatching { muxer.release() }
                runCatching { onClose?.invoke() }
                val action = queueLock.withLock {
                    // Only report clean finish if stop() succeeded AND at least one sample was written.
                    writerFinishedCleanly = finished && (!writeErrored || videoFrames > 0 || audioFrames > 0)
                    writerDone = true
                    queueChanged.signalAll()
                    closedAction.also { closedAction = null }
                }
                action?.invoke()
            }
        }
    }

    /**
     * Finalises the file and waits up to [stopTimeoutMs] for the writer thread to finish and close
     * the descriptor. Returns whether the file is closed and can be played.
     *
     * If storage is still stuck past the timeout, returns false with [stopTimedOut] set, without
     * closing the descriptor underneath the writer. The writer still owns the file then: leave it
     * alone until [whenClosed].
     */
    fun stop(): Boolean {
        var needsDirectRelease = false
        var remainingNanos = stopTimeoutMs * 1_000_000L
        queueLock.withLock {
            stopped = true
            accepting = false
            preRollAudio.clear()
            preRollAudioBytes = 0L
            if (writerThread == null) {
                if (!releasedWithoutWriter) {
                    releasedWithoutWriter = true
                    needsDirectRelease = true
                }
                writerDone = true
            } else {
                enqueueFinishLocked()
                while (!writerDone) {
                    if (remainingNanos <= 0L) {
                        stopTimedOut = true
                        break
                    }
                    try {
                        remainingNanos = queueChanged.awaitNanos(remainingNanos)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        stopTimedOut = true
                        break
                    }
                }
            }
        }
        if (needsDirectRelease) {
            runCatching { muxer.release() }
            runCatching { onClose?.invoke() }
            return false
        }
        return !stopTimedOut && closedPlayable
    }

    /** After the file is closed ([stop] in time, else [whenClosed]): whether it can be played. */
    val closedPlayable: Boolean
        get() = queueLock.withLock {
            writerDone && (writerFinishedCleanly || hasPlayableOutput) && (videoFrames > 0 || audioFrames > 0)
        }

    /**
     * Runs [action] once the writer has closed the file: at once if it already has, else later on
     * the writer thread. For a [stop] that timed out.
     */
    fun whenClosed(action: () -> Unit) {
        val closed = queueLock.withLock {
            if (!writerDone) {
                closedAction = action
            }
            writerDone
        }
        if (closed) {
            action()
        }
    }

    private fun MediaTime.toMicroseconds(): Long = if (timescale == 1_000_000) {
        value
    } else {
        val seconds = value / timescale
        val remainder = value % timescale
        seconds * 1_000_000L + remainder * 1_000_000L / timescale
    }

    private companion object {
        const val TAG = "Mp4Recorder"
        val START_CODE = byteArrayOf(0, 0, 0, 1)

        /** Slightly over 2 s so natural 2 s GOPs at full fps are untouched; keeps seek points ~2 s apart at low fps. */
        const val KEY_FRAME_REQUEST_INTERVAL_US = 2_050_000L
        const val KEY_FRAME_REQUEST_COOLDOWN_US = 500_000L

        /** Bounded async queue limits so slow storage cannot backpressure live streaming or OOM. */
        const val DEFAULT_MAX_QUEUE_BYTES = 32L * 1024L * 1024L
        const val DEFAULT_MAX_QUEUE_DURATION_US = 8_000_000L
        const val DEFAULT_STOP_TIMEOUT_MS = 5_000L

        /**
         * How long sound waits for the first picture. Encoders with B-frames need a few seconds for
         * it; the byte limit holds these seconds at the highest audio bitrate there is (320 kbit/s).
         */
        const val VIDEO_WAIT_US = 8_000_000L
        const val PRE_ROLL_AUDIO_MAX_BYTES = 512L * 1024L

        /** Source-clock telemetry cadence (10 Hz) in debug logcat for correlating hard kills. */
        const val SOURCE_PTS_LOG_INTERVAL_US = 100_000L
    }
}

/** What [Mp4Recorder] needs of an MP4 muxer, so its bookkeeping can be tested on the JVM. */
interface Mp4Muxer {
    /** Returns the track index. */
    fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray): Int

    /** Returns the track index. [codecSpecificData] are Annex-B csd-0, csd-1. */
    fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>): Int

    /** Sets clockwise display rotation in degrees (0, 90, 180, 270) before [start]. */
    fun setOrientationHint(degrees: Int) = Unit

    /** True once at least one complete playable fragment is already safely on storage. */
    val hasPlayableOutput: Boolean
        get() = false

    fun start()

    fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean)

    fun stop()

    fun release()
}
