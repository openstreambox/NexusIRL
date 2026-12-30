// Port of AdaptiveResolutionSettingsView and AdaptiveResolutionThresholdSettingsView in
// Moblin/View/Settings/Streams/Stream/Video/StreamVideoSettingsView.swift and
// Moblin/View/Settings/Streams/Stream/Rtmp/StreamRtmpSettingsView.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.media.pipeline.AdaptiveResolutionThresholds
import io.github.mesmerize08.nexusirl.remote.StatusFormat
import io.github.mesmerize08.nexusirl.settings.SettingsStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Adaptive resolution toggle and threshold multiplier (1.0..3.0, step 0.1), matching upstream's
 * StreamVideoSettingsView. Disabled while this stream is live.
 */
@Composable
fun AdaptiveResolutionSection(stream: SettingsStream, enabled: Boolean, onChange: (SettingsStream) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.adaptive_resolution), modifier = Modifier.weight(1f))
        Switch(
            checked = stream.adaptiveEncoderResolution,
            onCheckedChange = { onChange(stream.copy(adaptiveEncoderResolution = it)) },
            enabled = enabled,
        )
    }
    Text(stringResource(R.string.adaptive_resolution_help), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.adaptive_resolution_obs_warning), style = MaterialTheme.typography.bodySmall)
    if (stream.adaptiveEncoderResolution) {
        val factor = stream.adaptiveEncoderResolutionThreshold.coerceIn(
            AdaptiveResolutionThresholds.MIN_FACTOR,
            AdaptiveResolutionThresholds.MAX_FACTOR,
        )
        val thresholds = AdaptiveResolutionThresholds.fromFactor(factor)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.adaptive_resolution_thresholds), modifier = Modifier.weight(1f))
            Text(String.format(Locale.US, "%.1fx", factor), style = MaterialTheme.typography.bodySmall)
        }
        Slider(
            value = factor.toFloat(),
            onValueChange = { raw ->
                val stepped = (raw * 10.0).roundToInt() / 10.0
                onChange(
                    stream.copy(
                        adaptiveEncoderResolutionThreshold = stepped.coerceIn(
                            AdaptiveResolutionThresholds.MIN_FACTOR,
                            AdaptiveResolutionThresholds.MAX_FACTOR,
                        ),
                    ),
                )
            },
            valueRange = AdaptiveResolutionThresholds.MIN_FACTOR.toFloat()..AdaptiveResolutionThresholds.MAX_FACTOR.toFloat(),
            steps = 19,
            enabled = enabled,
        )
        Column {
            Text("< ${StatusFormat.bitsPerSecond(thresholds.threshold160)} → 160p", style = MaterialTheme.typography.bodySmall)
            Text("< ${StatusFormat.bitsPerSecond(thresholds.threshold360)} → 360p", style = MaterialTheme.typography.bodySmall)
            Text("< ${StatusFormat.bitsPerSecond(thresholds.threshold480)} → 480p", style = MaterialTheme.typography.bodySmall)
            Text("< ${StatusFormat.bitsPerSecond(thresholds.threshold720)} → 720p", style = MaterialTheme.typography.bodySmall)
            Text("< ${StatusFormat.bitsPerSecond(thresholds.threshold1080)} → 1080p", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** RTMP adaptive bitrate opt-out (upstream StreamRtmpSettingsView). Disabled while this stream is live. */
@Composable
fun RtmpAdaptiveBitrateSection(stream: SettingsStream, enabled: Boolean, onChange: (SettingsStream) -> Unit) {
    HorizontalDivider()
    Text(stringResource(R.string.rtmp), style = MaterialTheme.typography.titleMedium)
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.adaptive_bitrate), modifier = Modifier.weight(1f))
        Switch(
            checked = stream.rtmp.adaptiveBitrateEnabled,
            onCheckedChange = { onChange(stream.copy(rtmp = stream.rtmp.copy(adaptiveBitrateEnabled = it))) },
            enabled = enabled,
        )
    }
}
