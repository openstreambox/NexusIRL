package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CameraTargetSubmitterTest {
    private val canvas = PixelSize(1280, 720)
    private val plan = ConcurrentPairPlan.Unsupported("not here")
    private val probes = ArrayDeque<() -> Unit>()
    private val applied = mutableListOf<Pair<CameraTarget, Boolean>>()
    private val submitter = CameraTargetSubmitter(
        cachedPlan = { _, _, _ -> null },
        computePlan = { _, _, _ -> plan },
        runProbe = { probes += it },
        runOnOwner = { it() },
        apply = { target, _, restart -> applied += target to restart },
    )

    private fun finishProbes() {
        while (probes.isNotEmpty()) probes.removeFirst()()
    }

    @Test
    fun onlyTheNewestTargetIsApplied() {
        submitter.submit(CameraTarget("1", "0", canvas))
        submitter.submit(CameraTarget("0", "0", canvas))
        finishProbes()
        assertEquals(listOf(CameraTarget("0", "0", canvas) to false), applied)
    }

    @Test
    fun replacedRequestKeepsItsRestartAndReopen() {
        submitter.submit(CameraTarget("0", "1", canvas, forceMainReopen = true, retryLostMain = true), restart = true)
        submitter.submit(CameraTarget("0", "2", canvas))
        finishProbes()
        assertEquals(listOf(CameraTarget("0", "2", canvas, forceMainReopen = true, retryLostMain = true) to true), applied)
    }

    @Test
    fun reopenOfAnotherCameraIsNotCarriedOver() {
        submitter.submit(CameraTarget("0", "1", canvas, forceMainReopen = true))
        submitter.submit(CameraTarget("1", null, canvas))
        assertEquals(listOf(CameraTarget("1", null, canvas) to false), applied)
    }

    @Test
    fun cancelDropsAWaitingRequest() {
        submitter.submit(CameraTarget("0", "1", canvas))
        submitter.cancel()
        finishProbes()
        assertTrue(applied.isEmpty())
    }

    @Test
    fun answerFromBeforeAClearIsNotKept() {
        val cache = ClearableCache<String, String>()
        val stale = cache.getOrCompute("pair") {
            cache.clear()
            "no permission"
        }
        assertEquals("no permission", stale)
        assertNull(cache["pair"])
        assertEquals("fine", cache.getOrCompute("pair") { "fine" })
        assertEquals("fine", cache["pair"])
    }
}
