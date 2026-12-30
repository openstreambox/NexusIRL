package io.github.mesmerize08.nexusirl.stream

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSettings
import io.github.mesmerize08.nexusirl.transport.abr.StreamStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdaptiveBitrateSessionTest {
    private fun stats(rttMs: Double, pif: Double, transportBitrate: Long) = StreamStats(
        rttMs = rttMs,
        packetsInFlight = pif,
        transportBitrate = transportBitrate,
        latency = null,
        mbpsSendRate = null,
        relaxed = false,
    )

    @Test
    fun srtReconnectAfterCongestionResetsEncoderToOneMbps() {
        val clock = FakeHostClock()
        var encoderBitrate = 1_000_000L
        val targetBitrate = 1_000_000L
        val choice = SrtAdaptiveBitrateChoice(belabox = false, settings = AdaptiveBitrateSettings.FAST)

        // First connection hits severe congestion -> encoder drops to 50 kbps.
        val first = AdaptiveBitrateSession.createSrtAlgorithm(choice, targetBitrate, clock) { encoderBitrate = it }
        repeat(15) {
            clock.advanceMillis(200)
            first.update(stats(rttMs = 600.0, pif = 200.0, transportBitrate = 100_000))
        }
        assertTrue(encoderBitrate < 250_000L, "Expected congestion to drop encoder bitrate: $encoderBitrate")

        // Reconnect creates a fresh SRT driver at target 1 Mbps: encoder must immediately reset
        // to 1 Mbps rather than staying stuck at the congested bitrate.
        val second = AdaptiveBitrateSession.createSrtAlgorithm(choice, targetBitrate, clock) { encoderBitrate = it }
        assertEquals(1_000_000L, encoderBitrate)
        repeat(10) {
            clock.advanceMillis(200)
            second.update(stats(rttMs = 20.0, pif = 2.0, transportBitrate = 2_000_000))
        }
        assertEquals(1_000_000L, encoderBitrate)
    }

    @Test
    fun rtmpReconnectAfterCongestionResetsEncoderToOneMbps() {
        val clock = FakeHostClock()
        var encoderBitrate = 1_000_000L
        val targetBitrate = 1_000_000L

        val first = AdaptiveBitrateSession.createRtmpAlgorithm(targetBitrate, clock) { encoderBitrate = it }
        repeat(15) {
            clock.advanceMillis(200)
            first.update(stats(rttMs = 800.0, pif = 250.0, transportBitrate = 100_000))
        }
        assertTrue(encoderBitrate < 250_000L, "Expected congestion to drop encoder bitrate: $encoderBitrate")

        // Reconnect with target = 1 Mbps (equal to ADAPTIVE_BITRATE_START).
        val second = AdaptiveBitrateSession.createRtmpAlgorithm(targetBitrate, clock) { encoderBitrate = it }
        assertEquals(1_000_000L, encoderBitrate)
        repeat(10) {
            clock.advanceMillis(200)
            second.update(stats(rttMs = 20.0, pif = 2.0, transportBitrate = 2_000_000))
        }
        assertEquals(1_000_000L, encoderBitrate)
    }

    @Test
    fun presetChangeWhileReconnectingAppliesNewTargetOnReconnect() {
        val clock = FakeHostClock()
        var encoderBitrate = 1_000_000L
        var targetBitrate = 1_000_000L

        val first = AdaptiveBitrateSession.createRtmpAlgorithm(targetBitrate, clock) { encoderBitrate = it }
        repeat(15) {
            clock.advanceMillis(200)
            first.update(stats(rttMs = 800.0, pif = 250.0, transportBitrate = 100_000))
        }
        assertTrue(encoderBitrate < 250_000L)

        // Disconnected: user changes live bitrate preset to 3 Mbps while reconnecting.
        targetBitrate = 3_000_000L
        encoderBitrate = targetBitrate

        // Reconnect creates fresh driver with the new 3 Mbps target.
        val second = AdaptiveBitrateSession.createRtmpAlgorithm(targetBitrate, clock) { encoderBitrate = it }
        assertEquals(1_000_000L, encoderBitrate)
        repeat(40) {
            clock.advanceMillis(200)
            second.update(stats(rttMs = 20.0, pif = 2.0, transportBitrate = 4_000_000))
        }
        assertEquals(3_000_000L, encoderBitrate)
    }

    @Test
    fun rtmpAlgorithmUsesMoblin500MsSpikeAllowance() {
        val clock = FakeHostClock()
        var rtmpBitrate = 5_000_000L
        var defaultFastBitrate = 5_000_000L
        val rtmp = AdaptiveBitrateSession.createRtmpAlgorithm(5_000_000L, clock) { rtmpBitrate = it }
        val defaultFast = AdaptiveBitrateSession.createSrtAlgorithm(
            SrtAdaptiveBitrateChoice(belabox = false, settings = AdaptiveBitrateSettings.FAST),
            5_000_000L,
            clock,
        ) { defaultFastBitrate = it }

        // Establish 20 ms baseline RTT and climb above 1.5 Mbps.
        repeat(15) {
            clock.advanceMillis(200)
            val steady = stats(rttMs = 20.0, pif = 2.0, transportBitrate = 5_000_000)
            rtmp.update(steady)
            defaultFast.update(steady)
        }
        val beforeSpikeRtmp = rtmpBitrate
        val beforeSpikeFast = defaultFastBitrate

        // 200 ms spike: exceeds FAST's 50 ms allowance (drops), stays within Moblin RTMP's 500 ms allowance.
        clock.advanceMillis(200)
        val spike200 = stats(rttMs = 220.0, pif = 2.0, transportBitrate = 5_000_000)
        rtmp.update(spike200)
        defaultFast.update(spike200)
        assertTrue(defaultFastBitrate < beforeSpikeFast, "Default FAST should cut on 200 ms spike")
        assertTrue(rtmpBitrate >= beforeSpikeRtmp, "RTMP (500 ms spike allowance) must tolerate 200 ms spike")

        // 600 ms spike: exceeds 500 ms allowance -> RTMP cuts bitrate.
        clock.advanceMillis(200)
        rtmp.update(stats(rttMs = 620.0, pif = 2.0, transportBitrate = 5_000_000))
        assertTrue(rtmpBitrate < beforeSpikeRtmp, "RTMP must cut on >500 ms RTT spike")
    }

    @Test
    fun statusResolutionLabelOnlyShownWhenAdaptiveResolutionEnabled() {
        val base = VideoEncoderSettings(width = 1920, height = 1080, fps = 30, bitrate = 5_000_000)
        assertEquals("", AdaptiveBitrateSession.initialResolutionLabel(base.copy(adaptiveResolution = false)))
        assertEquals("1080p", AdaptiveBitrateSession.initialResolutionLabel(base.copy(adaptiveResolution = true)))
    }
}
