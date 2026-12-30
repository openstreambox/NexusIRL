package io.github.mesmerize08.nexusirl.media.pipeline

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EncoderCleanupTest {
    private val cleanup = EncoderCleanup()

    @Test
    fun finishedWorkIsNotPending() {
        assertTrue(cleanup.run("work", 5_000_000_000) {})
        assertFalse(cleanup.pending)
        assertEquals("made", cleanup.create("create", 5_000_000_000, { "made" }, {}))
        assertFalse(cleanup.pending)
    }

    @Test
    fun hangingWorkIsPendingUntilItEnds() {
        val release = CountDownLatch(1)
        assertFalse(cleanup.run("work", 50_000_000) { release.await() })
        assertTrue(cleanup.pending)
        assertFalse(cleanup.awaitNone(50_000_000))
        release.countDown()
        assertTrue(cleanup.awaitNone(5_000_000_000))
        assertFalse(cleanup.pending)
    }

    @Test
    fun whatIsMadeTooLateIsDiscardedAndPendingUntilThen() {
        val release = CountDownLatch(1)
        val discarded = AtomicInteger(0)
        assertNull(
            cleanup.create(
                "create",
                50_000_000,
                make = {
                    release.await()
                    7
                },
                discard = { discarded.set(it) },
            ),
        )
        assertTrue(cleanup.pending)
        assertEquals(0, discarded.get())
        release.countDown()
        assertTrue(cleanup.awaitNone(5_000_000_000))
        assertEquals(7, discarded.get())
    }

    @Test
    fun failureToMakeReachesTheCaller() {
        assertFailsWith<IllegalStateException> {
            cleanup.create<String>("create", 5_000_000_000, { throw IllegalStateException("no codec") }, {})
        }
        assertFalse(cleanup.pending)
    }

    @Test
    fun anInterruptDoesNotCutTheWaitShort() {
        val done = CountDownLatch(1)
        Thread.currentThread().interrupt()
        val finished = cleanup.run("work", 5_000_000_000) {
            Thread.sleep(100)
            done.countDown()
        }
        assertTrue(Thread.interrupted(), "the interrupt must be kept")
        assertTrue(finished)
        assertTrue(done.await(0, TimeUnit.SECONDS))
    }
}
