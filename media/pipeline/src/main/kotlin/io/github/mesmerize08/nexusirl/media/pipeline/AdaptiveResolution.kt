// Port of Moblin/Media/HaishinKit/Codec/Video/AdaptiveResolution.swift,
// Moblin/Media/HaishinKit/Extension/CMVideoDimensions+Extension.swift and
// the adaptive-resolution parts of Moblin/Media/HaishinKit/Codec/Video/VideoEncoderSettings.swift
// @6c649424f.
package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.math.roundToInt

/** Video dimensions in pixels (upstream `CMVideoDimensions`). */
data class VideoSize(val width: Int, val height: Int) {
    val isPortrait: Boolean
        get() = height > width

    /**
     * Scales to the given shorter side while keeping the aspect ratio and rounding an odd
     * calculated side up to an even number (upstream `CMVideoDimensions.convertTo(dimension:)`).
     */
    fun convertTo(dimension: Int): VideoSize = if (isPortrait) {
        var scaledHeight = height * dimension / width
        if (scaledHeight % 2 == 1) {
            scaledHeight += 1
        }
        VideoSize(dimension, scaledHeight)
    } else {
        var scaledWidth = width * dimension / height
        if (scaledWidth % 2 == 1) {
            scaledWidth += 1
        }
        VideoSize(scaledWidth, dimension)
    }

    /** Upstream `handleEncoderResolutionChanged`: "4K" for 2160p, else "<shorter-side>p". */
    fun shortLabel(): String {
        val dimension = minOf(width, height)
        return if (dimension == 2160) "4K" else "${dimension}p"
    }
}

/**
 * Bitrate thresholds (bits/s) below which adaptive resolution drops to each rung
 * (upstream `VideoEncoderSettings.updateAdtaptiveResolutionThresholds`).
 */
data class AdaptiveResolutionThresholds(
    val threshold160: Long,
    val threshold360: Long,
    val threshold480: Long,
    val threshold720: Long,
    val threshold1080: Long,
) {
    companion object {
        const val MIN_FACTOR = 1.0
        const val MAX_FACTOR = 3.0
        const val DEFAULT_FACTOR = 1.0

        fun fromFactor(factor: Double): AdaptiveResolutionThresholds = AdaptiveResolutionThresholds(
            threshold160 = (100_000 * factor).toLong(),
            threshold360 = (250_000 * factor).toLong(),
            threshold480 = (500_000 * factor).toLong(),
            threshold720 = (750_000 * factor).toLong(),
            threshold1080 = (1_500_000 * factor).toLong(),
        )
    }
}

/**
 * Chooses a lower encoding resolution when the stream bitrate drops and holds off 3 seconds
 * before stepping back up; a dip restarts the hold-off (upstream `AdaptiveResolution`).
 */
class AdaptiveResolution {
    private var videoSize = VideoSize(0, 0)
    private var holdOffStartTime: Double? = null

    fun update(
        configuredSize: VideoSize,
        bitrate: Long,
        enabled: Boolean,
        thresholds: AdaptiveResolutionThresholds,
        presentationTimeSeconds: Double,
    ): VideoSize {
        if (!enabled) {
            return configuredSize
        }
        val newVideoSize = getVideoSize(configuredSize, bitrate, thresholds)
        val start = holdOffStartTime
        if (newVideoSize.height > videoSize.height && start != null && presentationTimeSeconds - start < HOLD_OFF_SECONDS) {
            return videoSize
        }
        videoSize = newVideoSize
        holdOffStartTime = presentationTimeSeconds
        return videoSize
    }

    private fun getVideoSize(configuredSize: VideoSize, bitrate: Long, thresholds: AdaptiveResolutionThresholds): VideoSize {
        val candidate = getBitrateVideoSize(configuredSize, bitrate, thresholds)
        return if (candidate.height <= configuredSize.height) candidate else configuredSize
    }

    private fun getBitrateVideoSize(configuredSize: VideoSize, bitrate: Long, thresholds: AdaptiveResolutionThresholds): VideoSize = when {
        bitrate < thresholds.threshold160 -> configuredSize.convertTo(160)
        bitrate < thresholds.threshold360 -> configuredSize.convertTo(360)
        bitrate < thresholds.threshold480 -> configuredSize.convertTo(480)
        bitrate < thresholds.threshold720 -> configuredSize.convertTo(720)
        bitrate < thresholds.threshold1080 -> configuredSize.convertTo(1080)
        else -> configuredSize
    }

    companion object {
        const val HOLD_OFF_SECONDS = 3.0
        val LADDER_DIMENSIONS = listOf(160, 360, 480, 720, 1080)
    }
}

/**
 * Size limits and alignment reported by an Android MediaCodec video encoder. Pure data so the
 * fallback ladder can be unit-tested on the JVM without Android's MediaCodecList.
 */
data class EncoderSizeLimits(
    val minWidth: Int,
    val maxWidth: Int,
    val minHeight: Int,
    val maxHeight: Int,
    val widthAlignment: Int = 2,
    val heightAlignment: Int = 2,
    val isSupported: (width: Int, height: Int, fps: Int) -> Boolean = { w, h, _ ->
        w in minWidth..maxWidth && h in minHeight..maxHeight && w % widthAlignment == 0 && h % heightAlignment == 0
    },
) {
    /**
     * Aligns [requested] to this encoder's width/height alignment without exceeding
     * [configuredSize]. If the aligned size is not supported (e.g. 160p below the encoder's
     * minimum size, or a size that previously failed in [rejected]), steps up the adaptive ladder
     * to the next size that works, ending at [configuredSize]. Returns null when every candidate
     * (including [configuredSize]) is rejected or unsupported.
     */
    fun resolve(requested: VideoSize, configuredSize: VideoSize, fps: Int, rejected: Set<VideoSize> = emptySet()): VideoSize? {
        val candidates = buildCandidates(requested, configuredSize)
        for (candidate in candidates) {
            val aligned = align(candidate, configuredSize) ?: continue
            if (aligned in rejected) {
                continue
            }
            if (aligned.width in minWidth..maxWidth &&
                aligned.height in minHeight..maxHeight &&
                isSupported(aligned.width, aligned.height, fps)
            ) {
                return aligned
            }
        }
        return configuredSize.takeIf { it !in rejected }
    }

    private fun buildCandidates(requested: VideoSize, configuredSize: VideoSize): List<VideoSize> {
        val list = ArrayList<VideoSize>(AdaptiveResolution.LADDER_DIMENSIONS.size + 2)
        list.add(requested)
        val requestedShort = minOf(requested.width, requested.height)
        val configuredShort = minOf(configuredSize.width, configuredSize.height)
        for (dimension in AdaptiveResolution.LADDER_DIMENSIONS) {
            if (dimension in (requestedShort + 1) until configuredShort) {
                val rung = configuredSize.convertTo(dimension)
                if (rung.height <= configuredSize.height && rung.width <= configuredSize.width) {
                    list.add(rung)
                }
            }
        }
        if (configuredSize !in list) {
            list.add(configuredSize)
        }
        return list
    }

    private fun align(size: VideoSize, maxBounds: VideoSize): VideoSize? {
        val wAlign = maxOf(widthAlignment, 2)
        val hAlign = maxOf(heightAlignment, 2)
        val w = alignValue(size.width, wAlign, minWidth, minOf(maxWidth, maxBounds.width)) ?: return null
        val h = alignValue(size.height, hAlign, minHeight, minOf(maxHeight, maxBounds.height)) ?: return null
        return VideoSize(w, h)
    }

    private fun alignValue(value: Int, alignment: Int, min: Int, max: Int): Int? {
        if (value < min) {
            return null
        }
        if (value % alignment == 0 && value <= max) {
            return value
        }
        val nearest = ((value.toDouble() / alignment).roundToInt() * alignment)
        if (nearest in min..max) {
            return nearest
        }
        val down = (value / alignment) * alignment
        if (down in min..max) {
            return down
        }
        val up = ((value + alignment - 1) / alignment) * alignment
        if (up in min..max) {
            return up
        }
        return null
    }
}
