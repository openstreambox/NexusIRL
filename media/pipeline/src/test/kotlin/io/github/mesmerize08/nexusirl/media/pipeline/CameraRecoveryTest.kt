package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraRecoveryTest {
    private var now = 0L
    private val timers = ArrayList<Pair<Long, () -> Unit>>()
    private val watching = mutableListOf<Boolean>()
    private val attempts = mutableListOf<Long>()
    private var refuse = false
    private val recovery: CameraRecovery = CameraRecovery(
        nowNanos = { now },
        postDelayed = { delay, action -> timers += (now + delay * 1_000_000) to action },
        watch = { watching += it },
        reopen = { id ->
            attempts += now / 1_000_000_000
            if (refuse) lose(id)
        },
    )

    private fun lose(id: String) = recovery.lost(id)

    private fun runUntil(seconds: Long) {
        while (true) {
            val next = timers.filter { it.first <= seconds * 1_000_000_000 }.minByOrNull { it.first } ?: break
            timers.remove(next)
            now = maxOf(now, next.first)
            next.second()
        }
        now = seconds * 1_000_000_000
    }

    @Test
    fun waitsUntilTheCameraIsFree() {
        lose("0")
        recovery.available("1")
        assertTrue(attempts.isEmpty())
        recovery.available("0")
        assertEquals(listOf(0L), attempts)
    }

    @Test
    fun cameraRefusedForAMomentIsTriedAgainWithoutANewReport() {
        refuse = true
        lose("0")
        // Free all along, but refused because the other camera has not closed yet.
        recovery.available("0")
        refuse = false
        runUntil(10)
        assertEquals(2, attempts.size)
    }

    @Test
    fun cameraThatStaysRefusedIsTriedLessAndLess() {
        refuse = true
        lose("0")
        recovery.available("0")
        // Reports in between do not add attempts.
        repeat(20) { recovery.available("1") }
        runUntil(120)
        assertTrue(attempts.size in 5..8, "attempts at $attempts")
        val gaps = attempts.zipWithNext { a, b -> b - a }
        assertEquals(gaps.sorted(), gaps)
    }

    @Test
    fun cameraInUseElsewhereIsLeftAlone() {
        refuse = true
        lose("0")
        recovery.available("0")
        recovery.unavailable("0")
        runUntil(60)
        assertEquals(1, attempts.size)
        recovery.available("0")
        assertEquals(2, attempts.size)
    }

    @Test
    fun stopEndsItAndTheNextLossStartsAfresh() {
        refuse = true
        lose("0")
        recovery.available("0")
        runUntil(20)
        recovery.stop()
        assertNull(recovery.lostId)
        assertEquals(listOf(true, false), watching)
        val before = attempts.size
        runUntil(60)
        assertEquals(before, attempts.size)

        lose("1")
        recovery.available("1")
        assertEquals(before + 1, attempts.size)
        assertEquals(listOf(true, false, true), watching)
    }
}
