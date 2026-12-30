package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.math.abs

/** Pure-JVM pixel dimensions (avoids Android `Size` in unit tests). */
data class PixelSize(val width: Int, val height: Int) {
    val area: Long
        get() = width.toLong() * height.toLong()

    val aspect: Float
        get() = if (height > 0) width.toFloat() / height else 1f

    override fun toString(): String = "${width}x$height"
}

/**
 * Capability view of the device's camera subsystem for concurrent-camera planning.
 * Android implementation wraps `CameraManager.getConcurrentCameraIds`,
 * `CameraCharacteristics.SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS`, and
 * `CameraManager.isConcurrentSessionConfigurationSupported` (API 30+; empty below).
 */
interface ConcurrentCameraCapabilities {
    /** Sets of camera IDs that may run concurrently (empty below API 30). */
    fun concurrentCameraIds(): Set<Set<String>>

    /** Output sizes for `SurfaceTexture` (`ImageFormat.PRIVATE`) on [cameraId]. */
    fun outputSizes(cameraId: String): List<PixelSize>

    /**
     * Mandatory concurrent `PRIVATE` output sizes from
     * `SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS` for [cameraId].
     */
    fun mandatoryConcurrentSizes(cameraId: String): List<PixelSize>

    /**
     * Runtime validation via `CameraManager.isConcurrentSessionConfigurationSupported` for
     * operating [mainId] at [mainSize] and [insetId] at [insetSize] concurrently.
     */
    fun isConcurrentSessionSupported(mainId: String, mainSize: PixelSize, insetId: String, insetSize: PixelSize): Boolean
}

/** Result of planning how a main picture and an inset phone camera should open. */
sealed class ConcurrentPairPlan {
    /** Inset uses the same physical camera as the main picture: draw the same texture twice. */
    data class SameCamera(val cameraId: String) : ConcurrentPairPlan()

    /** Case A: main is a network camera or None, so only the inset phone camera opens. */
    data class SingleInset(val insetId: String, val insetSize: PixelSize) : ConcurrentPairPlan()

    /** Case B: two different phone cameras validated for concurrent operation. */
    data class ConcurrentPair(val mainId: String, val mainSize: PixelSize, val insetId: String, val insetSize: PixelSize) :
        ConcurrentPairPlan()

    /** Pair is not offered or no concurrent session configuration was accepted. */
    data class Unsupported(val reason: String) : ConcurrentPairPlan()
}

/**
 * Chooses camera pairing mode and guaranteed concurrent sizes using Android's concurrent camera
 * capabilities. Pure Kotlin so every rule is covered by JVM tests with a fake camera layer.
 */
object ConcurrentCameraPlanner {
    const val REASON_PAIR_UNSUPPORTED = "Second camera cannot run with this camera on this phone"
    const val REASON_SESSION_UNSUPPORTED = "This phone could not start both cameras together"

    private const val MAX_INSET_LONG_SIDE = 1280
    private const val MAX_INSET_SHORT_SIDE = 720
    private const val MAX_CANDIDATES_PER_CAMERA = 5

    /** True when [mainId] and [insetId] can be shown together (same camera or an offered pair). */
    fun isPairSupported(mainId: String, insetId: String, capabilities: ConcurrentCameraCapabilities): Boolean {
        if (mainId == insetId) {
            return true
        }
        return capabilities.concurrentCameraIds().any { set -> mainId in set && insetId in set }
    }

    /** Picks a single-camera output size closest to [target] (sensor sizes are landscape). */
    fun chooseSingleSize(sizes: List<PixelSize>, target: PixelSize): PixelSize {
        if (sizes.isEmpty()) {
            return target
        }
        val landscapeTarget = landscapeOf(target)
        return sizes.minByOrNull { size -> scoreSize(size, landscapeTarget) } ?: target
    }

    /** Target size for an inset camera: landscape-normalized and capped at 720p to keep load modest. */
    fun insetTargetSize(canvasSize: PixelSize): PixelSize {
        val landscape = landscapeOf(canvasSize)
        return PixelSize(
            width = minOf(landscape.width, MAX_INSET_LONG_SIDE),
            height = minOf(landscape.height, MAX_INSET_SHORT_SIDE),
        )
    }

    /** Plans how to run [mainId] (null for RTMP/None) together with [insetId] for [canvasSize]. */
    fun plan(mainId: String?, insetId: String, canvasSize: PixelSize, capabilities: ConcurrentCameraCapabilities): ConcurrentPairPlan {
        if (mainId == null) {
            val insetSize = chooseSingleSize(capabilities.outputSizes(insetId), insetTargetSize(canvasSize))
            return ConcurrentPairPlan.SingleInset(insetId, insetSize)
        }
        if (mainId == insetId) {
            return ConcurrentPairPlan.SameCamera(mainId)
        }
        if (!isPairSupported(mainId, insetId, capabilities)) {
            return ConcurrentPairPlan.Unsupported(REASON_PAIR_UNSUPPORTED)
        }
        val mainTarget = landscapeOf(canvasSize)
        val insetTarget = insetTargetSize(canvasSize)
        val mainCandidates = concurrentCandidates(
            allSizes = capabilities.outputSizes(mainId),
            mandatorySizes = capabilities.mandatoryConcurrentSizes(mainId),
            target = mainTarget,
        )
        val insetCandidates = concurrentCandidates(
            allSizes = capabilities.outputSizes(insetId),
            mandatorySizes = capabilities.mandatoryConcurrentSizes(insetId),
            target = insetTarget,
        )
        for (mainSize in mainCandidates) {
            for (insetSize in insetCandidates) {
                if (capabilities.isConcurrentSessionSupported(mainId, mainSize, insetId, insetSize)) {
                    return ConcurrentPairPlan.ConcurrentPair(mainId, mainSize, insetId, insetSize)
                }
            }
        }
        return ConcurrentPairPlan.Unsupported(REASON_SESSION_UNSUPPORTED)
    }

    /**
     * Builds an ordered list of candidate sizes for concurrent operation:
     * 1. Mandatory concurrent sizes (`SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS`) and output
     *    sizes within the mandatory bound, ranked by closeness to [target].
     * 2. Always retains the largest and smallest mandatory concurrent sizes as guaranteed fallbacks.
     */
    private fun concurrentCandidates(allSizes: List<PixelSize>, mandatorySizes: List<PixelSize>, target: PixelSize): List<PixelSize> {
        val maxMandatoryWidth = mandatorySizes.maxOfOrNull { it.width }
        val maxMandatoryHeight = mandatorySizes.maxOfOrNull { it.height }
        val maxMandatoryArea = mandatorySizes.maxOfOrNull { it.area }
        val bounded = if (maxMandatoryArea != null && maxMandatoryWidth != null && maxMandatoryHeight != null) {
            (
                mandatorySizes +
                    allSizes.filter { it.area <= maxMandatoryArea && it.width <= maxMandatoryWidth && it.height <= maxMandatoryHeight }
                )
                .distinct()
        } else {
            allSizes.distinct()
        }
        val pool = bounded.ifEmpty { (mandatorySizes + allSizes).distinct() }
        if (pool.isEmpty()) {
            return listOf(target)
        }
        val ranked = pool.sortedBy { scoreSize(it, target) }.take(MAX_CANDIDATES_PER_CAMERA).toMutableList()
        mandatorySizes.maxByOrNull { it.area }?.let { if (it !in ranked) ranked += it }
        mandatorySizes.minByOrNull { it.area }?.let { if (it !in ranked) ranked += it }
        return ranked
    }

    private fun landscapeOf(size: PixelSize): PixelSize = PixelSize(maxOf(size.width, size.height), minOf(size.width, size.height))

    internal fun scoreSize(size: PixelSize, target: PixelSize): Float =
        abs(size.aspect - target.aspect) * 10_000f + abs(size.area - target.area) / 1000f
}
