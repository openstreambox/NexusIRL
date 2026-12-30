package io.github.mesmerize08.nexusirl.stream

import android.content.Intent
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.VideoRateControl
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSettings

/** Parses debug-only intent extras used by automated emulator tests (`BuildConfig.DEBUG` only). */
internal object DebugStreamArgs {
    const val EXTRA_URL = "debug_url"
    const val EXTRA_HEVC = "debug_hevc"
    const val EXTRA_WIDTH = "debug_width"
    const val EXTRA_HEIGHT = "debug_height"
    const val EXTRA_FPS = "debug_fps"
    const val EXTRA_BITRATE = "debug_bitrate"
    const val EXTRA_CBR = "debug_cbr"
    const val EXTRA_SRT_LATENCY = "debug_srt_latency"
    const val EXTRA_SRT_ABR = "debug_srt_abr"
    const val EXTRA_ADAPTIVE_RESOLUTION = "debug_adaptive_resolution"
    const val EXTRA_ADAPTIVE_THRESHOLD = "debug_adaptive_threshold"
    const val EXTRA_ALLOW_SW_HEVC = "debug_allow_sw_hevc"
    const val EXTRA_AV_MARKER = "debug_av_marker"

    fun parse(intent: Intent, defaults: VideoEncoderSettings): StreamConfig? {
        val url = intent.getStringExtra(EXTRA_URL) ?: return null
        val hevc = intent.getBooleanExtra(EXTRA_HEVC, false)
        val adaptive = intent.getBooleanExtra(EXTRA_ADAPTIVE_RESOLUTION, false)
        val cbr = intent.getBooleanExtra(EXTRA_CBR, adaptive)
        val video = defaults.copy(
            width = intent.getIntExtra(EXTRA_WIDTH, defaults.width),
            height = intent.getIntExtra(EXTRA_HEIGHT, defaults.height),
            fps = intent.getIntExtra(EXTRA_FPS, defaults.fps),
            hevc = hevc,
            bitrate = intent.getLongExtra(EXTRA_BITRATE, defaults.bitrate),
            rateControl = if (cbr) VideoRateControl.CBR else defaults.rateControl,
            limitDataRate = cbr || defaults.limitDataRate,
            adaptiveResolution = adaptive,
            adaptiveResolutionThresholdsFactor = intent.getStringExtra(EXTRA_ADAPTIVE_THRESHOLD)?.toDoubleOrNull() ?: 1.0,
        )
        val srtAbr = when (intent.getStringExtra(EXTRA_SRT_ABR)?.lowercase()) {
            "belabox" -> SrtAdaptiveBitrateChoice(true, AdaptiveBitrateSettings.BELABOX)
            "fast" -> SrtAdaptiveBitrateChoice(false, AdaptiveBitrateSettings.FAST)
            "off" -> null
            else -> SrtAdaptiveBitrateChoice(false, AdaptiveBitrateSettings.FAST)
        }
        val srtLatency = intent.getIntExtra(EXTRA_SRT_LATENCY, if (adaptive) 3000 else 2000)
        return StreamConfig(
            url = url,
            video = video,
            srtLatency = srtLatency,
            srtAdaptiveBitrate = srtAbr,
            allowSoftwareHevc = hevc && intent.getBooleanExtra(EXTRA_ALLOW_SW_HEVC, false),
        )
    }
}
