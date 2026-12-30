package io.github.mesmerize08.nexusirl.media.pipeline

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.BufferedAudioClock
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max

/**
 * Microphone capture feeding AAC-LC and Opus encoders (upstream `AudioUnit` + `AudioEncoder`).
 *
 * One source at a time feeds the encoders, like upstream (there is no mixer). PTS are on the
 * monotonic host clock via [AudioRecord.getTimestamp], so they line up with video. Each encoder
 * gets the same samples, cut to its own frame size.
 */
class AudioPipeline(
    private val sampleRate: Int = 48_000,
    /** 1 (mono) or 2 (stereo). */
    val channels: Int = 1,
) {
    private val channelMask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    private var silenceThread: Thread? = null
    private val encoders = CopyOnWriteArrayList<Encoder>()

    @Volatile
    private var running = false

    @Volatile
    private var hardwareLoopRunning = false

    @Volatile
    private var silenceLoopRunning = false

    /** Serialises [switchIngest], [start] and [stop] calls. */
    private val switchLock = Any()

    /**
     * Held while one chunk is gained, measured and fed, so the microphone, silence loop and
     * ingest output never feed at once and a switch takes effect between two chunks.
     */
    private val feedLock = Any()

    /** The ingest audio sent instead of the microphone; written with [feedLock] held. */
    @Volatile
    private var ingestOutput: IngestOutput? = null

    /**
     * When true (a network microphone or silence is selected), hardware capture never feeds and
     * [record] stays closed; if [ingestOutput] is null or ends on its own, [silenceThread] sends
     * silence instead of falling back to the phone's microphone. Guarded by [feedLock].
     */
    @Volatile
    private var suppressHardwareMicrophone = false

    /** Called when an active [IngestOutput] thread ends unexpectedly on its own. */
    @Volatile
    var onIngestOutputEnded: (() -> Unit)? = null

    /** True while the hardware [AudioRecord] is currently open. */
    val isHardwareMicrophoneOpen: Boolean
        get() = record != null

    /** True while an [IngestOutput] thread is currently alive and feeding. */
    val isIngestOutputRunning: Boolean
        get() = ingestOutput?.isAlive == true

    /**
     * Where the chunk fed last ends, from either source (guarded by [feedLock]). Microphone audio
     * before it is cut off, so chunks never overlap and an encoder's own chunking never steps back.
     */
    private val timeline = FeedTimeline(sampleRate)

    /** Hears every chunk queued to an encoder: format, PTS (ns), frames (for tests). */
    @Volatile
    internal var encoderInputListener: ((AudioEncoderFormat, Long, Int) -> Unit)? = null

    @Volatile
    var muted = false

    /** Linear gain applied before encoding (upstream `gainDb`). */
    @Volatile
    var gain = 1.0f

    @Volatile
    private var preferredDevice: android.media.AudioDeviceInfo? = null

    /** Routes capture to [device] (null: system default). Works while recording. */
    fun setPreferredDevice(device: android.media.AudioDeviceInfo?) {
        preferredDevice = device
        record?.setPreferredDevice(device)
    }

    /** False when the microphone could not be opened and silence is sent instead. */
    @Volatile
    var microphoneAvailable = true
        private set

    /** Peak level in dBFS over the latest buffer (upstream level meter), for the UI. */
    @Volatile
    var levelDbfs = -160f
        private set

    /**
     * Starts audio capture. When [openMicrophone] is false (a network microphone is selected),
     * no hardware [AudioRecord] is opened; the silence loop runs as fallback until a hardware
     * microphone is explicitly selected.
     */
    @SuppressLint("MissingPermission")
    fun start(openMicrophone: Boolean = true) {
        synchronized(switchLock) {
            running = true
            if (openMicrophone) {
                synchronized(feedLock) { suppressHardwareMicrophone = false }
                ensureHardwareRunning()
            } else {
                synchronized(feedLock) {
                    suppressHardwareMicrophone = true
                    if (ingestOutput == null) levelDbfs = -160f
                }
                ensureSilenceRunning()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureHardwareRunning() {
        if (captureThread != null) {
            return
        }
        val minimum = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val candidate = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minimum, sampleRate * channels * 2 / 10),
        )
        // No permission, or the microphone is busy: send silence so the stream stays valid (MPEG-TS
        // output needs an audio track, and many RTMP ingests reject video-only streams).
        val microphone = candidate.takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: run {
            candidate.release()
            null
        }
        microphoneAvailable = microphone != null
        microphone?.let { mic -> preferredDevice?.let { mic.setPreferredDevice(it) } }
        this.record = microphone
        if (microphone != null) {
            hardwareLoopRunning = true
            microphone.startRecording()
            captureThread = Thread({ capture(microphone) }, "audio-capture").apply { start() }
        } else {
            ensureSilenceRunning()
        }
    }

    private fun stopHardware() {
        hardwareLoopRunning = false
        captureThread?.join(1_000)
        captureThread = null
        record?.run {
            try {
                stop()
            } catch (_: IllegalStateException) {
                // Already stopped.
            }
            release()
        }
        record = null
    }

    private fun ensureSilenceRunning() {
        if (silenceThread != null) {
            return
        }
        silenceLoopRunning = true
        silenceThread = Thread({ silence() }, "audio-silence").apply { start() }
    }

    private fun stopSilence() {
        silenceLoopRunning = false
        silenceThread?.join(1_000)
        silenceThread = null
    }

    /**
     * Starts a [key] encoder whose output goes to [sink]. An Opus encoder that cannot be
     * created falls back to AAC, so the stream keeps its audio; [sink] then gets the AAC config.
     * Returns the format and bitrate encoded. Throws when AAC fails too.
     */
    fun addEncoder(key: AudioEncoderKey, sink: MediaSink): AudioEncoderKey {
        val encoder = try {
            Encoder(key.format, key.bitrate, sink)
        } catch (e: Exception) {
            if (key.format == AudioEncoderFormat.AAC) {
                throw e
            }
            android.util.Log.w("AudioPipeline", "No ${key.format} encoder, using AAC: $e")
            Encoder(AudioEncoderFormat.AAC, key.bitrate, sink, requested = key)
        }
        encoders.add(encoder)
        return AudioEncoderKey(encoder.format, encoder.bitrate)
    }

    fun removeEncoder(key: AudioEncoderKey) {
        encoders.filter { it.requested == key }.forEach {
            encoders.remove(it)
            it.release()
        }
    }

    /**
     * Sends [source]'s audio to the encoders instead of the microphone (and closes any open
     * hardware [AudioRecord]); null opens and goes back to the hardware microphone. The output for
     * time t is the source's chunk for t - [videoDelayNanos], so it lines up with a picture shown
     * that much after its selection time (the video pipeline's one-frame latch lag). The source
     * must have [channels] channels. [stop] forgets the source.
     *
     * @param videoDelayNanos the VIDEO PIPELINE's frame interval, 1e9 / its fps (the latch lag of
     *   the picture the audio goes with); ignored with a null [source].
     */
    fun useIngestAudio(source: IngestSource?, videoDelayNanos: Long) {
        require(source == null || source.outputChannels == channels) {
            "The ingest source has ${source?.outputChannels} audio channels, the pipeline $channels"
        }
        switchIngest(source, videoDelayNanos, source?.let { it::audioChunk }, holdHardwareOff = source != null)
    }

    /**
     * Sends silence without opening the hardware microphone (used while a network microphone is
     * selected whose source is missing, ended or has another channel count, or when no microphone
     * is selected).
     */
    fun useIngestSilence() {
        switchIngest(null, 0L, null, holdHardwareOff = true)
    }

    /** [useIngestAudio] with any chunk provider (for tests). */
    internal fun useIngestChunks(chunks: ((outputNanos: Long) -> ShortArray?)?, videoDelayNanos: Long = 0) {
        switchIngest(chunks, videoDelayNanos, chunks, holdHardwareOff = chunks != null)
    }

    private fun switchIngest(key: Any?, videoDelayNanos: Long, chunks: ((Long) -> ShortArray?)?, holdHardwareOff: Boolean) {
        synchronized(switchLock) {
            val old = ingestOutput
            val sameOutput = old?.key === key && (old == null || (old.videoDelayNanos == videoDelayNanos && old.isAlive))
            val hardwareReady = !running || holdHardwareOff || captureThread != null || !microphoneAvailable
            if (sameOutput && suppressHardwareMicrophone == holdHardwareOff && hardwareReady) {
                return
            }
            val output = if (key != null && chunks != null) IngestOutput(key, videoDelayNanos, chunks) else null
            if (running) {
                if (holdHardwareOff) {
                    // Ready before the swap so silence covers null sources or a dead output thread.
                    ensureSilenceRunning()
                } else {
                    // Open hardware capture before stopping the old ingest output to avoid a gap.
                    ensureHardwareRunning()
                }
            }
            // Replaced in one step: the old output cannot feed any more, and either the new one
            // feeds next, or silence does (holdHardwareOff), or the hardware microphone does.
            synchronized(feedLock) {
                suppressHardwareMicrophone = holdHardwareOff
                ingestOutput = output
                if (output == null) resetSilentLevel()
            }
            old?.stop()
            if (running) {
                if (holdHardwareOff) {
                    stopHardware()
                } else if (captureThread != null) {
                    stopSilence()
                }
            }
            try {
                output?.start()
            } catch (e: Throwable) {
                // A thread that cannot start (OutOfMemoryError): silence takes over (holdHardwareOff).
                synchronized(feedLock) {
                    if (ingestOutput === output) {
                        ingestOutput = null
                        resetSilentLevel()
                    }
                }
                throw e
            }
        }
    }

    /** Silence does not measure: do not leave a source's level up (feedLock held). */
    private fun resetSilentLevel() {
        if (suppressHardwareMicrophone || !microphoneAvailable) levelDbfs = -160f
    }

    private fun framesToNanos(frames: Int) = frames * 1_000_000_000L / sampleRate

    fun stop() {
        synchronized(switchLock) {
            running = false
            val old = ingestOutput
            synchronized(feedLock) {
                ingestOutput = null
                suppressHardwareMicrophone = false
            }
            old?.stop()
            stopHardware()
            stopSilence()
            encoders.forEach { it.release() }
            encoders.clear()
        }
    }

    private fun capture(record: AudioRecord) {
        val chunkFrames = 1024
        val pcm = ShortArray(chunkFrames * channels)
        val timestamp = AudioTimestamp()
        var framesRead = 0L
        val clock = MicrophoneClock(sampleRate) { android.util.Log.i(TAG, it) }
        var windowStart = System.nanoTime()
        var windowFrames = 0L
        while (running && hardwareLoopRunning) {
            val read = record.read(pcm, 0, pcm.size)
            if (read < 0) {
                // E.g. ERROR_DEAD_OBJECT after the audio device went away: don't spin.
                Thread.sleep(20)
                continue
            }
            if (read == 0) {
                continue
            }
            val frames = read / channels
            val pts = clock.next(presentationTimeNanos(record, timestamp, framesRead), frames)
            framesRead += frames
            windowFrames += frames
            val now = System.nanoTime()
            if (now - windowStart >= 1_000_000_000) {
                val dropped = encoders.joinToString { "${it.format} ${it.droppedChunks}" }
                android.util.Log.d(
                    "AudioPipeline",
                    "Captured ${windowFrames * 1_000_000_000L / (now - windowStart)} frames/s, dropped chunks $dropped",
                )
                windowStart = now
                windowFrames = 0
            }
            feedFromMicrophone(pcm, read, pts, measure = true, isSilence = false)
        }
    }

    /**
     * Feeds a microphone chunk (or silence), unless ingest audio is sent instead. Hardware capture
     * never feeds while [suppressHardwareMicrophone] is true. The frames before the end of the
     * chunk fed last are cut off (a chunk entirely before it is skipped), so chunks never overlap:
     * after ingest audio, and when the microphone's time was re-anchored back on its clock.
     */
    private fun feedFromMicrophone(pcm: ShortArray, count: Int, pts: Long, measure: Boolean, isSilence: Boolean) {
        synchronized(feedLock) {
            if (ingestOutput != null) {
                return
            }
            if (!isSilence && suppressHardwareMicrophone) {
                return
            }
            if (isSilence && !suppressHardwareMicrophone && microphoneAvailable) {
                return
            }
            var samples = pcm
            var sampleCount = count
            var start = pts
            val frames = count / channels
            val cut = timeline.framesToCut(pts, frames)
            if (cut >= frames) {
                return
            }
            if (cut > 0) {
                samples = pcm.copyOfRange(cut * channels, count)
                sampleCount = samples.size
                start = pts + framesToNanos(cut)
            }
            if (measure) {
                applyGainAndMeasure(samples, sampleCount)
            }
            encoders.forEach { it.feed(samples, sampleCount, start) }
            timeline.fed(start, sampleCount / channels)
        }
    }

    private companion object {
        const val TAG = "AudioPipeline"

        /** Ingest output: frames per chunk (spec §5). */
        const val INGEST_CHUNK_FRAMES = 1024

        /** Ingest output: further behind schedule than this, the missed ticks are skipped. */
        const val INGEST_MAX_BEHIND_NANOS = 100_000_000L

        /** How long a feed waits for an encoder input buffer before its chunk waits in the backlog. */
        const val INPUT_TIMEOUT_US = 10_000L

        /** Chunks an encoder's backlog holds (about half a second) before the oldest is dropped. */
        const val MAX_WAITING_CHUNKS = 24
    }

    /**
     * Sends an ingest source's audio: a thread ("audio-ingest") that ticks every 1024 frames on an
     * absolute schedule of the host clock, takes each PTS from a [BufferedAudioClock] grid
     * (upstream `BufferedAudio.output()`) that follows the schedule ([IngestOutputSchedule]), and
     * feeds the chunk for that PTS minus [videoDelayNanos], or silence, through the microphone's
     * path (gain, mute, level meter). A tick that would start before the end of the chunk fed last
     * (a step back of the grid) is skipped. Nothing thrown escapes the thread; when it ends on its
     * own the microphone takes over.
     */
    private inner class IngestOutput(val key: Any, val videoDelayNanos: Long, private val chunks: (Long) -> ShortArray?) {
        private val thread = Thread({ run() }, "audio-ingest")

        @Volatile
        private var active = true

        fun start() = thread.start()

        fun stop() {
            active = false
            if (Thread.currentThread() !== thread) {
                thread.join(1_000)
            }
        }

        val isAlive: Boolean get() = thread.isAlive

        private fun run() {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                loop()
            } catch (e: Throwable) {
                // Nothing may escape this thread.
                android.util.Log.e(TAG, "Ingest audio output stopped", e)
            } finally {
                // Ended on its own (a failure): silence takes over at once while hardware stays closed.
                var endedUnexpectedly = false
                synchronized(feedLock) {
                    if (ingestOutput === this) {
                        ingestOutput = null
                        resetSilentLevel()
                        endedUnexpectedly = active
                    }
                }
                if (endedUnexpectedly) {
                    onIngestOutputEnded?.invoke()
                }
            }
        }

        private fun loop() {
            val schedule = IngestOutputSchedule(sampleRate, INGEST_CHUNK_FRAMES, INGEST_MAX_BEHIND_NANOS) { android.util.Log.i(TAG, it) }
            val pcm = ShortArray(INGEST_CHUNK_FRAMES * channels)
            var failures = 0
            while (active) {
                val pts = schedule.next(System.nanoTime())
                val chunk = try {
                    chunks(pts - videoDelayNanos)
                } catch (e: Exception) {
                    if (failures++ == 0) android.util.Log.w(TAG, "Ingest audio chunk failed, sending silence", e)
                    null
                }
                // Copied: gain and mute must not change the source's own buffer.
                val count = chunk?.let { minOf(it.size, pcm.size) } ?: 0
                chunk?.let { System.arraycopy(it, 0, pcm, 0, count) }
                pcm.fill(0, count, pcm.size)
                feed(pts, pcm)
                val wait = schedule.nextTickNanos() - System.nanoTime()
                if (wait > 0) {
                    Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                }
            }
        }

        private fun feed(pts: Long, pcm: ShortArray) {
            synchronized(feedLock) {
                // A grid PTS within a microsecond of the end is its rounding, not an overlap.
                if (ingestOutput !== this || pts + 1_000 < timeline.endNanos) {
                    return
                }
                applyGainAndMeasure(pcm, pcm.size)
                encoders.forEach { it.feed(pcm, pcm.size, pts) }
                timeline.fed(pts, INGEST_CHUNK_FRAMES)
            }
        }
    }

    /** Silence in real time on the host clock, for when no hardware microphone is active. */
    private fun silence() {
        val chunkFrames = 1024
        val chunkNanos = chunkFrames * 1_000_000_000L / sampleRate
        val pcm = ShortArray(chunkFrames * channels)
        val start = System.nanoTime()
        var chunks = 0L
        while (running && silenceLoopRunning) {
            val pts = start + chunks * chunkNanos
            val wait = pts + chunkNanos - System.nanoTime()
            if (wait > 0) {
                Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
            chunks++
            feedFromMicrophone(pcm, pcm.size, pts, measure = false, isSilence = true)
        }
    }

    /** PTS of the first frame of the next read, from AudioRecord's monotonic timestamp. */
    private fun presentationTimeNanos(record: AudioRecord, timestamp: AudioTimestamp, framesRead: Long): Long =
        if (record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
            timestamp.nanoTime + (framesRead - timestamp.framePosition) * 1_000_000_000L / sampleRate
        } else {
            // Fallback: the buffer just read ends roughly now.
            System.nanoTime() - 1024L * 1_000_000_000L / sampleRate
        }

    private fun applyGainAndMeasure(pcm: ShortArray, count: Int) {
        var peak = 0
        val gain = this.gain
        val muted = this.muted
        for (i in 0 until count) {
            val value = if (muted) 0 else (pcm[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = value.toShort()
            peak = max(peak, abs(value))
        }
        levelDbfs = if (peak == 0) -160f else (20 * log10(peak / 32768.0)).toFloat()
    }

    /** One MediaCodec encoder with its output thread, fed from the capture thread. */
    private inner class Encoder(
        val format: AudioEncoderFormat,
        private val requestedBitrate: Int,
        private val sink: MediaSink,
        /** What the consumers asked for ([format] differs after a fallback to AAC). */
        val requested: AudioEncoderKey = AudioEncoderKey(format, requestedBitrate),
    ) {
        private val rechunker = PcmRechunker(channels, format.framesPerChunk, sampleRate)
        private val codec: MediaCodec
        private val outputThread: Thread

        @Volatile
        private var released = false

        /** Chunks waiting for an input buffer (guarded by this encoder's lock, like the codec input). */
        private val backlog = ChunkBacklog(MAX_WAITING_CHUNKS)

        /** Chunks dropped because the codec took none for too long (read by the capture log, unlocked). */
        val droppedChunks: Int get() = backlog.dropped

        /** What the codec can take, like upstream's clamp to the applicable encode bitrates. */
        val bitrate: Int

        init {
            // Opus: c2.android.opus.encoder, on every phone since Android 10.
            val codec = MediaCodec.createEncoderByType(format.mimeType)
            this.codec = codec
            // Everything after creation can fail (configure, start, the sink, the thread): the
            // codec is released then, or it leaks until the process ends.
            val (bitrate, thread) = try {
                val bitrate = configure(codec)
                // The muxers build the OpusHead / AudioSpecificConfig from this, so the encoder's
                // own codec config buffers are not needed.
                sink.setAudioConfig(format.config(sampleRate, channels), sampleRate)
                bitrate to Thread({ drain() }, "audio-encoder-$format").apply { start() }
            } catch (e: Throwable) {
                // Throwable: a thread that cannot start throws OutOfMemoryError.
                codec.release()
                throw e
            }
            this.bitrate = bitrate
            outputThread = thread
        }

        /** Configures and starts [codec]; returns the bitrate it got. */
        private fun configure(codec: MediaCodec): Int {
            val supported = try {
                codec.codecInfo.getCapabilitiesForType(format.mimeType).audioCapabilities?.bitrateRange?.let { it.lower..it.upper }
            } catch (e: IllegalArgumentException) {
                null
            }
            val bitrate = format.bitrate(requestedBitrate, channels, supported)
            val mediaFormat = MediaFormat.createAudioFormat(format.mimeType, sampleRate, channels).apply {
                if (format == AudioEncoderFormat.AAC) {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, format.framesPerChunk * channels * 2 * 4)
            }
            codec.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            return bitrate
        }

        /** Capture thread. The lock keeps [release] from freeing buffers being filled. */
        fun feed(pcm: ShortArray, count: Int, ptsNanos: Long) {
            synchronized(this) {
                if (released) {
                    return
                }
                try {
                    rechunker.append(pcm, count, ptsNanos) { chunk, pts -> queue(chunk, pts) }
                } catch (e: IllegalStateException) {
                    // The codec failed; it is released with the pipeline.
                }
            }
        }

        /**
         * Queues [chunk] after the chunks still waiting. Only the first input buffer is waited for,
         * a little: a codec backed up keeps them waiting in the [backlog] rather than block the
         * feeding thread, and gets them, in order, from the next feed on.
         */
        private fun queue(chunk: ShortArray, ptsNanos: Long) {
            var timeoutUs = INPUT_TIMEOUT_US
            backlog.offer(chunk, ptsNanos) { pcm, pts ->
                val inputIndex = codec.dequeueInputBuffer(timeoutUs)
                timeoutUs = 0
                inputIndex >= 0 && queue(inputIndex, pcm, pts)
            }
        }

        /** Fills input buffer [inputIndex] with [chunk]; false when the codec gives no buffer for it. */
        private fun queue(inputIndex: Int, chunk: ShortArray, ptsNanos: Long): Boolean {
            val buffer = codec.getInputBuffer(inputIndex) ?: return false
            buffer.clear()
            // PCM must be in native (little-endian) order; ByteBuffer defaults to big-endian.
            buffer.order(java.nio.ByteOrder.nativeOrder())
            buffer.asShortBuffer().put(chunk)
            codec.queueInputBuffer(inputIndex, 0, chunk.size * 2, ptsNanos / 1000, 0)
            encoderInputListener?.invoke(format, ptsNanos, chunk.size / channels)
            return true
        }

        private fun drain() {
            val info = MediaCodec.BufferInfo()
            while (!released) {
                val index = try {
                    codec.dequeueOutputBuffer(info, 10_000)
                } catch (e: IllegalStateException) {
                    return
                }
                if (index < 0) {
                    continue
                }
                // Copied out and handed back before the sink gets it: a sink stuck on a stalled
                // connection must not hold the codec, which [release] frees after a second.
                val data = try {
                    val buffer = codec.getOutputBuffer(index)
                    val copy = if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        ByteArray(info.size).also {
                            buffer.position(info.offset)
                            buffer.get(it)
                        }
                    } else {
                        null
                    }
                    codec.releaseOutputBuffer(index, false)
                    copy
                } catch (e: IllegalStateException) {
                    return // Released meanwhile.
                }
                data?.let { sink.writeAudio(it, MediaTime(info.presentationTimeUs, 1_000_000)) }
            }
        }

        fun release() {
            synchronized(this) {
                released = true
            }
            outputThread.join(1_000)
            try {
                codec.stop()
            } catch (e: IllegalStateException) {
                // Already stopped.
            }
            codec.release()
        }
    }
}
