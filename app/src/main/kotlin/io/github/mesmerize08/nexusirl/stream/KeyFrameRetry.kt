package io.github.mesmerize08.nexusirl.stream

import io.github.mesmerize08.nexusirl.core.clock.Cancellable
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor

/**
 * Asks for a key frame until a new destination has one. An encoder may ignore a request made just
 * after its own first key frame (seen on Qualcomm), which left viewers without a picture until the
 * next periodic one, seconds later. One per destination; everything on [executor].
 */
internal class KeyFrameRetry(private val executor: SerialExecutor, private val request: () -> Unit) {
    private var timer: Cancellable? = null

    /** Asks now, and again every [INTERVAL_NANOS] until [gate] has passed a key frame on. */
    fun start(gate: KeyFrameGate) {
        stop()
        request()
        timer = executor.scheduleRepeating(INTERVAL_NANOS) {
            if (gate.started) {
                stop()
            } else {
                request()
            }
        }
    }

    fun stop() {
        timer?.cancel()
        timer = null
    }

    companion object {
        const val INTERVAL_NANOS = 250_000_000L
    }
}
