// Recording to MP4 (upstream Moblin/Media/HaishinKit/Media/Recorder.swift on AVAssetWriter).
package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaFormat
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.io.FileDescriptor

/**
 * A [MediaSink] that writes a crash-safe fragmented MP4 file.
 *
 * The muxer starts once both track formats are known (or video-only if an unsupported audio codec
 * arrives); samples before that are dropped, and video starts at the first key frame (audio from
 * then on), so the file always begins decodable. Encoder output is Annex-B, which the muxer
 * converts to length-prefixed MP4 samples for H.264 and H.265. Called from the audio and video
 * encoder threads.
 */
class Mp4Recorder internal constructor(
    private val muxer: Mp4Muxer,
    private val width: Int,
    private val height: Int,
    /** Video from an encoder with B-frames: in decode order, so presentation times go back and forth. */
    private val reorderedVideo: Boolean = false,
    /** Called once (off the lock) if a write fails mid-recording (e.g. storage full). */
    private val onWriteFailure: (() -> Unit)? = null,
    /** Called (off the lock) when >2 s elapses without a keyframe (e.g. low-fps capture). */
    private val onRequestKeyFrame: (() -> Unit)? = null,
) : MediaSink {
    constructor(
        fileDescriptor: FileDescriptor,
        width: Int,
        height: Int,
        reorderedVideo: Boolean = false,
        onWriteFailure: (() -> Unit)? = null,
        onRequestKeyFrame: (() -> Unit)? = null,
    ) : this(FragmentedMp4Muxer(fileDescriptor), width, height, reorderedVideo, onWriteFailure, onRequestKeyFrame)

    private val lock = Any()

    /** Adds the track to the muxer, once both are known. */
    private var audioFormat: (() -> Int)? = null
    private var audioSkipped = false
    private var videoFormat: (() -> Int)? = null
    private var audioTrack = -1
    private var videoTrack = -1
    private var started = false
    private var stopped = false
    private var notifiedFailure = false

    private var gotKeyFrame = false
    private var firstVideoUs = Long.MAX_VALUE
    private var lastVideoUs = Long.MIN_VALUE
    private var lastKeyFrameUs = Long.MIN_VALUE
    private var lastKeyFrameRequestUs = Long.MIN_VALUE
    private var lastAudioUs = Long.MIN_VALUE

    /** A write or finalising failed (e.g. storage full): the file ends early, or cannot be played. */
    @Volatile
    var failed = false
        private set

    /** Video frames written, for the UI and tests. */
    @Volatile
    var videoFrames = 0L
        private set

    override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) {
        if (config.isOpus) {
            // Recordings get their own AAC encoder, even next to an Opus stream (SharedAudio);
            // should Opus arrive anyway, keep a video-only file rather than fail.
            synchronized(lock) {
                if (audioFormat == null && !audioSkipped) {
                    audioSkipped = true
                    maybeStart()
                }
            }
            return
        }
        val audioSpecificConfig = config.encode()
        val format = { muxer.addAudioTrack(sampleRate, config.channels, audioSpecificConfig) }
        synchronized(lock) {
            if (audioFormat == null && !audioSkipped) {
                audioFormat = format
                maybeStart()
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
        val format = { muxer.addVideoTrack(mime, width, height, csd) }
        synchronized(lock) {
            if (videoFormat == null) {
                videoFormat = format
                maybeStart()
            }
        }
    }

    private fun maybeStart() {
        val audio = audioFormat
        val video = videoFormat ?: return
        if (started || stopped || (audio == null && !audioSkipped)) {
            return
        }
        videoTrack = video()
        if (audio != null) {
            audioTrack = audio()
        }
        muxer.start()
        started = true
    }

    override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) {
        val us = presentationTimeStamp.toMicroseconds()
        var notify = false
        synchronized(lock) {
            // Audio starts with the first video key frame so both tracks begin together. Audio
            // captured just before it can arrive after it: drop that too, or the file starts with
            // audio and the video a few milliseconds in.
            if (!started || stopped || audioTrack < 0 || !gotKeyFrame || us < firstVideoUs || us <= lastAudioUs) {
                return
            }
            lastAudioUs = us
            if (!write(audioTrack, frame, us, false)) {
                notify = takeFailureNotification()
            }
        }
        if (notify) {
            onWriteFailure?.invoke()
        }
    }

    override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
        val us = presentationTimeStamp.toMicroseconds()
        var notify = false
        var requestKey = false
        synchronized(lock) {
            if (!started || stopped || (!reorderedVideo && us <= lastVideoUs) || (gotKeyFrame && us < firstVideoUs)) {
                return
            }
            if (!gotKeyFrame) {
                if (!isSync) {
                    return
                }
                gotKeyFrame = true
                firstVideoUs = us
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
            if (write(videoTrack, accessUnit, us, isSync)) {
                videoFrames++
            } else {
                notify = takeFailureNotification()
            }
        }
        if (requestKey && !notify) {
            onRequestKeyFrame?.invoke()
        }
        if (notify) {
            onWriteFailure?.invoke()
        }
    }

    private fun takeFailureNotification(): Boolean {
        if (notifiedFailure || onWriteFailure == null) return false
        notifiedFailure = true
        return true
    }

    private fun write(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean): Boolean = try {
        muxer.writeSample(track, data, presentationUs, isKeyFrame)
        true
    } catch (e: Exception) {
        // Muxer failed (e.g. storage full); stop writing.
        stopped = true
        failed = true
        false
    }

    /**
     * Finalises the file and releases the muxer. Returns true when it holds playable video: also
     * after a failed write ([failed]), as long as finalising worked or complete fragments were
     * already flushed, so the video up to the failure is kept.
     */
    fun stop(): Boolean = synchronized(lock) {
        stopped = true
        var finished = started
        try {
            if (started) {
                muxer.stop()
            }
        } catch (e: Exception) {
            finished = false
            failed = true
        } finally {
            muxer.release()
        }
        (finished || muxer.hasPlayableOutput) && videoFrames > 0
    }

    private fun MediaTime.toMicroseconds(): Long = if (timescale == 1_000_000) {
        value
    } else {
        val seconds = value / timescale
        val remainder = value % timescale
        seconds * 1_000_000L + remainder * 1_000_000L / timescale
    }

    private companion object {
        val START_CODE = byteArrayOf(0, 0, 0, 1)

        /** Slightly over 2 s so natural 2 s GOPs at full fps are untouched; keeps fragments ~2 s at low fps. */
        const val KEY_FRAME_REQUEST_INTERVAL_US = 2_050_000L
        const val KEY_FRAME_REQUEST_COOLDOWN_US = 500_000L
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
