package io.github.mesmerize08.nexusirl.transport.rtmp

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.core.clock.ManualSerialExecutor
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrateSrtFight
import kotlin.test.Test
import kotlin.test.assertTrue

class RtmpAdaptiveBitrateDriverTest {
    private class FakeSource : RtmpAdaptiveBitrateDriver.Source {
        override var isPublishing = true
        override var stats = RtmpStreamStats(rttMs = 20.0, packetsInFlight = 5)
        var bytesSent = 0L

        override fun getTotalBytesSent(): Long = bytesSent
    }

    private fun run(driver: RtmpAdaptiveBitrateDriver, clock: FakeHostClock, source: FakeSource, seconds: Int, bitrate: Long) {
        repeat(seconds) {
            repeat(5) {
                clock.advanceMillis(200)
                source.bytesSent += bitrate / 8 / 5
                driver.update()
            }
            driver.updateTransportBitrate()
        }
    }

    @Test
    fun backsOffUnderCongestionAndRecovers() {
        val clock = FakeHostClock()
        val executor = ManualSerialExecutor(clock)
        val source = FakeSource()
        var lastBitrate = 5_000_000L
        val abr = AdaptiveBitrateSrtFight(
            targetBitrate = 5_000_000,
            listener = { lastBitrate = it },
            clock = clock,
            rttMax = 500.0,
            pifMax = 100.0,
        )
        val driver = RtmpAdaptiveBitrateDriver(source, abr, executor, targetBitrate = 5_000_000)

        // Steady 5 Mbps link for 15 seconds.
        run(driver, clock, source, seconds = 15, bitrate = 5_000_000)
        val highBitrate = lastBitrate
        assertTrue(highBitrate >= 4_000_000, "Expected climb near 5 Mbps, got $highBitrate")

        // Link drops to 0.4 Mbps: high PIF, high RTT, low bytes sent.
        source.stats = RtmpStreamStats(rttMs = 600.0, packetsInFlight = 220)
        run(driver, clock, source, seconds = 10, bitrate = 400_000)
        val lowBitrate = lastBitrate
        assertTrue(lowBitrate <= 500_000, "Expected backoff below 500 kbps, got $lowBitrate")

        // Link recovers to 5 Mbps.
        source.stats = RtmpStreamStats(rttMs = 20.0, packetsInFlight = 5)
        run(driver, clock, source, seconds = 30, bitrate = 5_000_000)
        val recoveredBitrate = lastBitrate
        assertTrue(recoveredBitrate >= 3_000_000, "Expected recovery above 3 Mbps, got $recoveredBitrate")
    }
}
