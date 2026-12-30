package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaFormat
import java.util.Collections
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
 * replacement encoder while the current one keeps encoding, swaps surfaces atomically on the GL
 * thread, hands off output through [SwitchableVideoSink] (new SPS/PPS/VPS + key frame, zero old
 * frames after the new header), and releases the old codec before any next switch begins.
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

        fun release()
    }

    internal interface Host {
        fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder?

        fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder

        fun swap(old: ManagedEncoder, new: ManagedEncoder): Boolean

        fun stop(encoder: ManagedEncoder)
    }

    private val configuredSize = VideoSize(settings.width, settings.height)
    private val thresholds = AdaptiveResolutionThresholds.fromFactor(settings.adaptiveResolutionThresholdsFactor)
    private val adaptiveResolution = AdaptiveResolution()
    private val switchSink = if (settings.adaptiveResolution) SwitchableVideoSink(downstream) else null
    private val switchExecutor = if (settings.adaptiveResolution) {
        Executors.newSingleThreadExecutor { Thread(it, "video-encoder-switch") }
    } else {
        null
    }
    private val nextGeneration = AtomicInteger(1)
    private val failedSizes: MutableSet<VideoSize> = Collections.synchronizedSet(HashSet())

    @Volatile
    private var requestedBitrate: Long = settings.bitrate

    @Volatile
    private var activeEncoder: ManagedEncoder? = null

    @Volatile
    var currentSize: VideoSize = configuredSize
        private set

    @Volatile
    private var desiredSize: VideoSize = configuredSize

    private val switchScheduled = AtomicBoolean(false)

    @Volatile
    private var stopped = false

    private val priorEncodedFrames = AtomicLong(0)
    private val priorLimitedFrames = AtomicLong(0)

    val info: VideoEncoderInfo?
        get() = activeEncoder?.info

    val currentBitrate: Long
        get() = activeEncoder?.currentBitrate ?: requestedBitrate

    val appliedBitrate: Long
        get() = activeEncoder?.appliedBitrate ?: requestedBitrate

    val stillPicture: Boolean
        get() = activeEncoder?.stillPicture == true

    val encodedFrames: Long
        get() = priorEncodedFrames.get() + (activeEncoder?.encodedFrames ?: 0L)

    val limitedFrames: Long
        get() = priorLimitedFrames.get() + (activeEncoder?.limitedFrames ?: 0L)

    /** Number of completed resolution switches (for diagnostics and tests). */
    val switchCount = AtomicInteger(0)

    private fun start(downstream: MediaSink): Boolean {
        val initialSink = switchSink?.sinkFor(nextGeneration.getAndIncrement()) ?: downstream
        val encoder = host.startInitial(settings, initialSink) ?: run {
            switchExecutor?.shutdownNow()
            return false
        }
        activeEncoder = encoder
        currentSize = VideoSize(encoder.width, encoder.height)
        if (settings.adaptiveResolution) {
            encoder.onFrameTimestamp = ::onFrameTimestamp
        }
        return true
    }

    fun setBitrate(bitrate: Long) {
        requestedBitrate = bitrate
        activeEncoder?.setBitrate(bitrate)
    }

    fun requestKeyFrame() {
        activeEncoder?.requestKeyFrame()
    }

    /** Called on the GL thread for each frame; never blocks. */
    internal fun onFrameTimestamp(presentationNanos: Long) {
        if (!settings.adaptiveResolution || stopped) {
            return
        }
        val desired = adaptiveResolution.update(
            configuredSize = configuredSize,
            bitrate = requestedBitrate,
            enabled = true,
            thresholds = thresholds,
            presentationTimeSeconds = presentationNanos / 1e9,
        )
        val resolved = resolveSize(desired)
        desiredSize = resolved
        if (resolved == currentSize) {
            return
        }
        scheduleSwitch()
    }

    private fun resolveSize(requested: VideoSize): VideoSize {
        val limits = sizeLimits
        if (limits != null) {
            return limits.resolve(requested, configuredSize, settings.fps, failedSizes.toSet())
        }
        if (requested !in failedSizes) {
            return requested
        }
        val fallback = EncoderSizeLimits(
            minWidth = 2,
            maxWidth = configuredSize.width,
            minHeight = 2,
            maxHeight = configuredSize.height,
        )
        return fallback.resolve(requested, configuredSize, settings.fps, failedSizes.toSet())
    }

    private fun scheduleSwitch() {
        if (stopped || !switchScheduled.compareAndSet(false, true)) {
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
            while (!stopped) {
                val target = desiredSize
                if (target == currentSize) {
                    return
                }
                if (!performSingleSwitch(target)) {
                    return
                }
            }
        } finally {
            switchScheduled.set(false)
            if (!stopped && desiredSize != currentSize) {
                scheduleSwitch()
            }
        }
    }

    private fun performSingleSwitch(requestedTarget: VideoSize): Boolean {
        if (stopped) {
            return false
        }
        val old = activeEncoder ?: return false
        var candidate = resolveSize(requestedTarget)
        while (!stopped && candidate != currentSize) {
            val generation = nextGeneration.getAndIncrement()
            val candidateSink = switchSink!!.sinkFor(generation)
            val candidateSettings = settings.copy(
                width = candidate.width,
                height = candidate.height,
                bitrate = requestedBitrate,
            )
            val replacement = try {
                host.createReplacement(candidateSettings, candidateSink)
            } catch (e: Exception) {
                failedSizes.add(candidate)
                val next = resolveSize(candidate)
                if (next == candidate || next == currentSize) {
                    return false
                }
                candidate = next
                continue
            }
            if (stopped) {
                replacement.release()
                return false
            }
            replacement.onFrameTimestamp = ::onFrameTimestamp
            if (!host.swap(old, replacement)) {
                replacement.onFrameTimestamp = null
                replacement.release()
                return false
            }
            old.onFrameTimestamp = null
            priorEncodedFrames.addAndGet(old.encodedFrames)
            priorLimitedFrames.addAndGet(old.limitedFrames)
            activeEncoder = replacement
            currentSize = candidate
            replacement.setBitrate(requestedBitrate)
            switchCount.incrementAndGet()
            onResolutionChanged(candidate)
            // Fully release the previous codec before any next switch can start, bounding live
            // codecs to at most 2 during a switch and 1 at steady state.
            old.release()
            return true
        }
        return false
    }

    fun stop() {
        stopped = true
        activeEncoder?.onFrameTimestamp = null
        switchExecutor?.let { executor ->
            executor.shutdown()
            executor.awaitTermination(3, TimeUnit.SECONDS)
        }
        val finalEncoder = activeEncoder
        activeEncoder = null
        if (finalEncoder != null) {
            finalEncoder.onFrameTimestamp = null
            host.stop(finalEncoder)
        }
    }

    companion object {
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
        ): AdaptiveVideoEncoder? {
            val encoder = AdaptiveVideoEncoder(settings, host, sizeLimits, onResolutionChanged, sink)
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

        override fun release() = delegate.release()
    }

    private class PipelineHost(private val pipeline: VideoPipeline) : Host {
        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder? =
            pipeline.startEncoder(settings, sink)?.let(::RealManagedEncoder)

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): ManagedEncoder =
            RealManagedEncoder(VideoEncoder(settings, sink))

        override fun swap(old: ManagedEncoder, new: ManagedEncoder): Boolean =
            pipeline.swapEncoder((old as RealManagedEncoder).delegate, (new as RealManagedEncoder).delegate)

        override fun stop(encoder: ManagedEncoder) = pipeline.stopEncoder((encoder as RealManagedEncoder).delegate)
    }
}
