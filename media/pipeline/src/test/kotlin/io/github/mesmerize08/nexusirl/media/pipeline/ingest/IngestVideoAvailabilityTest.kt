package io.github.mesmerize08.nexusirl.media.pipeline.ingest

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestVideoAvailabilityTest {
    private fun unit(isKeyFrame: Boolean, ptsSec: Double): IngestVideoAccessUnit {
        val nanos = (ptsSec * 1e9).toLong()
        return IngestVideoAccessUnit(isKeyFrame, nanos, nanos, byteArrayOf(0, 0, 0, 1, 0x65))
    }

    @Test
    fun audioOnlyAndConfigOnlyAreNotAvailable() {
        val jitter = IngestJitterBuffer()
        val availability = IngestVideoAvailability()
        assertFalse(availability.isAvailable(0L, jitter.hasKeyFrame()))

        // Config received, still no video frames.
        availability.onVideoConfig()
        assertFalse(availability.isAvailable(1_000_000_000L, jitter.hasKeyFrame()))

        // Inter-frame before any key frame is dropped by jitter buffer -> still not available.
        jitter.add(unit(isKeyFrame = false, ptsSec = 1.0))
        availability.onVideoUnit(1_000_000_000L)
        assertFalse(jitter.hasKeyFrame())
        assertFalse(availability.isAvailable(1_000_000_000L, jitter.hasKeyFrame()))

        // Delayed first key frame arrives -> now available!
        jitter.add(unit(isKeyFrame = true, ptsSec = 2.0))
        availability.onVideoUnit(2_000_000_000L)
        assertTrue(jitter.hasKeyFrame())
        assertTrue(availability.isAvailable(2_000_000_000L, jitter.hasKeyFrame()))
    }

    @Test
    fun longKeyframeIntervalDoesNotFlipOffAirOrOnAir() {
        val jitter = IngestJitterBuffer()
        val availability = IngestVideoAvailability()
        availability.onVideoConfig()

        // Keyframe at t=0, then 30 s of inter-frames at 25 fps while off-air (never decoded).
        jitter.add(unit(isKeyFrame = true, ptsSec = 0.0))
        availability.onVideoUnit(0L)
        for (frame in 1..750) {
            val tSec = frame / 25.0
            val now = (tSec * 1e9).toLong()
            jitter.add(unit(isKeyFrame = false, ptsSec = tSec))
            availability.onVideoUnit(now)
            assertTrue(availability.isAvailable(now, jitter.hasKeyFrame()), "Flipped inactive off-air at frame $frame")
        }

        // Now selected on air: decoder consumes the keyframe from jitter buffer.
        val first = jitter.takeDue(Long.MAX_VALUE)!!
        assertTrue(first.isKeyFrame)
        availability.onKeyFrameQueuedToDecoder()
        // Drain remaining P-frames so jitter holds no keyframe at all.
        while (jitter.takeDue(Long.MAX_VALUE) != null) {}
        assertFalse(jitter.hasKeyFrame())

        // Another 30 s of P-frames only (no new keyframe): must NEVER flip inactive!
        for (frame in 751..1500) {
            val tSec = frame / 25.0
            val now = (tSec * 1e9).toLong()
            jitter.add(unit(isKeyFrame = false, ptsSec = tSec))
            availability.onVideoUnit(now)
            jitter.takeDue(Long.MAX_VALUE)
            assertTrue(availability.isAvailable(now, jitter.hasKeyFrame()), "Flipped inactive on-air at frame $frame")
        }
    }

    @Test
    fun stallBeyondLimitBecomesUnavailableAndRecoversWhenVideoReturns() {
        val jitter = IngestJitterBuffer()
        val availability = IngestVideoAvailability()
        availability.onVideoConfig()
        jitter.add(unit(isKeyFrame = true, ptsSec = 1.0))
        availability.onVideoUnit(1_000_000_000L)

        // At exact 5 s boundary: still available.
        assertTrue(availability.isAvailable(6_000_000_000L, jitter.hasKeyFrame()))
        // Past 5 s with no incoming video (e.g. audio-only stall): unavailable.
        assertFalse(availability.isAvailable(6_000_000_001L, jitter.hasKeyFrame()))

        // Fresh keyframe arrives at t=10 s -> recovers.
        jitter.add(unit(isKeyFrame = true, ptsSec = 10.0))
        availability.onVideoUnit(10_000_000_000L)
        assertTrue(availability.isAvailable(10_500_000_000L, jitter.hasKeyFrame()))

        // Codec restart clears decoder-started state until a new keyframe arrives.
        jitter.clear()
        availability.onRestart()
        assertFalse(availability.isAvailable(10_500_000_000L, jitter.hasKeyFrame()))
    }

    @Test
    fun existingNoPictureWatchdogExpiresAfterFiveSecondsWithNoDecodedFrame() {
        val watchdog = IngestNoPictureWatchdog()
        watchdog.onQueued(1_000_000_000L)
        watchdog.onQueued(1_040_000_000L)
        watchdog.onQueued(1_080_000_000L)
        assertFalse(watchdog.expired(5_999_999_999L))
        assertTrue(watchdog.expired(6_000_000_000L))
    }
}
