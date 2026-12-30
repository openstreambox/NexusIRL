package io.github.mesmerize08.nexusirl.stream

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class SharedAudioRoutePolicyTest {
    private val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")

    @Test
    fun networkMicWithMatchingSourceRoutesToIngest() {
        val route = AudioRoutePolicy.decide(
            selectedName = "ActionCam (RTMP)",
            selectedIngestStreamId = streamId,
            sourceAvailable = true,
            sourceChannels = 2,
            pipelineChannels = 2,
            hardwareAvailable = true,
        )
        assertEquals(AudioRoute.Ingest(streamId, "ActionCam (RTMP)"), route)
    }

    @Test
    fun networkMicWithMissingEndedOrWrongChannelSourceSendsSilenceNeverHardware() {
        val missing = AudioRoutePolicy.decide(
            selectedName = "ActionCam (RTMP)",
            selectedIngestStreamId = streamId,
            sourceAvailable = false,
            sourceChannels = null,
            pipelineChannels = 2,
            hardwareAvailable = true,
        )
        assertEquals(AudioRoute.Silence("ActionCam (RTMP) (silence)"), missing)

        val mismatch = AudioRoutePolicy.decide(
            selectedName = "ActionCam (RTMP)",
            selectedIngestStreamId = streamId,
            sourceAvailable = true,
            sourceChannels = 1,
            pipelineChannels = 2,
            hardwareAvailable = true,
        )
        assertEquals(AudioRoute.Silence("ActionCam (RTMP) (silence)"), mismatch)
    }

    @Test
    fun noSelectionSendsSilenceWithoutHardware() {
        val route = AudioRoutePolicy.decide(
            selectedName = null,
            selectedIngestStreamId = null,
            sourceAvailable = false,
            sourceChannels = null,
            pipelineChannels = 1,
            hardwareAvailable = true,
        )
        assertEquals(AudioRoute.Silence(AudioRoutePolicy.NO_MICROPHONE), route)
    }

    @Test
    fun hardwareMicRoutesToHardwareAndReportsUnavailableAsSilence() {
        val ok = AudioRoutePolicy.decide(
            selectedName = "Built-in",
            selectedIngestStreamId = null,
            sourceAvailable = false,
            sourceChannels = null,
            pipelineChannels = 1,
            hardwareAvailable = true,
        )
        assertEquals(AudioRoute.Hardware("Built-in"), ok)

        val busy = AudioRoutePolicy.decide(
            selectedName = "Built-in",
            selectedIngestStreamId = null,
            sourceAvailable = false,
            sourceChannels = null,
            pipelineChannels = 1,
            hardwareAvailable = false,
        )
        assertEquals(AudioRoute.Hardware(AudioRoutePolicy.NO_MICROPHONE), busy)
    }
}
