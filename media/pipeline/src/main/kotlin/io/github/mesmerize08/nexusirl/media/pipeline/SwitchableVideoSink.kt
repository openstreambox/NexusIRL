package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig

/**
 * Serializes hand-over between successive [VideoEncoder] instances on one [MediaSink].
 *
 * Each encoder gets an increasing generation id; the first one is live from the start. A
 * replacement encoder (generation G+1) takes over with a key frame, and only once all its
 * parameter sets are there: from its config buffers, in any number and order, or inside the key
 * frame. Then, under one lock, G+1 becomes the live generation, its config is written and its key
 * frame follows. A replacement's config is never written before that.
 *
 * Both encoders are fed the whole time, and a new encoder needs a moment for its first key frame.
 * So that its timestamp is not used up by then, the live encoder's output is held back from
 * [beginHandover] on, each frame for at most [HOLD_NANOS]. At the key frame the held frames
 * before it are written and the rest, which it replaces, are dropped: no frame is missing and no
 * timestamp is written twice. A key frame that is still too late asks for another one
 * ([requestKeyFrame]) and lengthens the hold to [MAX_HOLD_NANOS]. If the hand-over fails,
 * [abandon] writes everything held.
 */
class SwitchableVideoSink(
    private val downstream: MediaSink,
    private val hevc: Boolean = false,
    private val clock: HostClock = HostClock.system,
    private val requestKeyFrame: (generation: Int) -> Unit = {},
    private val onCutover: (generation: Int) -> Unit = {},
) {
    /** How a hand-over ended, see [abandon]. */
    enum class Handover {
        /** The replacement is live and cannot be rolled back. */
        CUT_OVER,

        /** The replacement never delivered all its parameter sets and a key frame. */
        NOT_READY,

        /** The replacement works, but none of its key frames came in time. */
        LATE,

        /** The live encoder went without frames for long as well, which says nothing about the replacement. */
        NO_FRAMES,
    }

    /** Output of the live encoder waiting for the hand-over to be decided. */
    private class Held(val arrivedNanos: Long, val ptsUs: Long?, val write: () -> Unit)

    /** A replacement on its way to take over. */
    private inner class Candidate {
        val parameterSets = ParameterSets(hevc)
        var hadKeyFrame = false
        var requestedAtNanos: Long? = null
    }

    private val lock = Any()
    private var activeGeneration = 0
    private var lastVideoPtsUs: Long? = null
    private val activeParameterSets = ParameterSets(hevc)
    private var activeConfigSent = false
    private var activeStarted = false
    private val candidates = HashMap<Int, Candidate>()
    private val abandonedGenerations = HashSet<Int>()
    private val held = ArrayDeque<Held>()
    private var holding = false
    private var holdNanos = HOLD_NANOS
    private var lastLiveNanos = 0L
    private var longestPauseNanos = 0L
    private var stopped = false

    /** Returns a [MediaSink] bound to [generation] (must increase for each new encoder). */
    fun sinkFor(generation: Int): MediaSink {
        synchronized(lock) {
            if (activeGeneration == 0) {
                activeGeneration = generation
            }
        }
        return object : MediaSink {
            override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = downstream.setAudioConfig(config, sampleRate)

            override fun setVideoConfig(config: MpegTsVideoConfig) = onVideoConfig(generation, config)

            override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) =
                downstream.writeAudio(frame, presentationTimeStamp)

            override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) =
                onVideoFrame(generation, accessUnit, presentationTimeStamp, decodeTimeStamp, isSync)
        }
    }

    /** Starts holding the live encoder's output back; call before the replacement gets frames. */
    fun beginHandover() = synchronized(lock) {
        if (!stopped) {
            holding = true
            holdNanos = HOLD_NANOS
            lastLiveNanos = clock.nanoTime()
            longestPauseNanos = 0
        }
    }

    /**
     * Writes held frames whose time is up. Needed besides the check on every arrival, as an encoder
     * over its data rate gets no frames, and so delivers none, for up to a second.
     */
    fun releaseOverdue() = synchronized(lock) { releaseOverdueLocked() }

    /**
     * Ends the hand-over to [generation] unless it already happened: nothing from it is written any
     * more, and everything held is.
     */
    fun abandon(generation: Int): Handover = synchronized(lock) {
        if (activeGeneration >= generation) {
            return Handover.CUT_OVER
        }
        abandonedGenerations.add(generation)
        val candidate = candidates.remove(generation)
        if (holding) {
            notePauseLocked()
        }
        endHoldLocked()
        when {
            candidate != null && candidate.hadKeyFrame && candidate.parameterSets.isComplete -> Handover.LATE
            longestPauseNanos >= LONG_PAUSE_NANOS -> Handover.NO_FRAMES
            else -> Handover.NOT_READY
        }
    }

    /** Stops accepting any further video configs or frames (used when shutting down the stream). */
    fun abandonAll() = synchronized(lock) {
        stopped = true
        candidates.clear()
        held.clear()
    }

    private fun onVideoConfig(generation: Int, config: MpegTsVideoConfig) {
        synchronized(lock) {
            if (stopped || generation < activeGeneration || generation in abandonedGenerations) {
                return
            }
            if (generation > activeGeneration) {
                candidateLocked(generation).parameterSets.add(config)
                return
            }
            activeParameterSets.add(config)
            // The first config waits for the rest of it, at most until the first frame.
            if (activeParameterSets.isComplete || activeStarted) {
                sendActiveConfigLocked()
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
        var cutover = false
        var needKeyFrame = false
        synchronized(lock) {
            if (stopped || generation < activeGeneration || generation in abandonedGenerations) {
                return
            }
            val ptsUs = toMicros(presentationTimeStamp)
            val write = { downstream.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, isSync) }
            if (generation == activeGeneration) {
                prepareActiveConfigLocked(accessUnit, isSync)
                emitLocked(ptsUs, write)
                return
            }
            releaseOverdueLocked()
            val candidate = candidateLocked(generation)
            if (isSync) {
                candidate.hadKeyFrame = true
                if (!candidate.parameterSets.isComplete) {
                    candidate.parameterSets.addInline(accessUnit)
                }
            }
            if (isSync && candidate.parameterSets.isComplete && isAfterLastLocked(ptsUs)) {
                cutOverLocked(generation, candidate, ptsUs, write)
                cutover = true
            } else {
                if (isSync && candidate.parameterSets.isComplete) {
                    holdNanos = MAX_HOLD_NANOS
                }
                // Not with every frame: a key frame takes a while to come out, and each is large.
                val now = clock.nanoTime()
                val requestedAt = candidate.requestedAtNanos
                if (requestedAt == null || now - requestedAt >= KEY_FRAME_REQUEST_INTERVAL_NANOS) {
                    candidate.requestedAtNanos = now
                    needKeyFrame = true
                }
            }
        }
        if (cutover) {
            onCutover(generation)
        } else if (needKeyFrame) {
            requestKeyFrame(generation)
        }
    }

    private fun candidateLocked(generation: Int) = candidates.getOrPut(generation) { Candidate() }

    private fun cutOverLocked(generation: Int, candidate: Candidate, ptsUs: Long, write: () -> Unit) {
        while (held.isNotEmpty() && held.first().ptsUs.let { it == null || it + MIN_FRAME_STEP_US <= ptsUs }) {
            writeLocked(held.removeFirst())
        }
        held.clear()
        holding = false
        candidates.keys.removeAll { it <= generation }
        activeGeneration = generation
        activeParameterSets.add(candidate.parameterSets.config)
        activeStarted = true
        activeConfigSent = true
        lastVideoPtsUs = ptsUs
        downstream.setVideoConfig(candidate.parameterSets.config)
        write()
    }

    /** Makes sure the live encoder's config is written before its first frame, as far as it is known. */
    private fun prepareActiveConfigLocked(accessUnit: ByteArray, isSync: Boolean) {
        if (isSync && !activeParameterSets.isComplete) {
            activeParameterSets.addInline(accessUnit)
            if (activeParameterSets.isComplete) {
                sendActiveConfigLocked()
            }
        }
        if (!activeStarted) {
            activeStarted = true
            if (!activeConfigSent && !activeParameterSets.isEmpty) {
                sendActiveConfigLocked()
            }
        }
    }

    private fun sendActiveConfigLocked() {
        activeConfigSent = true
        val config = activeParameterSets.config
        emitLocked(null) { downstream.setVideoConfig(config) }
    }

    /** Writes the live encoder's output, or holds it back during a hand-over. */
    private fun emitLocked(ptsUs: Long?, write: () -> Unit) {
        val item = Held(clock.nanoTime(), ptsUs, write)
        if (holding) {
            if (ptsUs != null) {
                notePauseLocked()
            }
            held.addLast(item)
            releaseOverdueLocked()
        } else {
            writeLocked(item)
        }
    }

    private fun notePauseLocked() {
        val now = clock.nanoTime()
        longestPauseNanos = maxOf(longestPauseNanos, now - lastLiveNanos)
        lastLiveNanos = now
    }

    private fun releaseOverdueLocked() {
        val now = clock.nanoTime()
        while (held.isNotEmpty() && now - held.first().arrivedNanos >= holdNanos) {
            writeLocked(held.removeFirst())
        }
    }

    private fun endHoldLocked() {
        holding = false
        while (held.isNotEmpty()) {
            writeLocked(held.removeFirst())
        }
    }

    private fun writeLocked(item: Held) {
        if (item.ptsUs != null) {
            if (!isAfterLastLocked(item.ptsUs)) {
                return
            }
            lastVideoPtsUs = item.ptsUs
        }
        item.write()
    }

    private fun isAfterLastLocked(ptsUs: Long): Boolean = lastVideoPtsUs.let { it == null || ptsUs >= it + MIN_FRAME_STEP_US }

    private fun toMicros(time: MediaTime): Long = if (time.timescale == 1_000_000) {
        time.value
    } else {
        (time.seconds * 1_000_000.0).toLong()
    }

    internal companion object {
        /** 1 ms minimum step so RTMP/FLV millisecond timestamps remain strictly monotonic. */
        const val MIN_FRAME_STEP_US = 1_000L

        /** Longer than a new encoder usually takes for its first key frame. */
        const val HOLD_NANOS = 200_000_000L

        /** For encoders slower than that; more would eat into the receiver's buffer. */
        const val MAX_HOLD_NANOS = 500_000_000L

        /** Pause in the live encoder's output, as while a camera is slow to open, that ends without a verdict. */
        const val LONG_PAUSE_NANOS = 1_000_000_000L

        const val KEY_FRAME_REQUEST_INTERVAL_NANOS = 250_000_000L
    }
}
