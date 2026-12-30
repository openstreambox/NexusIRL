package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.math.abs

/** Camera timestamps to the host clock (CLOCK_MONOTONIC, `System.nanoTime()`). */
object CameraClock {
    /**
     * [sensorNanos] in the host clock. Boot-time (elapsedRealtime) stamps are shifted by the time
     * spent in deep sleep since boot. The sensor may say REALTIME ([sensorSaysRealtime]) while the
     * camera service already delivers MONOTONIC stamps to the SurfaceTexture (seen on a Galaxy S26
     * Ultra, Android 17, where trusting the metadata put every frame hours in the past and the
     * preview stayed black), so the stamp's own clock is the one it is closest to.
     */
    fun toHostClock(sensorNanos: Long, sensorSaysRealtime: Boolean, monotonicNow: Long, realtimeNow: Long): Long {
        if (!sensorSaysRealtime) return sensorNanos
        return if (abs(sensorNanos - realtimeNow) < abs(sensorNanos - monotonicNow)) {
            sensorNanos - (realtimeNow - monotonicNow)
        } else {
            sensorNanos
        }
    }
}

/**
 * Tracks monotonic host-clock capture timestamps across main camera switches and late frames.
 *
 * Guarantees:
 * - Remembers the last attached camera's `timestampsAreRealtime` flag while a camera is detaching.
 * - Never lets a timestamp move ahead of [monotonicNow], so a future or unconverted stamp can
 *   never lock out subsequent frames.
 * - Resets the capture watermark on camera change so a new camera's frames are accepted at once.
 */
internal class CameraCaptureTimestamps {
    var timestampsAreRealtime: Boolean = false
        private set
    var lastCaptureNanos: Long = 0L
        private set

    /** Updates clock metadata when a new camera attaches and resets the capture watermark. */
    fun onCameraAttached(sensorTimestampsAreRealtime: Boolean) {
        timestampsAreRealtime = sensorTimestampsAreRealtime
        lastCaptureNanos = 0L
    }

    /**
     * Converts [sensorNanos] to host monotonic time, clamps it to `<= monotonicNow`, and returns
     * the accepted timestamp if strictly newer than [lastCaptureNanos] (or null to drop duplicates /
     * out-of-order frames).
     */
    fun accept(sensorNanos: Long, monotonicNow: Long, realtimeNow: Long): Long? {
        val converted = CameraClock.toHostClock(sensorNanos, timestampsAreRealtime, monotonicNow, realtimeNow)
            .coerceAtMost(monotonicNow)
        if (converted <= lastCaptureNanos) {
            return null
        }
        lastCaptureNanos = converted
        return converted
    }
}
