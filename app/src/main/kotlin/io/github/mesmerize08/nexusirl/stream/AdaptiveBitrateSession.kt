// Port of the shared ABR initialization and Moblin Model.updateAdaptiveBitrateRtmpIfEnabled
// (Moblin/Various/Model/Model.swift @6c649424f).
package io.github.mesmerize08.nexusirl.stream

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.VideoSize
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrate
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateListener
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSettings
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSrtBelabox
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSrtFight

/**
 * Shared factory and initialization for SRT and RTMP adaptive bitrate algorithms.
 *
 * Whenever a session creates a new adaptive bitrate driver (initial connect or reconnect), the
 * encoder is immediately updated to the algorithm's current bitrate so a reconnect at a target
 * equal to `ADAPTIVE_BITRATE_START` (1 Mbit/s) never leaves the encoder stuck at the previous
 * connection's congested bitrate (e.g. 50 kbit/s).
 */
internal object AdaptiveBitrateSession {
    /** Upstream `Model.updateAdaptiveBitrateRtmpIfEnabled`: FAST settings with 500 ms spike allowance. */
    val RTMP_SETTINGS: AdaptiveBitrateSettings = AdaptiveBitrateSettings.FAST.copy(rttDiffHighAllowedSpike = 500.0)

    fun createSrtAlgorithm(
        choice: SrtAdaptiveBitrateChoice,
        targetBitrate: Long,
        clock: HostClock,
        applyBitrate: (Long) -> Unit,
    ): AdaptiveBitrate {
        val listener = AdaptiveBitrateListener(applyBitrate)
        val algorithm = if (choice.belabox) {
            AdaptiveBitrateSrtBelabox(targetBitrate, listener, clock)
        } else {
            AdaptiveBitrateSrtFight(targetBitrate, listener, clock)
        }
        return initialize(algorithm, choice.settings, applyBitrate)
    }

    fun createRtmpAlgorithm(targetBitrate: Long, clock: HostClock, applyBitrate: (Long) -> Unit): AdaptiveBitrate {
        val listener = AdaptiveBitrateListener(applyBitrate)
        val algorithm = AdaptiveBitrateSrtFight(
            targetBitrate,
            listener,
            clock,
            rttMax = 500.0,
            pifMax = 100.0,
        )
        return initialize(algorithm, RTMP_SETTINGS, applyBitrate)
    }

    /** Resolution label shown in live status only when adaptive resolution is enabled. */
    fun initialResolutionLabel(settings: VideoEncoderSettings): String =
        if (settings.adaptiveResolution) VideoSize(settings.width, settings.height).shortLabel() else ""

    private fun initialize(algorithm: AdaptiveBitrate, settings: AdaptiveBitrateSettings, applyBitrate: (Long) -> Unit): AdaptiveBitrate {
        algorithm.setSettings(settings)
        applyBitrate(algorithm.getCurrentBitrate())
        return algorithm
    }
}
