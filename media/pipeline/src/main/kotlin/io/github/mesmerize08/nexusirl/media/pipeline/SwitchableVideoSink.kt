package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig

/**
 * Serializes hand-over between successive [VideoEncoder] instances on one [MediaSink].
 *
 * Each encoder gets an increasing generation id. While a new encoder (generation G+1) is starting
 * up, frames from the old encoder (generation G) keep flowing untouched. The new encoder's
 * SPS/PPS(/VPS) config is held until its first key frame arrives; then, atomically under one lock,
 * the active generation advances to G+1, the new config is emitted, and the new key frame is
 * written. Any late frames still draining from generation G are dropped, so no picture from the
 * old size can ever follow the new header, and video timestamps stay strictly rising.
 */
class SwitchableVideoSink(private val downstream: MediaSink, private val onCutover: (generation: Int) -> Unit = {}) {
    private val lock = Any()
    private var activeGeneration = 0
    private var lastVideoPtsUs: Long? = null
    private val pendingConfigs = HashMap<Int, MpegTsVideoConfig>()

    /** Returns a [MediaSink] bound to [generation] (must increase for each new encoder). */
    fun sinkFor(generation: Int): MediaSink = object : MediaSink {
        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = downstream.setAudioConfig(config, sampleRate)

        override fun setVideoConfig(config: MpegTsVideoConfig) = onVideoConfig(generation, config)

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = downstream.writeAudio(frame, presentationTimeStamp)

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) =
            onVideoFrame(generation, accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
    }

    private fun onVideoConfig(generation: Int, config: MpegTsVideoConfig) {
        synchronized(lock) {
            if (generation < activeGeneration) {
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
                // New encoder preparing to take over: hold its config until its first key frame.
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
        val cutoverTo: Int? = synchronized(lock) {
            if (generation < activeGeneration) {
                return
            }
            if (generation > activeGeneration) {
                // Only cut over on a key frame once the new encoder's parameter sets are ready.
                if (!isSync) {
                    return
                }
                val config = pendingConfigs.remove(generation) ?: return
                activeGeneration = generation
                pendingConfigs.keys.removeAll { it <= generation }
                val pts = monotonicPts(presentationTimeStamp)
                downstream.setVideoConfig(config)
                downstream.writeVideo(accessUnit, pts, decodeTimeStamp, true)
                generation
            } else {
                val ptsUs = toMicros(presentationTimeStamp)
                val last = lastVideoPtsUs
                if (last != null && ptsUs <= last) {
                    return
                }
                lastVideoPtsUs = ptsUs
                downstream.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
                null
            }
        }
        if (cutoverTo != null) {
            onCutover(cutoverTo)
        }
    }

    /** Ensures the cutover key frame's timestamp never moves backwards or collides with the old encoder's last frame. */
    private fun monotonicPts(pts: MediaTime): MediaTime {
        val ptsUs = toMicros(pts)
        val last = lastVideoPtsUs
        val safeUs = if (last != null && ptsUs <= last) last + 1 else ptsUs
        lastVideoPtsUs = safeUs
        return if (safeUs == ptsUs) pts else MediaTime(safeUs, 1_000_000)
    }

    private fun toMicros(time: MediaTime): Long = if (time.timescale == 1_000_000) {
        time.value
    } else {
        (time.seconds * 1_000_000.0).toLong()
    }
}
