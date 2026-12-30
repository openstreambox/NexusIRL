package io.github.mesmerize08.nexusirl.media.pipeline

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs work on another thread and waits for it, but never longer than the caller can afford.
 *
 * [run] posts [block] with [post] and waits up to [timeoutNanos]. If the other thread has not
 * started it by then (it is stalled), the work is cancelled and never runs. If it hangs inside the
 * work, its effects may still come: the caller undoes them with work posted afterwards, which runs
 * after it.
 */
internal object Handoff {
    private const val PENDING = 0
    private const val STARTED = 1
    private const val CANCELLED = 2

    /** True if [block] ran to its end; false if it was cancelled, still runs or could not be posted. */
    fun run(post: (Runnable) -> Boolean, timeoutNanos: Long, block: () -> Unit): Boolean {
        val state = AtomicInteger(PENDING)
        val done = CountDownLatch(1)
        val posted = post(
            Runnable {
                if (!state.compareAndSet(PENDING, STARTED)) {
                    return@Runnable
                }
                try {
                    block()
                } finally {
                    done.countDown()
                }
            },
        )
        if (!posted) {
            return false
        }
        if (done.await(timeoutNanos, TimeUnit.NANOSECONDS)) {
            return true
        }
        state.compareAndSet(PENDING, CANCELLED)
        return done.count == 0L
    }
}
