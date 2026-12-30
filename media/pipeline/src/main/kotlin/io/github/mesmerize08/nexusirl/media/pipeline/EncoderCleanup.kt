package io.github.mesmerize08.nexusirl.media.pipeline

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Codec calls that may hang (creating, stopping and releasing one), each on a thread of its own.
 *
 * MediaCodec has no timeouts, and stopping an encoder also needs the GL thread. The caller, which
 * may be about to end a stream or finish a recording, therefore waits only for a limited time and
 * learns whether the work was finished. Work that was not carries on, and [pending] tells until
 * then that a codec is still there: phones have few of them, so no other one is started meanwhile.
 */
class EncoderCleanup {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    // Guarded by [lock].
    private var overdue = 0

    /** Whether work is still running that its caller no longer waits for. */
    val pending: Boolean
        get() = lock.withLock { overdue > 0 }

    /**
     * Runs [work] on a new thread and waits at most [timeoutNanos] for it (0 = not at all). True if
     * it finished; otherwise it carries on and counts as [pending] until its end.
     */
    fun run(name: String, timeoutNanos: Long, work: () -> Unit): Boolean {
        var finished = false
        var counted = false
        thread(name = name) {
            try {
                work()
            } finally {
                lock.withLock {
                    finished = true
                    if (counted) {
                        overdue--
                    }
                    changed.signalAll()
                }
            }
        }
        return lock.withLock {
            if (!awaitLocked(timeoutNanos) { finished }) {
                counted = true
                overdue++
            }
            finished
        }
    }

    /**
     * Runs [make] like [run] and returns what it made, or null when that took too long: it is then
     * given to [discard] once it is there. Throws what [make] threw.
     */
    fun <T : Any> create(name: String, timeoutNanos: Long, make: () -> T, discard: (T) -> Unit): T? {
        var made: T? = null
        var failure: Exception? = null
        var abandoned = false
        run(name, timeoutNanos) {
            val result = try {
                make()
            } catch (e: Exception) {
                lock.withLock { failure = e }
                return@run
            }
            val late = lock.withLock {
                made = result
                abandoned
            }
            if (late) {
                discard(result)
            }
        }
        return lock.withLock {
            failure?.let { throw it }
            abandoned = made == null
            made
        }
    }

    /** Waits at most [timeoutNanos] until nothing is [pending] any more; whether that is so. */
    fun awaitNone(timeoutNanos: Long): Boolean = lock.withLock { awaitLocked(timeoutNanos) { overdue == 0 } }

    /** Not cut short by an interrupt, as callers must know the outcome; the interrupt is kept. */
    private fun awaitLocked(timeoutNanos: Long, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + timeoutNanos
        var interrupted = false
        while (!condition()) {
            val left = end - System.nanoTime()
            if (left <= 0) {
                break
            }
            try {
                changed.await(left, TimeUnit.NANOSECONDS)
            } catch (e: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
        return condition()
    }

    companion object {
        /** Shared by all pipelines of the app: the phone's codecs are too. */
        val shared = EncoderCleanup()
    }
}
