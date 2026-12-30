package io.github.mesmerize08.nexusirl.stream

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.media.pipeline.AudioConsumers
import io.github.mesmerize08.nexusirl.media.pipeline.AudioEncoderFormat
import io.github.mesmerize08.nexusirl.media.pipeline.AudioEncoderKey
import io.github.mesmerize08.nexusirl.media.pipeline.AudioPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.MediaSink
import java.util.UUID

/** Pure audio routing decision for [SharedAudio]: hardware is only opened when selected. */
internal sealed interface AudioRoute {
    data class Ingest(val streamId: UUID, val label: String) : AudioRoute
    data class Silence(val label: String) : AudioRoute
    data class Hardware(val label: String) : AudioRoute
}

internal object AudioRoutePolicy {
    /** Shown in the status line; silence is sent instead (no permission, busy, or no mic). */
    const val NO_MICROPHONE = "No microphone (sending silence)"

    fun silenceLabel(name: String): String = "$name (silence)"

    fun decide(
        selectedName: String?,
        selectedIngestStreamId: UUID?,
        sourceAvailable: Boolean,
        sourceChannels: Int?,
        pipelineChannels: Int,
        hardwareAvailable: Boolean,
    ): AudioRoute {
        if (selectedName == null) {
            return AudioRoute.Silence(NO_MICROPHONE)
        }
        if (selectedIngestStreamId != null) {
            return if (sourceAvailable && sourceChannels == pipelineChannels) {
                AudioRoute.Ingest(selectedIngestStreamId, selectedName)
            } else {
                AudioRoute.Silence(silenceLabel(selectedName))
            }
        }
        return AudioRoute.Hardware(if (hardwareAvailable) selectedName else NO_MICROPHONE)
    }
}

/**
 * One microphone capture shared by everything that needs audio (the stream and the recording),
 * like upstream's single audio unit feeding all encoders. Android does not reliably allow one app
 * two concurrent microphone captures, so consumers attach here instead. Consumers of one codec
 * and bitrate share its encoder: an Opus stream and a recording (always AAC, as upstream's) get
 * one each, and so do an AAC stream and recording with different bitrates.
 *
 * Capture runs only while at least one consumer is attached. Consumers are added and removed on
 * the capture-control thread (stopping capture waits for its threads), and microphone changes
 * are applied there too, so the capture is only touched from that thread.
 */
class SharedAudio(
    context: Context,
    /** Whether to capture in stereo; read when capture starts (upstream `preferStereoMic`). */
    private val stereo: () -> Boolean = { false },
    /** Video pipeline frame interval (1e9 / fps) so ingest audio aligns with the picture (spec §11). */
    private val videoDelayNanos: () -> Long = { 33_333_333L },
    /** Runs on the capture-control thread. */
    private val control: (() -> Unit) -> Unit,
) {
    init {
        Microphones.start(context)
    }

    private val consumers = AudioConsumers(
        startEncoder = { key, sink ->
            try {
                pipeline?.addEncoder(key, sink)
            } catch (e: Exception) {
                // The encoder failed: stream and record without audio rather than crash.
                android.util.Log.w("SharedAudio", "Audio encoder $key failed: $e")
                null
            }
        },
        stopEncoder = { key -> pipeline?.removeEncoder(key) },
    )

    @Volatile
    private var pipeline: AudioPipeline? = null

    /** Last selection routed on the capture-control thread (for status updates on output thread death). */
    private var routedSelected: AppMic? = null

    /** [Microphones] is main-thread only. */
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Selected microphone name, for the status line. */
    @Volatile
    var microphoneName = ""
        private set

    /** Upstream mute quick button: the microphone keeps running but sends silence. */
    @Volatile
    var muted = false
        set(value) {
            field = value
            pipeline?.muted = value
        }

    /** Channels being captured: 1 or 2, and 1 while stopped. */
    val channels: Int
        get() = pipeline?.channels ?: 1

    /** Channels of the running audio pipeline, or null while stopped. */
    val activeChannels: Int?
        get() = pipeline?.channels

    /** Re-applies the active ingest audio source (on connect, disconnect, end or fps change). */
    fun refreshIngest() {
        val selected = Microphones.selected.value
        control { follow(selected) }
    }

    val levelDbfs: Float
        get() = pipeline?.levelDbfs ?: -160f

    /**
     * Attaches [consumer] to a [format] encoder at [bitrate] (bits/s); recordings use AAC. Returns
     * what [consumer] gets (AAC when this phone cannot encode Opus, the bitrate the codec allows),
     * or null for no audio.
     */
    fun add(consumer: MediaSink, format: AudioEncoderFormat = AudioEncoderFormat.AAC, bitrate: Int = DEFAULT_BITRATE): AudioEncoderKey? {
        if (pipeline == null) {
            start()
        }
        val encoded = consumers.add(consumer, format, bitrate)
        if (!consumers.hasEncoder) {
            // No encoder could start: keep the microphone (and its privacy indicator) off.
            stopCapture()
        }
        return encoded
    }

    fun remove(consumer: MediaSink) {
        if (consumers.isEmpty) {
            return
        }
        consumers.remove(consumer)
        if (consumers.isEmpty) {
            stop()
        }
    }

    private fun start() {
        val selected = Microphones.selected.value
        val useHardware = selected != null && selected.ingestStreamId == null
        val audio = AudioPipeline(channels = if (stereo()) 2 else 1)
        pipeline = audio
        // After publishing it: a mute set meanwhile on the main thread is not lost.
        audio.muted = muted
        audio.onIngestOutputEnded = { control { onIngestOutputDied(audio) } }
        if (useHardware) {
            // Route to the selected hardware mic before capture starts.
            audio.setPreferredDevice(selected.device)
        }
        try {
            audio.start(openMicrophone = useHardware)
        } catch (e: Exception) {
            // No capture: stream and record without audio rather than crash.
            android.util.Log.w("SharedAudio", "Audio failed: $e")
            pipeline = null
            microphoneName = NO_MICROPHONE
            return
        }
        follow(selected)
        mainHandler.post {
            Microphones.addListener(followListener)
            // A change between the line above and the listener would otherwise be missed.
            control { follow(Microphones.selected.value) }
        }
    }

    companion object {
        /** Upstream's default stream and recording audio bitrate. */
        const val DEFAULT_BITRATE = 128_000

        /** Shown in the status line; silence is sent instead (no permission, or busy). */
        private const val NO_MICROPHONE = AudioRoutePolicy.NO_MICROPHONE
    }

    private val followListener: (AppMic?) -> Unit = { selected -> control { follow(selected) } }

    /** Routes capture to the selected hardware mic, ingest audio source, or silence. Capture-control thread. */
    private fun follow(selected: AppMic?) {
        val audio = pipeline ?: return
        routedSelected = selected
        val ingestSource = selected?.ingestStreamId?.let(IngestController::activeSource)
        when (
            val route = AudioRoutePolicy.decide(
                selectedName = selected?.name,
                selectedIngestStreamId = selected?.ingestStreamId,
                sourceAvailable = ingestSource != null && !ingestSource.isEnded,
                sourceChannels = ingestSource?.outputChannels,
                pipelineChannels = audio.channels,
                hardwareAvailable = audio.microphoneAvailable,
            )
        ) {
            is AudioRoute.Ingest -> {
                audio.useIngestAudio(checkNotNull(ingestSource), videoDelayNanos())
                microphoneName = route.label
            }
            is AudioRoute.Silence -> {
                audio.useIngestSilence()
                microphoneName = route.label
            }
            is AudioRoute.Hardware -> {
                audio.setPreferredDevice(selected?.device)
                audio.useIngestAudio(null, 0L)
                // Re-read availability after opening hardware capture (it may have been closed before).
                microphoneName = if (audio.microphoneAvailable) selected?.name ?: "" else NO_MICROPHONE
            }
        }
    }

    /** Called when an ingest output thread terminates on its own while silence takes over. */
    private fun onIngestOutputDied(audio: AudioPipeline) {
        if (pipeline !== audio) {
            return
        }
        val current = routedSelected
        if (current?.ingestStreamId != null && !audio.isIngestOutputRunning) {
            microphoneName = AudioRoutePolicy.silenceLabel(current.name)
        }
    }

    private fun stop() = stopCapture()

    private fun stopCapture() {
        mainHandler.post { Microphones.removeListener(followListener) }
        routedSelected = null
        pipeline?.stop()
        pipeline = null
    }
}
