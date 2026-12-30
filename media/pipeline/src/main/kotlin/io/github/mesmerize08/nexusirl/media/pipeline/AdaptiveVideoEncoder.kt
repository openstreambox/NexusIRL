package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaCodec
import android.media.MediaFormat
import io.github.mesmerize08.nexusirl.core.clock.HostClock
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages the stream's [VideoEncoder] on a [VideoPipeline], switching to a new encoder when
 * [AdaptiveResolution] chooses a smaller or larger size.
 *
 * When [VideoEncoderSettings.adaptiveResolution] is false, this wraps a single [VideoEncoder]
 * with no extra threads and never switches. When enabled, a single background thread prepares each
 * replacement encoder and attaches it alongside the current encoder so the pipeline feeds both.
 * The old encoder stays active (keeping output, bitrate, and frame callback) until the replacement
 * delivers all its parameter sets and a key frame through [SwitchableVideoSink]. Only after cutover
 * is the replacement published and the old encoder detached and released. If cutover does not
 * happen within [cutoverTimeoutMs] (default 2 s), the replacement generation is abandoned, detached
 * and released, and the working encoder continues without a gap. That size is marked failed, or
 * only put off for a while if the replacement worked and just came too late.
 *
 * Codec calls may hang. No call here waits for one without limit, and no replacement is started
 * while [EncoderCleanup] still has an encoder to release, so the stream never has more than two.
 *
 * Any other encoder attached to the same [VideoPipeline] (such as MP4 recording) keeps its own
 * encoder and full canvas resolution untouched.
 */
class AdaptiveVideoEncoder private constructor(
    private val settings: VideoEncoderSettings,
    private val host: Host,
    private val sizeLimits: EncoderSizeLimits?,
    private val onResolutionChanged: (VideoSize) -> Unit,
    downstream: MediaSink,
    private val clock: HostClock = HostClock.system,
    private val cutoverTimeoutMs: Long = DEFAULT_CUTOVER_TIMEOUT_MS,
    private val initialRetryBackoffNanos: Long = DEFAULT_INITIAL_RETRY_BACKOFF_NANOS,
) {
    internal interface ManagedEncoder {
        val info: VideoEncoderInfo?
        val width: Int
        val height: Int
        val currentBitrate: Long
        val appliedBitrate: Long
        val stillPicture: Boolean
        val encodedFrames: Long
        val limitedFrames: Long
        var onFrameTimestamp: ((Long) -> Unit)?

        fun setBitrate(bitrate: Long)

        fun requestKeyFrame()
    }

    internal interface Host {
        val cleanup: EncoderCleanup

        fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder?

        /** Throws when the encoder cannot be made, null when that takes too long or codecs are short just now. */
        fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder?

        /** False if [encoder] is not attached in time; it still has to be given to [stop]. */
        fun attach(encoder: ManagedEncoder): Boolean

        /** Detaches and releases [encoder]; false if that is not finished yet ([cleanup]). */
        fun stop(encoder: ManagedEncoder): Boolean
    }

    /** A size to try again from [retryAtNanos] on, and how long to wait should it fail once more. */
    private class Postponed(val retryAtNanos: Long, val nextBackoffNanos: Long)

    private val configuredSize = VideoSize(settings.width, settings.height)
    private val thresholds = AdaptiveResolutionThresholds.fromFactor(settings.adaptiveResolutionThresholdsFactor)
    private val adaptiveResolution = AdaptiveResolution()

    /**
     * Guards encoder publication, bitrate updates, failure/backoff tables, and stop state.
     * Never held across blocking host calls (codec creation, GL attach/detach, cutover wait) so
     * the GL thread can never deadlock against it.
     */
    private val stateLock = Any()

    private val switchSink = if (settings.adaptiveResolution) {
        SwitchableVideoSink(
            downstream = downstream,
            hevc = settings.hevc,
            clock = clock,
            requestKeyFrame = { generation -> requestReplacementKeyFrame(generation) },
            onCutover = { generation -> onSinkCutover(generation) },
        )
    } else {
        null
    }
    private val switchExecutor = if (settings.adaptiveResolution) {
        Executors.newSingleThreadExecutor { Thread(it, "video-encoder-switch") }
    } else {
        null
    }
    private val nextGeneration = AtomicInteger(1)

    // Guarded by [stateLock].
    private val failedSizes = HashSet<VideoSize>()
    private val postponedSizes = HashMap<VideoSize, Postponed>()
    private var attachRetryAtNanos = 0L
    private var attachBackoffNanos = initialRetryBackoffNanos
    private var requestedBitrate: Long = settings.bitrate
    private var activeEncoder: ManagedEncoder? = null
    private var pendingEncoder: ManagedEncoder? = null
    private var pendingGeneration = 0
    private var pendingCutoverLatch: CountDownLatch? = null
    private var desiredSize: VideoSize = configuredSize
    private var stopped = false

    @Volatile
    var currentSize: VideoSize = configuredSize
        private set

    private val switchScheduled = AtomicBoolean(false)
    private val priorEncodedFrames = AtomicLong(0)
    private val priorLimitedFrames = AtomicLong(0)

    val info: VideoEncoderInfo?
        get() = synchronized(stateLock) { activeEncoder }?.info

    val currentBitrate: Long
        get() = synchronized(stateLock) { activeEncoder?.currentBitrate ?: requestedBitrate }

    val appliedBitrate: Long
        get() = synchronized(stateLock) { activeEncoder?.appliedBitrate ?: requestedBitrate }

    val stillPicture: Boolean
        get() = synchronized(stateLock) { activeEncoder?.stillPicture == true }

    val encodedFrames: Long
        get() = priorEncodedFrames.get() + (synchronized(stateLock) { activeEncoder }?.encodedFrames ?: 0L)

    val limitedFrames: Long
        get() = priorLimitedFrames.get() + (synchronized(stateLock) { activeEncoder }?.limitedFrames ?: 0L)

    /** Number of completed resolution switches (for diagnostics and tests). */
    val switchCount = AtomicInteger(0)

    private fun start(downstream: MediaSink): Boolean {
        val initialSink = switchSink?.sinkFor(nextGeneration.getAndIncrement()) ?: downstream
        val encoder = host.startInitial(settings, initialSink) ?: run {
            switchExecutor?.shutdownNow()
            return false
        }
        synchronized(stateLock) {
            activeEncoder = encoder
            currentSize = VideoSize(encoder.width, encoder.height)
            desiredSize = currentSize
        }
        if (settings.adaptiveResolution) {
            encoder.onFrameTimestamp = ::onFrameTimestamp
        }
        return true
    }

    fun setBitrate(bitrate: Long) {
        synchronized(stateLock) {
            requestedBitrate = bitrate
            if (stopped) {
                return
            }
            // Non-blocking (posts to parameterExecutor); keeping inside stateLock guarantees
            // strict total ordering so a stale switch bitrate can never overwrite a newer call.
            activeEncoder?.setBitrate(bitrate)
            pendingEncoder?.setBitrate(bitrate)
        }
    }

    fun requestKeyFrame() {
        // During a switch either encoder may be the live one a moment from now, whatever is
        // published here, so both are asked.
        val encoders = synchronized(stateLock) { listOfNotNull(activeEncoder, pendingEncoder) }
        encoders.forEach { it.requestKeyFrame() }
    }

    /** Called on the GL thread for each frame; never blocks. */
    internal fun onFrameTimestamp(presentationNanos: Long) {
        if (!settings.adaptiveResolution) {
            return
        }
        val bitrate = synchronized(stateLock) {
            if (stopped) {
                return
            }
            requestedBitrate
        }
        val desired = adaptiveResolution.update(
            configuredSize = configuredSize,
            bitrate = bitrate,
            enabled = true,
            thresholds = thresholds,
            presentationTimeSeconds = presentationNanos / 1e9,
        )
        val shouldSchedule = synchronized(stateLock) {
            desiredSize = desired
            canSwitchLocked()
        }
        if (shouldSchedule) {
            scheduleSwitch()
        }
    }

    /** Whether another size is wanted and may be tried now. */
    private fun canSwitchLocked(): Boolean {
        val now = clock.nanoTime()
        if (stopped || now < attachRetryAtNanos || host.cleanup.pending) {
            return false
        }
        val resolved = resolveSizeLocked(desiredSize, now)
        return resolved != null && resolved != currentSize
    }

    private fun resolveSizeLocked(requested: VideoSize, nowNanos: Long): VideoSize? {
        val rejected = HashSet(failedSizes)
        for ((size, postponed) in postponedSizes) {
            if (nowNanos < postponed.retryAtNanos) {
                rejected.add(size)
            }
        }
        val limits = sizeLimits
        if (limits != null) {
            return limits.resolve(requested, configuredSize, settings.fps, rejected)
        }
        if (requested !in rejected) {
            return requested
        }
        val fallback = EncoderSizeLimits(
            minWidth = 2,
            maxWidth = configuredSize.width,
            minHeight = 2,
            maxHeight = configuredSize.height,
        )
        return fallback.resolve(requested, configuredSize, settings.fps, rejected)
    }

    /**
     * Rules [size] out for good, or with [onlyTiming] for a while: the encoder can do it then, it
     * was just too slow this time. The configured size has worked before, so it is always retried.
     */
    private fun recordSizeFailureLocked(size: VideoSize, nowNanos: Long, onlyTiming: Boolean) {
        if (onlyTiming || size == configuredSize) {
            val backoff = postponedSizes[size]?.nextBackoffNanos ?: initialRetryBackoffNanos
            postponedSizes[size] = Postponed(nowNanos + backoff, minOf(backoff * 2, MAX_RETRY_BACKOFF_NANOS))
        } else {
            failedSizes.add(size)
        }
    }

    private fun recordAttachFailureLocked(nowNanos: Long) {
        attachRetryAtNanos = nowNanos + attachBackoffNanos
        attachBackoffNanos = minOf(attachBackoffNanos * 2, MAX_RETRY_BACKOFF_NANOS)
    }

    private fun scheduleSwitch() {
        if (!switchScheduled.compareAndSet(false, true)) {
            return
        }
        val executor = switchExecutor ?: run {
            switchScheduled.set(false)
            return
        }
        try {
            executor.execute { performPendingSwitches() }
        } catch (e: RejectedExecutionException) {
            switchScheduled.set(false)
        }
    }

    private fun performPendingSwitches() {
        try {
            while (true) {
                val target = synchronized(stateLock) {
                    if (stopped) {
                        return
                    }
                    val now = clock.nanoTime()
                    if (now < attachRetryAtNanos) {
                        return
                    }
                    val resolved = resolveSizeLocked(desiredSize, now) ?: return
                    if (resolved == currentSize) {
                        return
                    }
                    resolved
                }
                if (!performSingleSwitch(target)) {
                    return
                }
            }
        } finally {
            switchScheduled.set(false)
            val reschedule = synchronized(stateLock) { canSwitchLocked() }
            if (reschedule) {
                scheduleSwitch()
            }
        }
    }

    private fun performSingleSwitch(initialTarget: VideoSize): Boolean {
        var candidate: VideoSize? = initialTarget
        while (candidate != null) {
            val step = synchronized(stateLock) {
                if (stopped) {
                    return false
                }
                val now = clock.nanoTime()
                if (now < attachRetryAtNanos || host.cleanup.pending) {
                    return false
                }
                val old = activeEncoder ?: return false
                val target = candidate
                if (target == currentSize) {
                    return false
                }
                Triple(old, target, requestedBitrate)
            }
            val (old, target, startBitrate) = step
            val generation = nextGeneration.getAndIncrement()
            val candidateSink = switchSink!!.sinkFor(generation)
            val candidateSettings = settings.copy(
                width = target.width,
                height = target.height,
                bitrate = startBitrate,
            )
            var failed = false
            val replacement = try {
                host.createReplacement(candidateSettings, candidateSink)
            } catch (e: Exception) {
                failed = true
                null
            }
            if (replacement == null) {
                switchSink.abandon(generation)
                candidate = synchronized(stateLock) {
                    if (stopped) {
                        return false
                    }
                    val now = clock.nanoTime()
                    recordSizeFailureLocked(target, now, onlyTiming = !failed)
                    resolveSizeLocked(target, now)?.takeIf { it != target && it != currentSize }
                }
                continue
            }

            val cutoverLatch = CountDownLatch(1)
            val canAttach = synchronized(stateLock) {
                if (stopped) {
                    false
                } else {
                    pendingEncoder = replacement
                    pendingGeneration = generation
                    pendingCutoverLatch = cutoverLatch
                    if (requestedBitrate != startBitrate) {
                        replacement.setBitrate(requestedBitrate)
                    }
                    true
                }
            }
            if (!canAttach) {
                switchSink.abandon(generation)
                host.stop(replacement)
                return false
            }

            switchSink.beginHandover()
            val attached = host.attach(replacement)
            // An attach that was given up on may still have gone through and handed over since.
            if (!attached && switchSink.abandon(generation) != SwitchableVideoSink.Handover.CUT_OVER) {
                synchronized(stateLock) {
                    pendingEncoder = null
                    pendingGeneration = 0
                    pendingCutoverLatch = null
                    if (!stopped) {
                        recordAttachFailureLocked(clock.nanoTime())
                    }
                }
                host.stop(replacement)
                return false
            }

            val stoppedDuringAttach = synchronized(stateLock) {
                if (stopped) {
                    pendingEncoder = null
                    pendingGeneration = 0
                    pendingCutoverLatch = null
                    true
                } else {
                    attachBackoffNanos = initialRetryBackoffNanos
                    attachRetryAtNanos = 0L
                    false
                }
            }
            if (stoppedDuringAttach) {
                switchSink.abandon(generation)
                host.stop(replacement)
                return false
            }

            // Wait for the replacement to emit usable headers and a key frame while the old encoder
            // keeps feeding the stream uninterrupted.
            awaitCutover(cutoverLatch, switchSink)

            // Atomically decide winner against SwitchableVideoSink: a cutover that already happened
            // cannot be rolled back.
            val handover = switchSink.abandon(generation)
            if (handover != SwitchableVideoSink.Handover.CUT_OVER) {
                candidate = synchronized(stateLock) {
                    pendingEncoder = null
                    pendingGeneration = 0
                    pendingCutoverLatch = null
                    if (stopped) {
                        null
                    } else {
                        val now = clock.nanoTime()
                        recordSizeFailureLocked(target, now, onlyTiming = handover != SwitchableVideoSink.Handover.NOT_READY)
                        resolveSizeLocked(target, now)?.takeIf { it != target && it != currentSize }
                    }
                }
                host.stop(replacement)
                if (synchronized(stateLock) { stopped }) {
                    return false
                }
                continue
            }

            // Cutover succeeded: publish replacement (unless stopped concurrently) and retire old.
            val published = synchronized(stateLock) {
                pendingEncoder = null
                pendingGeneration = 0
                pendingCutoverLatch = null
                if (stopped) {
                    false
                } else {
                    old.onFrameTimestamp = null
                    replacement.onFrameTimestamp = ::onFrameTimestamp
                    priorEncodedFrames.addAndGet(old.encodedFrames)
                    priorLimitedFrames.addAndGet(old.limitedFrames)
                    activeEncoder = replacement
                    currentSize = target
                    postponedSizes.remove(target)
                    replacement.setBitrate(requestedBitrate)
                    switchCount.incrementAndGet()
                    true
                }
            }
            if (!published) {
                host.stop(replacement)
                return false
            }
            onResolutionChanged(target)
            // Detach and release old before any next switch begins (at most two live stream codecs).
            host.stop(old)
            return true
        }
        return false
    }

    private fun onSinkCutover(generation: Int) {
        val latch = synchronized(stateLock) {
            if (generation == pendingGeneration) {
                pendingCutoverLatch
            } else {
                null
            }
        }
        latch?.countDown()
    }

    private fun awaitCutover(latch: CountDownLatch, sink: SwitchableVideoSink) {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cutoverTimeoutMs)
        try {
            while (true) {
                val left = end - System.nanoTime()
                if (left <= 0 || latch.await(minOf(left, HOLD_CHECK_INTERVAL_NANOS), TimeUnit.NANOSECONDS)) {
                    return
                }
                sink.releaseOverdue()
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun requestReplacementKeyFrame(generation: Int) {
        val replacement = synchronized(stateLock) { pendingEncoder.takeIf { generation == pendingGeneration } }
        replacement?.requestKeyFrame()
    }

    /**
     * Ends the encoder, and a switch under way with it. True once nothing of it is left; false if a
     * codec or the GL thread hangs: the rest is then cleaned up when it no longer does, and
     * [EncoderCleanup.pending] until then.
     */
    fun stop(): Boolean {
        val (encoder, latch) = synchronized(stateLock) {
            stopped = true
            val active = activeEncoder
            active?.onFrameTimestamp = null
            activeEncoder = null
            active to pendingCutoverLatch
        }
        switchSink?.abandonAll()
        latch?.countDown()
        val encoderStopped = encoder == null || host.stop(encoder)
        val executor = switchExecutor ?: return encoderStopped
        // A switch under way sees [stopped] at its next step and cleans up its replacement itself.
        executor.shutdown()
        val switchEnded = host.cleanup.run("video-encoder-switch-end", SWITCH_END_TIMEOUT_NANOS) {
            executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
        }
        return encoderStopped && switchEnded && !host.cleanup.pending
    }

    companion object {
        const val DEFAULT_CUTOVER_TIMEOUT_MS = 2_000L
        const val DEFAULT_INITIAL_RETRY_BACKOFF_NANOS = 10_000_000_000L
        private const val MAX_RETRY_BACKOFF_NANOS = 320_000_000_000L
        private const val HOLD_CHECK_INTERVAL_NANOS = 50_000_000L
        private const val SWITCH_END_TIMEOUT_NANOS = 5_000_000_000L

        /** Starts a stream encoder on [pipeline] (adaptive when [settings.adaptiveResolution] is true). */
        fun start(
            pipeline: VideoPipeline,
            settings: VideoEncoderSettings,
            sink: MediaSink,
            onResolutionChanged: (VideoSize) -> Unit = {},
        ): AdaptiveVideoEncoder? {
            val mimeType = if (settings.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val limits = if (settings.adaptiveResolution) EncoderCapabilities.sizeLimits(mimeType) else null
            val encoder = AdaptiveVideoEncoder(
                settings = settings,
                host = PipelineHost(pipeline),
                sizeLimits = limits,
                onResolutionChanged = onResolutionChanged,
                downstream = sink,
            )
            return if (encoder.start(sink)) encoder else null
        }

        internal fun startForTest(
            settings: VideoEncoderSettings,
            host: Host,
            sizeLimits: EncoderSizeLimits?,
            sink: MediaSink,
            onResolutionChanged: (VideoSize) -> Unit = {},
            clock: HostClock = HostClock.system,
            cutoverTimeoutMs: Long = DEFAULT_CUTOVER_TIMEOUT_MS,
            initialRetryBackoffNanos: Long = DEFAULT_INITIAL_RETRY_BACKOFF_NANOS,
        ): AdaptiveVideoEncoder? {
            val encoder = AdaptiveVideoEncoder(
                settings = settings,
                host = host,
                sizeLimits = sizeLimits,
                onResolutionChanged = onResolutionChanged,
                downstream = sink,
                clock = clock,
                cutoverTimeoutMs = cutoverTimeoutMs,
                initialRetryBackoffNanos = initialRetryBackoffNanos,
            )
            return if (encoder.start(sink)) encoder else null
        }
    }

    private class RealManagedEncoder(val delegate: VideoEncoder) : ManagedEncoder {
        override val info: VideoEncoderInfo? get() = delegate.info
        override val width: Int get() = delegate.width
        override val height: Int get() = delegate.height
        override val currentBitrate: Long get() = delegate.currentBitrate
        override val appliedBitrate: Long get() = delegate.appliedBitrate
        override val stillPicture: Boolean get() = delegate.stillPicture
        override val encodedFrames: Long get() = delegate.encodedFrames
        override val limitedFrames: Long get() = delegate.limitedFrames
        override var onFrameTimestamp: ((Long) -> Unit)?
            get() = delegate.onFrameTimestamp
            set(value) {
                delegate.onFrameTimestamp = value
            }

        override fun setBitrate(bitrate: Long) = delegate.setBitrate(bitrate)

        override fun requestKeyFrame() = delegate.requestKeyFrame()
    }

    private class PipelineHost(private val pipeline: VideoPipeline) : Host {
        override val cleanup: EncoderCleanup get() = pipeline.encoderCleanup

        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder? =
            pipeline.startEncoder(settings, sink)?.let(::RealManagedEncoder)

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder? =
            nullIfShort { pipeline.createEncoder(settings, sink) }?.let(::RealManagedEncoder)

        override fun attach(encoder: ManagedEncoder): Boolean = pipeline.attachEncoder((encoder as RealManagedEncoder).delegate)

        override fun stop(encoder: ManagedEncoder): Boolean = pipeline.stopEncoder((encoder as RealManagedEncoder).delegate)
    }
}

/**
 * What [make] returns, or null when the device has no codec to spare right now: a camera's decoder
 * and a recording can take the last one, and give it back.
 */
internal fun <T> nullIfShort(make: () -> T?): T? = try {
    make()
} catch (_: IOException) {
    null
} catch (e: MediaCodec.CodecException) {
    val short = e.errorCode == MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE ||
        e.errorCode == MediaCodec.CodecException.ERROR_RECLAIMED
    if (short) null else throw e
}
