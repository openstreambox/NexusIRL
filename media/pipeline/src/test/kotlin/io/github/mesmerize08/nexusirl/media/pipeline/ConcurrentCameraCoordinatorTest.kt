package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConcurrentCameraCoordinatorTest {
    private class FakeCapabilities(
        private val pairs: Set<Set<String>> = emptySet(),
        private val sizes: Map<String, List<PixelSize>> = emptyMap(),
        private val mandatory: Map<String, List<PixelSize>> = emptyMap(),
        private val sessionFilter: (String, PixelSize, String, PixelSize) -> Boolean = { _, _, _, _ -> true },
    ) : ConcurrentCameraCapabilities {
        val checkedSessions = mutableListOf<Pair<Pair<String, PixelSize>, Pair<String, PixelSize>>>()

        override fun concurrentCameraIds(): Set<Set<String>> = pairs

        override fun outputSizes(cameraId: String): List<PixelSize> = sizes[cameraId].orEmpty()

        override fun mandatoryConcurrentSizes(cameraId: String): List<PixelSize> = mandatory[cameraId].orEmpty()

        override fun isConcurrentSessionSupported(mainId: String, mainSize: PixelSize, insetId: String, insetSize: PixelSize): Boolean {
            checkedSessions += (mainId to mainSize) to (insetId to insetSize)
            return sessionFilter(mainId, mainSize, insetId, insetSize)
        }
    }

    private class FakeCameraBackend(
        private val autoCompleteOpens: Boolean = true,
        private val autoCompleteConfigures: Boolean = true,
        private val autoCompleteCloses: Boolean = true,
    ) : CameraBackend {
        val events = mutableListOf<String>()
        val openHandles = LinkedHashSet<FakeHandle>()
        val failOpenIds = HashSet<String>()
        val failConfigureIds = HashSet<String>()

        private val pendingOpens = ArrayList<() -> Unit>()
        private val pendingConfigures = ArrayList<() -> Unit>()
        private val pendingCloses = ArrayList<() -> Unit>()

        inner class FakeHandle(override val cameraId: String, override val slot: CameraSlot, val callbacks: CameraBackend.OpenCallbacks) :
            CameraBackend.DeviceHandle {
            var closed = false
            var configuredSize: PixelSize? = null

            override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) {
                events += "configure:${slot.name}:$cameraId:$size"
                val finish = {
                    if (!closed) {
                        if (cameraId in failConfigureIds) {
                            events += "configureFailed:${slot.name}:$cameraId"
                            onConfigureFailed("Session refused for $cameraId")
                        } else {
                            configuredSize = size
                            events += "configured:${slot.name}:$cameraId:$size"
                            onConfigured()
                        }
                    }
                }
                if (autoCompleteConfigures) finish() else pendingConfigures += finish
            }

            override fun close(onClosed: () -> Unit) {
                events += "close:${slot.name}:$cameraId"
                val finish = {
                    if (!closed) {
                        closed = true
                        openHandles.remove(this)
                        events += "closed:${slot.name}:$cameraId"
                    }
                    onClosed()
                }
                if (autoCompleteCloses) finish() else pendingCloses += finish
            }

            fun simulateLost(reason: String = "Camera disconnected") {
                events += "lost:${slot.name}:$cameraId"
                callbacks.onLost(reason)
            }
        }

        override fun openDevice(slot: CameraSlot, cameraId: String, callbacks: CameraBackend.OpenCallbacks) {
            events += "open:${slot.name}:$cameraId"
            val finish = {
                if (cameraId in failOpenIds) {
                    events += "openFailed:${slot.name}:$cameraId"
                    callbacks.onOpenFailed("Open failed for $cameraId")
                } else {
                    val handle = FakeHandle(cameraId, slot, callbacks)
                    openHandles += handle
                    events += "opened:${slot.name}:$cameraId"
                    callbacks.onOpened(handle)
                }
            }
            if (autoCompleteOpens) finish() else pendingOpens += finish
        }

        fun flushOpens() {
            val batch = pendingOpens.toList()
            pendingOpens.clear()
            batch.forEach { it() }
        }

        fun flushConfigures() {
            val batch = pendingConfigures.toList()
            pendingConfigures.clear()
            batch.forEach { it() }
        }

        fun flushCloses() {
            val batch = pendingCloses.toList()
            pendingCloses.clear()
            batch.forEach { it() }
        }

        fun flushAll() {
            repeat(10) {
                if (pendingCloses.isEmpty() && pendingOpens.isEmpty() && pendingConfigures.isEmpty()) return
                flushCloses()
                flushOpens()
                flushConfigures()
            }
        }
    }

    private val defaultSizes = mapOf(
        "0" to listOf(PixelSize(1920, 1080), PixelSize(1280, 720), PixelSize(640, 480)),
        "1" to listOf(PixelSize(1920, 1080), PixelSize(1280, 720), PixelSize(640, 480)),
        "2" to listOf(PixelSize(1280, 720), PixelSize(640, 480)),
    )
    private val defaultMandatory = mapOf(
        "0" to listOf(PixelSize(640, 480), PixelSize(1280, 720), PixelSize(1920, 1440)),
        "1" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
        "2" to listOf(PixelSize(640, 480)),
    )
    private val canvas720p = PixelSize(1280, 720)
    private val canvas1080p = PixelSize(1920, 1080)

    // 1. Pair choice

    @Test
    fun pairChoiceRejectsBelowApi30OrUnsupportedPair() {
        val noPairs = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        assertFalse(ConcurrentCameraPlanner.isPairSupported("0", "1", noPairs))
        val plan = ConcurrentCameraPlanner.plan("0", "1", canvas720p, noPairs)
        assertTrue(plan is ConcurrentPairPlan.Unsupported)

        val onlyBackFront = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        assertTrue(ConcurrentCameraPlanner.isPairSupported("0", "1", onlyBackFront))
        assertFalse(ConcurrentCameraPlanner.isPairSupported("0", "2", onlyBackFront))
        assertTrue(ConcurrentCameraPlanner.plan("0", "2", canvas720p, onlyBackFront) is ConcurrentPairPlan.Unsupported)
    }

    @Test
    fun pairChoiceSameCameraDrawsMainTextureWithoutSecondOpen() {
        val noPairs = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        assertTrue(ConcurrentCameraPlanner.isPairSupported("0", "0", noPairs))
        assertEquals(ConcurrentPairPlan.SameCamera("0"), ConcurrentCameraPlanner.plan("0", "0", canvas720p, noPairs))

        val backend = FakeCameraBackend()
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(noPairs, backend, onInsetStatus = { statuses += it })
        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "0", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertTrue(coordinator.usingSameCamera)
        assertEquals(1, backend.openHandles.size)
        assertEquals(1, backend.events.count { it.startsWith("open:") })
        assertNull(statuses.lastOrNull())
    }

    @Test
    fun pairChoiceCaseASingleInsetWorksWithoutConcurrentSupport() {
        val noPairs = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val plan = ConcurrentCameraPlanner.plan(mainId = null, insetId = "1", canvasSize = canvas720p, capabilities = noPairs)
        assertEquals(ConcurrentPairPlan.SingleInset("1", PixelSize(1280, 720)), plan)

        val backend = FakeCameraBackend()
        val coordinator = ConcurrentCameraCoordinator(noPairs, backend)
        coordinator.setTarget(CameraTarget(mainCameraId = null, insetCameraId = "1", canvasSize = canvas720p))
        assertNull(coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        assertFalse(coordinator.usingSameCamera)
        assertEquals(1, backend.openHandles.size)
        assertEquals(CameraSlot.INSET, backend.openHandles.single().slot)
    }

    // 2. Size choice

    @Test
    fun sizeChoiceRespectsMandatoryBoundAndSessionSupportFallback() {
        // 1080p canvas, but camera 0 concurrent session only accepts <= 1280x720 and camera 1 only 640x480.
        val caps = FakeCapabilities(
            pairs = setOf(setOf("0", "1")),
            sizes = defaultSizes,
            mandatory = mapOf(
                "0" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
                "1" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
            ),
            sessionFilter = { _, mainSize, _, insetSize ->
                mainSize.width <= 1280 && insetSize.width <= 640
            },
        )
        val plan = ConcurrentCameraPlanner.plan("0", "1", canvas1080p, caps)
        assertEquals(
            ConcurrentPairPlan.ConcurrentPair("0", PixelSize(1280, 720), "1", PixelSize(640, 480)),
            plan,
        )
        assertTrue(caps.checkedSessions.isNotEmpty())
    }

    @Test
    fun sizeChoiceReturnsUnsupportedWhenAllConcurrentSessionsRefused() {
        val caps = FakeCapabilities(
            pairs = setOf(setOf("0", "1")),
            sizes = defaultSizes,
            mandatory = defaultMandatory,
            sessionFilter = { _, _, _, _ -> false },
        )
        val plan = ConcurrentCameraPlanner.plan("0", "1", canvas720p, caps)
        assertTrue(plan is ConcurrentPairPlan.Unsupported)
        assertEquals(ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED, plan.reason)
    }

    // 3. Open order (open BOTH devices BEFORE configuring either session!)

    @Test
    fun openOrderOpensBothDevicesBeforeConfiguringEitherSession() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend(autoCompleteOpens = false, autoCompleteConfigures = false, autoCompleteCloses = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        // Start with main camera 0 running in single-camera mode.
        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = null, canvasSize = canvas720p))
        backend.flushAll()
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        backend.events.clear()

        // Now enable inset camera 1 (entering Case B).
        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        // Step 1: old main must close before concurrent opens start.
        assertEquals(listOf("close:MAIN:0"), backend.events)
        backend.flushCloses()

        // Step 2: both devices are requested to open, ZERO configureSession calls yet!
        assertTrue("open:MAIN:0" in backend.events)
        assertTrue("open:INSET:1" in backend.events)
        assertTrue(backend.events.none { it.startsWith("configure:") })

        // Complete opens: now BOTH sessions configure, strictly AFTER both opened!
        backend.flushOpens()
        val openedMainIdx = backend.events.indexOf("opened:MAIN:0")
        val openedInsetIdx = backend.events.indexOf("opened:INSET:1")
        val configMainIdx = backend.events.indexOfFirst { it.startsWith("configure:MAIN:0:") }
        val configInsetIdx = backend.events.indexOfFirst { it.startsWith("configure:INSET:1:") }
        assertTrue(openedMainIdx >= 0 && openedInsetIdx >= 0)
        assertTrue(configMainIdx > maxOf(openedMainIdx, openedInsetIdx), "main configured before both opened: ${backend.events}")
        assertTrue(configInsetIdx > maxOf(openedMainIdx, openedInsetIdx), "inset configured before both opened: ${backend.events}")

        backend.flushConfigures()
        assertEquals("0", coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        assertEquals(2, backend.openHandles.size)
    }

    // 4. Refusal

    @Test
    fun refusalWhenInsetFailsToOpenKeepsMainRunningWithOneCalmLineAndNoRetry() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend()
        backend.failOpenIds += "1"
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onInsetStatus = { statuses += it })

        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        // One open attempt for inset, zero retry storm.
        assertEquals(1, backend.events.count { it == "open:INSET:1" })
        val nonNullStatuses = statuses.filterNotNull()
        assertEquals(1, nonNullStatuses.size)
        assertNotNull(nonNullStatuses.single())
    }

    @Test
    fun refusalWhenInsetSessionFailsKeepsMainRunningWithOneCalmLineAndNoRetry() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend()
        backend.failConfigureIds += "1"
        val statuses = mutableListOf<String?>()
        var clearedCount = 0
        val coordinator = ConcurrentCameraCoordinator(
            caps,
            backend,
            onInsetStatus = { statuses += it },
            onInsetCleared = { clearedCount++ },
        )

        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals("0", backend.openHandles.single().cameraId)
        assertEquals(1, backend.events.count { it == "open:INSET:1" })
        assertEquals(1, statuses.filterNotNull().size)
        assertTrue(clearedCount >= 1)
    }

    @Test
    fun unsupportedPairKeepsMainRunningAndReportsOnce() {
        val caps = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend()
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onInsetStatus = { statuses += it })

        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals(0, backend.events.count { it.startsWith("open:INSET:") })
        assertEquals(listOf(ConcurrentCameraPlanner.REASON_PAIR_UNSUPPORTED), statuses.filterNotNull())

        // Re-applying the same target does not spam duplicate status messages.
        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        assertEquals(1, statuses.filterNotNull().size)
    }

    // 5. Loss & stale callbacks

    @Test
    fun insetLossClosesOnlyInsetKeepsMainRunningAndDoesNotRetry() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend()
        val statuses = mutableListOf<String?>()
        val mainLost = mutableListOf<String>()
        var cleared = 0
        val coordinator = ConcurrentCameraCoordinator(
            caps,
            backend,
            onInsetStatus = { statuses += it },
            onMainLost = { mainLost += it },
            onInsetCleared = { cleared++ },
        )

        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        val insetHandle = backend.openHandles.first { it.slot == CameraSlot.INSET }
        backend.events.clear()

        insetHandle.simulateLost("Camera disconnected")

        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals("0", backend.openHandles.single().cameraId)
        assertTrue(mainLost.isEmpty())
        assertEquals(0, backend.events.count { it.startsWith("open:") })
        assertEquals(1, statuses.filterNotNull().size)
        assertTrue(cleared >= 1)
    }

    @Test
    fun staleInsetCallbackFromOldGenerationCannotTouchNewerCamera() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1"), setOf("0", "2")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend(autoCompleteOpens = false, autoCompleteConfigures = true, autoCompleteCloses = true)
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onInsetStatus = { statuses += it })

        // Start opening Case A with inset 1.
        coordinator.setTarget(CameraTarget(mainCameraId = null, insetCameraId = "1", canvasSize = canvas720p))
        // Immediately switch to Case A with inset 2 before inset 1 finishes opening!
        coordinator.setTarget(CameraTarget(mainCameraId = null, insetCameraId = "2", canvasSize = canvas720p))
        backend.flushAll()

        // Only inset 2 must remain open; inset 1 was closed on arrival and produced no error!
        assertEquals("2", coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals("2", backend.openHandles.single().cameraId)
        assertTrue(statuses.filterNotNull().isEmpty())
    }

    // 6. Quick scene switches

    @Test
    fun twentyQuickSceneSwitchesCoalesceAndLeaveZeroLeaks() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend(autoCompleteOpens = false, autoCompleteConfigures = false, autoCompleteCloses = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        val targets = listOf(
            CameraTarget("0", null, canvas720p),
            CameraTarget("0", "1", canvas720p),
            CameraTarget(null, "1", canvas720p),
            CameraTarget(null, "0", canvas720p),
            CameraTarget("1", "1", canvas720p),
            CameraTarget(null, null, canvas720p),
            CameraTarget("0", "1", canvas720p),
            CameraTarget("0", null, canvas720p),
        )
        repeat(20) { i ->
            coordinator.setTarget(targets[i % targets.size])
            // Interleave partial async completions to exercise mid-close / mid-open races.
            if (i % 3 == 0) backend.flushCloses()
            if (i % 4 == 0) backend.flushOpens()
            if (i % 5 == 0) backend.flushConfigures()
        }
        // Final desired state: Back only (no inset).
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        backend.flushAll()

        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertFalse(coordinator.usingSameCamera)
        assertEquals(1, backend.openHandles.size)
        assertEquals(1, coordinator.openDeviceCount)
        assertEquals("0", backend.openHandles.single().cameraId)
    }

    @Test
    fun mainSessionRefusalInConcurrentModeFallsBackToSingleMainCamera() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val asyncBackend = FakeCameraBackend(autoCompleteOpens = true, autoCompleteConfigures = true, autoCompleteCloses = false)
        asyncBackend.failConfigureIds += "0"
        val asyncStatuses = mutableListOf<String?>()
        val asyncCoordinator = ConcurrentCameraCoordinator(caps, asyncBackend, onInsetStatus = { asyncStatuses += it })

        asyncCoordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "1", canvasSize = canvas720p))
        // Concurrent main configure failed -> closing both, then falling back to single main camera.
        asyncBackend.failConfigureIds.clear()
        asyncBackend.flushAll()

        assertEquals("0", asyncCoordinator.activeMainId)
        assertNull(asyncCoordinator.activeInsetId)
        assertEquals(1, asyncBackend.openHandles.size)
        assertEquals(listOf(ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED), asyncStatuses.filterNotNull())
    }

    @Test
    fun leavingConcurrentModeForSameMainCameraClosesOnlyInset() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend()
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        backend.events.clear()

        // Remove inset widget while keeping Back main camera: ONLY inset closes, main stays uninterrupted.
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals("0", backend.openHandles.single().cameraId)
        assertEquals(listOf("close:INSET:1", "closed:INSET:1"), backend.events)
    }

    // 7. Release

    @Test
    fun releaseClosesAllCamerasAndIgnoresLateCallbacks() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = FakeCameraBackend(autoCompleteOpens = false, autoCompleteConfigures = false, autoCompleteCloses = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        backend.flushAll()
        assertEquals(2, backend.openHandles.size)

        var releaseCompleted = false
        coordinator.release { releaseCompleted = true }
        assertFalse(releaseCompleted)
        backend.flushAll()

        assertTrue(releaseCompleted)
        assertEquals(0, backend.openHandles.size)
        assertEquals(0, coordinator.openDeviceCount)
        assertNull(coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
    }
}
