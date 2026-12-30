package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig

/**
 * Serializes hand-over between successive [VideoEncoder] instances on one [MediaSink].
 *
 * Each encoder gets an increasing generation id. While a replacement encoder (generation G+1) is
 * warming up alongside the active encoder (generation G), frames from generation G keep flowing
 * untouched. The replacement's SPS/PPS(/VPS) config is held until it delivers a key frame whose
 * timestamp is strictly after the last emitted frame; then, atomically under one lock, the active
 * generation advances to G+1, the new config is emitted, and the new key frame is written at its
 * true timestamp (never duplicating a frame timestamp that generation G already emitted).
 *
 * If generation G+1 delivers a warm key frame at a timestamp already emitted by generation G,
 * [onStaleWarmKeyFrame] is invoked so the caller can pause new frames to generation G and request
 * a fresh key frame from generation G+1 for the next frame tick. Any late frames from older or
 * abandoned generations are dropped.
 */
class SwitchableVideoSink(
    private val downstream: MediaSink,
    private val onStaleWarmKeyFrame: (generation: Int) -> Unit = {},
    private val onCutover: (generation: Int) -> Unit = {},
) {
    private val lock = Any()
    private var activeGeneration = 0
    private var lastVideoPtsUs: Long? = null
    private val pendingConfigs = HashMap<Int, MpegTsVideoConfig>()
    private val warmGenerations = HashSet<Int>()
    private val abandonedGenerations = HashSet<Int>()
    private var stopped = false

    /** Returns a [MediaSink] bound to [generation] (must increase for each new encoder). */
    fun sinkFor(generation: Int): MediaSink = object : MediaSink {
        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = downstream.setAudioConfig(config, sampleRate)

        override fun setVideoConfig(config: MpegTsVideoConfig) = onVideoConfig(generation, config)

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = downstream.writeAudio(frame, presentationTimeStamp)

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) =
            onVideoFrame(generation, accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
    }

    /**
     * Marks [generation] as abandoned so a late config or key frame from it can never cut over.
     * Returns true when [generation] was abandoned before cutover, or false if [generation] had
     * already completed cutover (caller must then keep it instead of rolling back).
     */
    fun abandon(generation: Int): Boolean = synchronized(lock) {
        if (activeGeneration >= generation) {
            return false
        }
        abandonedGenerations.add(generation)
        pendingConfigs.remove(generation)
        warmGenerations.remove(generation)
        true
    }

    /** Stops accepting any further video configs or frames (used when shutting down the stream). */
    fun abandonAll() = synchronized(lock) {
        stopped = true
        pendingConfigs.clear()
        warmGenerations.clear()
    }

    private fun onVideoConfig(generation: Int, config: MpegTsVideoConfig) {
        synchronized(lock) {
            if (stopped || generation < activeGeneration || generation in abandonedGenerations) {
                return
            }
            if (activeGeneration == 0) {
                // Very first encoder before any frames: accept its config immediately (stream start).
                activeGeneration = generation
                downstream.setVideoConfig(config)
                return
            }
            if (generation == activeGeneration) {
                downstream.setVideoConfig(config)
            } else {
                // Replacement preparing to take over: hold its config until its cutover key frame.
                pendingConfigs[generation] = config
            }
        }
    }

    private fun onVideoFrame(
        generation: Int,
        accessUnit: ByteArray,
        presentationTimeStamp: MediaTime,
        decodeTimeStamp: MediaTime?,
        isSync: Boolean,
    ) {
        var cutoverTo: Int? = null
        var needFreshKeyFrame = false
        synchronized(lock) {
            if (stopped || generation < activeGeneration || generation in abandonedGenerations) {
                return@synchronized
            }
            val ptsUs = toMicros(presentationTimeStamp)
            if (generation > activeGeneration) {
                val config = pendingConfigs[generation] ?: return@synchronized
                if (!isSync) {
                    // If this replacement already proved warm and is waiting for a fresh IDR on a
                    // newer timestamp, nudge the caller to request one again if a P-frame slipped in.
                    if (generation in warmGenerations) {
                        needFreshKeyFrame = true
                    }
                    return@synchronized
                }
                val last = lastVideoPtsUs
                if (last != null && ptsUs < last + MIN_FRAME_STEP_US) {
                    // Replacement is warm (delivered valid headers + IDR), but the old encoder
                    // already emitted this frame timestamp. Pause new input to old and take the
                    // replacement's fresh IDR on the next tick instead of emitting duplicate PTS.
                    warmGenerations.add(generation)
                    needFreshKeyFrame = true
                    return@synchronized
                }
                pendingConfigs.remove(generation)
                pendingConfigs.keys.removeAll { it <= generation }
                warmGenerations.removeAll { it <= generation }
                activeGeneration = generation
                lastVideoPtsUs = ptsUs
                downstream.setVideoConfig(config)
                downstream.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, true)
                cutoverTo = generation
            } else {
                val last = lastVideoPtsUs
                if (last != null && ptsUs < last + MIN_FRAME_STEP_US) {
                    return@synchronized
                }
                lastVideoPtsUs = ptsUs
                downstream.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
            }
        }
        if (cutoverTo != null) {
            onCutover(cutoverTo)
        } else if (needFreshKeyFrame) {
            onStaleWarmKeyFrame(generation)
        }
    }

    private fun toMicros(time: MediaTime): Long = if (time.timescale == 1_000_000) {
        time.value
    } else {
        (time.seconds * 1_000_000.0).toLong()
    }

    private companion object {
        /** 1 ms minimum step so RTMP/FLV millisecond timestamps remain strictly monotonic. */
        const val MIN_FRAME_STEP_US = 1_000L
    }
}
