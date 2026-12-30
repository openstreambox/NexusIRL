package io.github.mesmerize08.nexusirl.stream

import android.media.AudioDeviceInfo
import io.github.mesmerize08.nexusirl.media.pipeline.AudioPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import java.util.UUID

/** What [MicrophoneRouter] uses of an [AudioPipeline], so it can be tested without a microphone. */
internal interface RoutedAudio {
    val channels: Int
    val microphoneAvailable: Boolean
    val isIngestOutputRunning: Boolean

    fun setPreferredDevice(device: AudioDeviceInfo?)

    fun useIngest(source: IngestSource, videoDelayNanos: Long)

    fun useSilence()

    fun useMicrophone()

    fun retryMicrophone(): Boolean
}

internal class PipelineAudio(private val pipeline: AudioPipeline) : RoutedAudio {
    override val channels: Int get() = pipeline.channels
    override val microphoneAvailable: Boolean get() = pipeline.microphoneAvailable
    override val isIngestOutputRunning: Boolean get() = pipeline.isIngestOutputRunning

    override fun setPreferredDevice(device: AudioDeviceInfo?) = pipeline.setPreferredDevice(device)

    override fun useIngest(source: IngestSource, videoDelayNanos: Long) = pipeline.useIngestAudio(source, videoDelayNanos)

    override fun useSilence() = pipeline.useIngestSilence()

    override fun useMicrophone() = pipeline.useIngestAudio(null, 0L)

    override fun retryMicrophone(): Boolean = pipeline.retryHardwareMicrophone()
}

/**
 * Routes one capture run to the selected hardware microphone, a network camera's audio, or
 * silence, and says what is really heard. A hardware microphone that is busy or not allowed when
 * capture switches to it from a network one is tried again every [RETRY_MILLIS] while it stays
 * selected. Capture-control thread only.
 */
internal class MicrophoneRouter(
    private val audio: RoutedAudio,
    private val ingestSource: (UUID) -> IngestSource?,
    private val videoDelayNanos: () -> Long,
    /** Runs a task on the capture-control thread after a delay in milliseconds. */
    private val runLater: (Long, () -> Unit) -> Unit,
    /** Gets the name for the status line. */
    private val onName: (String) -> Unit,
) {
    private var routed: AppMic? = null

    /** Without a network microphone in this run, hardware is opened once, at the start. */
    private var networkWasRouted = false

    /** The retry that is due; a task of any other one does nothing. */
    private var retry: Any? = null

    fun follow(selected: AppMic?) {
        routed = selected
        val source = selected?.ingestStreamId?.let(ingestSource)
        val route = AudioRoutePolicy.decide(
            selectedName = selected?.name,
            selectedIngestStreamId = selected?.ingestStreamId,
            sourceAvailable = source != null && !source.isEnded,
            sourceChannels = source?.outputChannels,
            pipelineChannels = audio.channels,
            hardwareAvailable = audio.microphoneAvailable,
        )
        if (route !is AudioRoute.Hardware) {
            retry = null
        }
        if (selected?.ingestStreamId != null) {
            networkWasRouted = true
        }
        when (route) {
            is AudioRoute.Ingest -> {
                audio.useIngest(checkNotNull(source), videoDelayNanos())
                onName(route.label)
            }
            is AudioRoute.Silence -> {
                audio.useSilence()
                onName(route.label)
            }
            is AudioRoute.Hardware -> {
                audio.setPreferredDevice(selected?.device)
                audio.useMicrophone()
                showHardwareState()
            }
        }
    }

    /** An ingest output thread ended on its own: silence is sent now. */
    fun onIngestOutputEnded() {
        val current = routed
        if (current?.ingestStreamId != null && !audio.isIngestOutputRunning) {
            onName(AudioRoutePolicy.silenceLabel(current.name))
        }
    }

    /** The capture run ends: nothing scheduled may touch it any more. */
    fun stop() {
        routed = null
        retry = null
    }

    /** Reads availability only after hardware capture was opened: it may have been closed before. */
    private fun showHardwareState() {
        if (audio.microphoneAvailable) {
            retry = null
            onName(routed?.name ?: "")
            return
        }
        onName(AudioRoutePolicy.NO_MICROPHONE)
        if (networkWasRouted && retry == null) {
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        val token = Any()
        retry = token
        runLater(RETRY_MILLIS) {
            if (retry === token) {
                retry = null
                audio.retryMicrophone()
                showHardwareState()
            }
        }
    }

    companion object {
        const val RETRY_MILLIS = 3_000L
    }
}
