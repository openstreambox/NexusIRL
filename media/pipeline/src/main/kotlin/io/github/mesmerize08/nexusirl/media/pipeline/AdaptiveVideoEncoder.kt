package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaFormat
import io.github.mesmerize08.nexusirl.core.clock.HostClock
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
 * delivers usable parameter sets and a key frame through [SwitchableVideoSink]. Only after cutover
 * is the replacement published and the old encoder detached and released. If cutover does not
 * happen within [cutoverTimeoutMs] (default 2 s), the replacement generation is abandoned, detached
 * and released, that size is marked failed, and the working encoder continues without a gap.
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
        var pausedForCutover: Boolean

        fun setBitrate(bitrate: Long)

        fun requestKeyFrame()

        fun release()
    }

    internal interface Host {
        fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder?

        fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder

        fun attach(encoder: ManagedEncoder): Boolean

        fun stop(encoder: ManagedEncoder)
    }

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
            onCutover = { generation -> onSinkCutover(generation) },
            onStaleWarmKeyFrame = { generation -> onStaleWarmKeyFrame(generation) },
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
    private var configuredSizeRetryAtNanos = 0L
    private var configuredSizeBackoffNanos = initialRetryBackoffNanos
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
        synchronized(stateLock) { activeEncoder }?.requestKeyFrame()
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
            if (stopped) {
                false
            } else {
                desiredSize = desired
                val now = clock.nanoTime()
                if (now < attachRetryAtNanos) {
                    false
                } else {
                    val resolved = resolveSizeLocked(desired, now)
                    resolved != null && resolved != currentSize
                }
            }
        }
        if (shouldSchedule) {
            scheduleSwitch()
        }
    }

    private fun resolveSizeLocked(requested: VideoSize, nowNanos: Long): VideoSize? {
        val rejected = HashSet(failedSizes)
        if (nowNanos < configuredSizeRetryAtNanos) {
            rejected.add(configuredSize)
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

    private fun recordSizeFailureLocked(size: VideoSize, nowNanos: Long) {
        if (size == configuredSize) {
            configuredSizeRetryAtNanos = nowNanos + configuredSizeBackoffNanos
            configuredSizeBackoffNanos = minOf(configuredSizeBackoffNanos * 2, MAX_RETRY_BACKOFF_NANOS)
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
            val reschedule = synchronized(stateLock) {
                if (stopped) {
                    false
                } else {
                    val now = clock.nanoTime()
                    now >= attachRetryAtNanos &&
                        resolveSizeLocked(desiredSize, now).let { it != null && it != currentSize }
                }
            }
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
                if (now < attachRetryAtNanos) {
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
            val replacement = try {
                host.createReplacement(candidateSettings, candidateSink)
            } catch (e: Exception) {
                candidate = synchronized(stateLock) {
                    if (stopped) {
                        return false
                    }
                    val now = clock.nanoTime()
                    recordSizeFailureLocked(target, now)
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
                replacement.release()
                return false
            }

            val attached = host.attach(replacement)
            if (!attached) {
                synchronized(stateLock) {
                    pendingEncoder = null
                    pendingGeneration = 0
                    pendingCutoverLatch = null
                    if (!stopped) {
                        recordAttachFailureLocked(clock.nanoTime())
                    }
                }
                switchSink.abandon(generation)
                replacement.release()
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
            try {
                cutoverLatch.await(cutoverTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }

            // Atomically decide winner against SwitchableVideoSink: if abandon() returns false,
            // cutover already happened and cannot be rolled back.
            val abandoned = switchSink.abandon(generation)
            if (abandoned) {
                candidate = synchronized(stateLock) {
                    old.pausedForCutover = false
                    pendingEncoder = null
                    pendingGeneration = 0
                    pendingCutoverLatch = null
                    if (stopped) {
                        null
                    } else {
                        val now = clock.nanoTime()
                        recordSizeFailureLocked(target, now)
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
                    if (target == configuredSize) {
                        configuredSizeBackoffNanos = initialRetryBackoffNanos
                        configuredSizeRetryAtNanos = 0L
                    }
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

    private fun onStaleWarmKeyFrame(generation: Int) {
        val replacement = synchronized(stateLock) {
            if (stopped || generation != pendingGeneration) {
                return
            }
            activeEncoder?.pausedForCutover = true
            pendingEncoder
        }
        replacement?.requestKeyFrame()
    }

    fun stop() {
        val latch = synchronized(stateLock) {
            stopped = true
            activeEncoder?.onFrameTimestamp = null
            pendingCutoverLatch
        }
        switchSink?.abandonAll()
        latch?.countDown()
        switchExecutor?.let { executor ->
            executor.shutdown()
            // Wait until any in-flight attach/switch finishes and cleans up its replacement so
            // nothing remains attached or alive when stop() returns.
            var interrupted = false
            while (true) {
                try {
                    if (executor.awaitTermination(1, TimeUnit.SECONDS)) {
                        break
                    }
                } catch (e: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }
        val toStop = synchronized(stateLock) {
            val list = listOfNotNull(activeEncoder, pendingEncoder)
            activeEncoder = null
            pendingEncoder = null
            pendingGeneration = 0
            pendingCutoverLatch = null
            list
        }
        for (encoder in toStop) {
            encoder.onFrameTimestamp = null
            host.stop(encoder)
        }
    }

    companion object {
        const val DEFAULT_CUTOVER_TIMEOUT_MS = 2_000L
        const val DEFAULT_INITIAL_RETRY_BACKOFF_NANOS = 10_000_000_000L
        private const val MAX_RETRY_BACKOFF_NANOS = 320_000_000_000L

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
        override var pausedForCutover: Boolean
            get() = delegate.pausedForCutover
            set(value) {
                delegate.pausedForCutover = value
            }

        override fun setBitrate(bitrate: Long) = delegate.setBitrate(bitrate)

        override fun requestKeyFrame() = delegate.requestKeyFrame()

        override fun release() = delegate.release()
    }

    private class PipelineHost(private val pipeline: VideoPipeline) : Host {
        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder? =
            pipeline.startEncoder(settings, sink)?.let(::RealManagedEncoder)

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder =
            RealManagedEncoder(VideoEncoder(settings, sink))

        override fun attach(encoder: ManagedEncoder): Boolean = pipeline.attachEncoder((encoder as RealManagedEncoder).delegate)

        override fun stop(encoder: ManagedEncoder) = pipeline.stopEncoder((encoder as RealManagedEncoder).delegate)
    }
}
