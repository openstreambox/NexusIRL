package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraCaptureTimestampsTest {
    private val fiveHoursNanos = 5L * 3600L * 1_000_000_000L

    @Test
    fun lateFrameWithRealtimeAheadByHoursNeverLocksOutNextCamera() {
        val tracker = CameraCaptureTimestamps()
        val baseMono = 1_000_000_000_000L // 1000 s monotonic
        val baseReal = baseMono + fiveHoursNanos // phone slept 5 hours since boot

        // Camera 0 uses REALTIME timestamps.
        tracker.onCameraAttached(sensorTimestampsAreRealtime = true)
        val first = tracker.accept(sensorNanos = baseReal - 30_000_000L, monotonicNow = baseMono, realtimeNow = baseReal)
        assertEquals(baseMono - 30_000_000L, first)

        // While Camera 0 is closing (no new camera attached yet), tracker remembers its REALTIME
        // clock base, so a late REALTIME frame is still shifted into monotonic time.
        val late = tracker.accept(
            sensorNanos = baseReal + 20_000_000L,
            monotonicNow = baseMono + 40_000_000L,
            realtimeNow = baseReal + 40_000_000L,
        )
        assertEquals(baseMono + 20_000_000L, late)

        // Even on a fresh tracker whose metadata is false/unknown, a REALTIME stamp 5 hours ahead
        // of monotonicNow is clamped to monotonicNow and NEVER locks out later monotonic frames.
        val unattachedTracker = CameraCaptureTimestamps()
        val clamped = unattachedTracker.accept(
            sensorNanos = baseReal + 20_000_000L,
            monotonicNow = baseMono + 40_000_000L,
            realtimeNow = baseReal + 40_000_000L,
        )
        assertEquals(baseMono + 40_000_000L, clamped)

        val next = unattachedTracker.accept(
            sensorNanos = baseMono + 73_000_000L,
            monotonicNow = baseMono + 80_000_000L,
            realtimeNow = baseReal + 80_000_000L,
        )
        assertEquals(baseMono + 73_000_000L, next)
        assertTrue(next!! > clamped!!)
    }

    @Test
    fun bogusFutureStampClampsToHostClockAndCameraSwitchResetsWatermark() {
        val tracker = CameraCaptureTimestamps()
        val t0 = 500_000_000_000L
        val real0 = t0 + fiveHoursNanos

        tracker.onCameraAttached(sensorTimestampsAreRealtime = false)
        // A broken driver delivers a stamp 10 minutes in the future relative to monotonicNow.
        val clamped = tracker.accept(sensorNanos = t0 + 600_000_000_000L, monotonicNow = t0, realtimeNow = real0)
        assertEquals(t0, clamped)

        // Subsequent frame 33 ms later is NOT locked out.
        val after = tracker.accept(sensorNanos = t0 + 25_000_000L, monotonicNow = t0 + 33_000_000L, realtimeNow = real0 + 33_000_000L)
        assertEquals(t0 + 25_000_000L, after)

        // Duplicate/older frame on the same camera is still dropped.
        assertNull(tracker.accept(sensorNanos = t0 + 25_000_000L, monotonicNow = t0 + 50_000_000L, realtimeNow = real0 + 50_000_000L))

        // Switching to a new camera resets the watermark so slightly earlier sensor capture time
        // (e.g. higher pipeline latency on the new lens) is immediately accepted.
        tracker.onCameraAttached(sensorTimestampsAreRealtime = true)
        val newCam = tracker.accept(
            sensorNanos = real0 + 10_000_000L,
            monotonicNow = t0 + 66_000_000L,
            realtimeNow = real0 + 66_000_000L,
        )
        assertEquals(t0 + 10_000_000L, newCam)
    }

    @Test
    fun realtimeMetadataWithMonotonicFramesStillUsesMonotonicClock() {
        // Galaxy S26 case preserved: sensor says REALTIME, but frames already carry MONOTONIC times.
        val tracker = CameraCaptureTimestamps()
        val mono = 2_000_000_000_000L
        val real = mono + fiveHoursNanos
        tracker.onCameraAttached(sensorTimestampsAreRealtime = true)
        val accepted = tracker.accept(sensorNanos = mono - 40_000_000L, monotonicNow = mono, realtimeNow = real)
        assertEquals(mono - 40_000_000L, accepted)
    }
}
