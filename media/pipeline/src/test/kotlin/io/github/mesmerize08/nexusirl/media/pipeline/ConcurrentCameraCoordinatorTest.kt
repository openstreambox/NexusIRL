package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.random.Random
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

    /**
     * Realistic Camera2 fake backend:
     * - Enforces device contention: refuses (and records a violation!) if a second open arrives
     *   for an already-opening/open/closing cameraId, or if an unsupported concurrent device set
     *   is opened simultaneously.
     * - Allows delivering opened / closed / configured / disconnected / error callbacks in ANY
     *   order, including late callbacks after abort/close.
     */
    private class RealisticFakeBackend(
        private val allowedConcurrentPairs: Set<Set<String>> = setOf(setOf("0", "1")),
        private val autoComplete: Boolean = true,
        private val enforceNoDoubleOpenViolation: Boolean = true,
    ) : CameraBackend {
        val events = mutableListOf<String>()
        val busyCameraIds = LinkedHashSet<String>()
        val openHandles = LinkedHashSet<FakeHandle>()
        val openAttemptsByCamera = HashMap<String, Int>()
        val failOpenIds = HashSet<String>()
        val failOpenRecoverableIds = HashSet<String>()
        val failConfigureIds = HashSet<String>()
        val failMainInConcurrentIds = HashSet<String>()
        val violations = mutableListOf<String>()

        /** Opens of these cameras get no answer until [answerLate], and do not hold the camera. */
        val silentIds = HashSet<String>()
        private val silentOpens = ArrayList<() -> Unit>()
        private val timers = ArrayList<() -> Unit>()

        /** For the coordinator's `schedule`; [passTime] runs what is due. */
        fun schedule(@Suppress("UNUSED_PARAMETER") delayMillis: Long, action: () -> Unit) {
            timers += action
        }

        fun passTime() {
            val due = timers.toList()
            timers.clear()
            due.forEach { it() }
        }

        fun answerLate() {
            val late = silentOpens.toList()
            silentOpens.clear()
            late.forEach { it() }
        }

        private val pendingActions = ArrayList<PendingAction>()

        class PendingAction(val label: String, val run: () -> Unit)

        inner class FakeHandle(
            override val cameraId: String,
            override val slot: CameraSlot,
            val callbacks: CameraBackend.OpenCallbacks,
            private val holdsCamera: Boolean = true,
        ) : CameraBackend.DeviceHandle {
            var closed = false
            var configuredSize: PixelSize? = null

            override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) {
                events += "configure:${slot.name}:$cameraId:$size"
                enqueue("configured:${slot.name}:$cameraId") {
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
            }

            override fun close(onClosed: () -> Unit) {
                events += "close:${slot.name}:$cameraId"
                enqueue("closed:${slot.name}:$cameraId") {
                    if (!closed) {
                        closed = true
                        openHandles.remove(this)
                        if (holdsCamera) {
                            busyCameraIds.remove(cameraId)
                        }
                        events += "closed:${slot.name}:$cameraId"
                    }
                    onClosed()
                }
            }

            fun simulateLost(reason: String = "Camera disconnected") {
                events += "lost:${slot.name}:$cameraId"
                callbacks.onLost(reason)
            }
        }

        override fun openDevice(slot: CameraSlot, cameraId: String, callbacks: CameraBackend.OpenCallbacks) {
            events += "open:${slot.name}:$cameraId"
            openAttemptsByCamera[cameraId] = (openAttemptsByCamera[cameraId] ?: 0) + 1
            if (cameraId in silentIds) {
                silentOpens += {
                    val handle = FakeHandle(cameraId, slot, callbacks, holdsCamera = false)
                    openHandles += handle
                    callbacks.onOpened(handle)
                }
                return
            }
            // Contention check 1: same physical camera cannot have two unfinished opens at once.
            if (cameraId in busyCameraIds) {
                val msg = "DOUBLE_OPEN:$cameraId (busy=$busyCameraIds)"
                if (enforceNoDoubleOpenViolation) {
                    violations += msg
                }
                enqueue("openFailed:${slot.name}:$cameraId:busy") {
                    events += "openFailed:${slot.name}:$cameraId:busy"
                    callbacks.onOpenFailed("Camera in use", recoverable = true)
                }
                return
            }
            // Contention check 2: opening a second distinct camera requires an allowed concurrent pair.
            if (busyCameraIds.isNotEmpty()) {
                val combined = busyCameraIds + cameraId
                val allowed = allowedConcurrentPairs.any { pair -> combined.all { it in pair } }
                if (!allowed) {
                    enqueue("openFailed:${slot.name}:$cameraId:concurrent-refused") {
                        events += "openFailed:${slot.name}:$cameraId:concurrent-refused"
                        callbacks.onOpenFailed("Max cameras in use", recoverable = false)
                    }
                    return
                }
            }
            busyCameraIds += cameraId
            enqueue("opened:${slot.name}:$cameraId") {
                val concurrentWithAnother = busyCameraIds.size > 1
                val failConcurrentMain = slot == CameraSlot.MAIN && concurrentWithAnother && cameraId in failMainInConcurrentIds
                if (cameraId in failOpenIds || cameraId in failOpenRecoverableIds || failConcurrentMain) {
                    val recoverable = cameraId in failOpenRecoverableIds
                    // The failed device still holds the camera until it has closed.
                    enqueue("failedClosed:${slot.name}:$cameraId") {
                        busyCameraIds.remove(cameraId)
                        events += "openFailed:${slot.name}:$cameraId"
                        callbacks.onOpenFailed(if (recoverable) "Camera disconnected" else "Open failed for $cameraId", recoverable)
                    }
                } else {
                    val handle = FakeHandle(cameraId, slot, callbacks)
                    openHandles += handle
                    events += "opened:${slot.name}:$cameraId"
                    callbacks.onOpened(handle)
                }
            }
        }

        private fun enqueue(label: String, action: () -> Unit) {
            if (autoComplete) {
                action()
            } else {
                pendingActions += PendingAction(label, action)
            }
        }

        fun hasPending(): Boolean = pendingActions.isNotEmpty()

        fun stepNext(): Boolean {
            if (pendingActions.isEmpty()) return false
            val action = pendingActions.removeAt(0)
            action.run()
            return true
        }

        fun stepRandom(rng: Random): Boolean {
            if (pendingActions.isEmpty()) return false
            val idx = rng.nextInt(pendingActions.size)
            val action = pendingActions.removeAt(idx)
            action.run()
            return true
        }

        fun stepMatching(prefix: String): Boolean {
            val idx = pendingActions.indexOfFirst { it.label.startsWith(prefix) }
            if (idx < 0) return false
            val action = pendingActions.removeAt(idx)
            action.run()
            return true
        }

        fun flushAll(maxSteps: Int = 500) {
            var steps = 0
            while (pendingActions.isNotEmpty()) {
                check(++steps <= maxSteps) { "Infinite loop in flushAll: ${pendingActions.map { it.label }}" }
                pendingActions.removeAt(0).run()
            }
        }

        fun flushRandom(rng: Random, maxSteps: Int = 500) {
            var steps = 0
            while (pendingActions.isNotEmpty()) {
                check(++steps <= maxSteps) { "Infinite loop in flushRandom: ${pendingActions.map { it.label }}" }
                stepRandom(rng)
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
        assertTrue(ConcurrentCameraPlanner.plan("0", "1", canvas720p, noPairs) is ConcurrentPairPlan.Unsupported)

        val onlyBackFront = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        assertTrue(ConcurrentCameraPlanner.isPairSupported("0", "1", onlyBackFront))
        assertFalse(ConcurrentCameraPlanner.isPairSupported("0", "2", onlyBackFront))
        assertTrue(ConcurrentCameraPlanner.plan("0", "2", canvas720p, onlyBackFront) is ConcurrentPairPlan.Unsupported)
    }

    @Test
    fun pairChoiceSameCameraDrawsMainTextureWithoutSecondOpen() {
        val noPairs = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(allowedConcurrentPairs = emptySet())
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(noPairs, backend, onInsetStatus = { statuses += it })
        coordinator.setTarget(CameraTarget(mainCameraId = "0", insetCameraId = "0", canvasSize = canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertTrue(coordinator.usingSameCamera)
        assertEquals(1, backend.openHandles.size)
        assertEquals(1, backend.events.count { it.startsWith("open:") })
        assertNull(statuses.lastOrNull())
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun pairChoiceCaseASingleInsetWorksWithoutConcurrentSupport() {
        val noPairs = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(allowedConcurrentPairs = emptySet())
        val coordinator = ConcurrentCameraCoordinator(noPairs, backend)
        coordinator.setTarget(CameraTarget(mainCameraId = null, insetCameraId = "1", canvasSize = canvas720p))
        assertNull(coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        assertFalse(coordinator.usingSameCamera)
        assertEquals(1, backend.openHandles.size)
        assertEquals(CameraSlot.INSET, backend.openHandles.single().slot)
    }

    // 2. Size choice & main size restoration

    @Test
    fun sizeChoiceRespectsMandatoryBoundAndSessionSupportFallback() {
        val caps = FakeCapabilities(
            pairs = setOf(setOf("0", "1")),
            sizes = defaultSizes,
            mandatory = mapOf(
                "0" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
                "1" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
            ),
            sessionFilter = { _, mainSize, _, insetSize -> mainSize.width <= 1280 && insetSize.width <= 640 },
        )
        val plan = ConcurrentCameraPlanner.plan("0", "1", canvas1080p, caps)
        assertEquals(ConcurrentPairPlan.ConcurrentPair("0", PixelSize(1280, 720), "1", PixelSize(640, 480)), plan)
    }

    @Test
    fun mainReturnsToFullSingleSizeWhenDownscaledForConcurrentAndInsetRemovedOrLost() {
        // 1080p canvas: single main is 1920x1080, concurrent pair downscales main to 1280x720.
        val caps = FakeCapabilities(
            pairs = setOf(setOf("0", "1")),
            sizes = defaultSizes,
            mandatory = mapOf(
                "0" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
                "1" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
            ),
            sessionFilter = { _, mainSize, _, _ -> mainSize.width <= 1280 },
        )
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", "1", canvas1080p))
        assertEquals(PixelSize(1280, 720), coordinator.activeMainSize)
        assertEquals("1", coordinator.activeInsetId)

        // Remove inset -> main MUST restore to 1920x1080!
        coordinator.setTarget(CameraTarget("0", null, canvas1080p))
        assertEquals("0", coordinator.activeMainId)
        assertEquals(PixelSize(1920, 1080), coordinator.activeMainSize)
        assertNull(coordinator.activeInsetId)

        // Re-enter concurrent -> 1280x720, then lose inset -> main MUST restore to 1920x1080!
        coordinator.setTarget(CameraTarget("0", "1", canvas1080p))
        assertEquals(PixelSize(1280, 720), coordinator.activeMainSize)
        backend.openHandles.first { it.slot == CameraSlot.INSET }.simulateLost("Camera disconnected")
        assertEquals("0", coordinator.activeMainId)
        assertEquals(PixelSize(1920, 1080), coordinator.activeMainSize)
        assertNull(coordinator.activeInsetId)
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun leavingConcurrentModeWithSameMainSizeClosesOnlyInsetWithoutBlink() {
        // 720p canvas: concurrent main size (1280x720) ALREADY equals single main size (1280x720).
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        assertEquals(PixelSize(1280, 720), coordinator.activeMainSize)
        backend.events.clear()

        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(listOf("close:INSET:1", "closed:INSET:1"), backend.events)
    }

    // 3. Open order

    @Test
    fun openOrderOpensBothDevicesBeforeConfiguringEitherSession() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(autoComplete = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        backend.flushAll()
        backend.events.clear()

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        assertEquals(listOf("close:MAIN:0"), backend.events)
        assertTrue(backend.stepMatching("closed:MAIN:0"))

        // Both opens issued, ZERO configureSession calls yet!
        assertTrue("open:MAIN:0" in backend.events)
        assertTrue("open:INSET:1" in backend.events)
        assertTrue(backend.events.none { it.startsWith("configure:") })

        // Deliver inset open first, then main open -> configure ONLY after BOTH opened!
        assertTrue(backend.stepMatching("opened:INSET:1"))
        assertTrue(backend.events.none { it.startsWith("configure:") })
        assertTrue(backend.stepMatching("opened:MAIN:0"))

        val openedMainIdx = backend.events.indexOf("opened:MAIN:0")
        val openedInsetIdx = backend.events.indexOf("opened:INSET:1")
        val configMainIdx = backend.events.indexOfFirst { it.startsWith("configure:MAIN:0:") }
        val configInsetIdx = backend.events.indexOfFirst { it.startsWith("configure:INSET:1:") }
        assertTrue(configMainIdx > maxOf(openedMainIdx, openedInsetIdx))
        assertTrue(configInsetIdx > maxOf(openedMainIdx, openedInsetIdx))

        backend.flushAll()
        assertEquals("0", coordinator.activeMainId)
        assertEquals("1", coordinator.activeInsetId)
        assertTrue(backend.violations.isEmpty())
    }

    // 4. Review P1 & P2 regressions

    @Test
    fun p1InsetOpensFirstThenMainFailsSuppressesPairAndRunsMainAloneOnce() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(autoComplete = false)
        backend.failMainInConcurrentIds += "0"
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onInsetStatus = { statuses += it })

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        // Inset opens first, then main fails in concurrent mode.
        assertTrue(backend.stepMatching("opened:INSET:1"))
        assertTrue(backend.stepMatching("opened:MAIN:0"))
        backend.flushAll()

        // Pair suppressed, inset closed, main opened alone ONCE (no infinite retry loop!).
        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertEquals(1, backend.openHandles.size)
        assertEquals(1, backend.openAttemptsByCamera["1"])
        assertEquals(2, backend.openAttemptsByCamera["0"]) // 1 concurrent (failed) + 1 single (succeeded)
        assertEquals(listOf(ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED), statuses.filterNotNull())
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun p1MainLostWhileInsetIsStillOpeningNeverConfiguresLateInset() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(autoComplete = false)
        val mainLost = mutableListOf<String>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onMainLost = { mainLost += it })

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        // Main opens first while inset is STILL opening.
        assertTrue(backend.stepMatching("opened:MAIN:0"))
        val mainHandle = backend.openHandles.first { it.slot == CameraSlot.MAIN }
        // Main is lost BEFORE inset finishes opening!
        mainHandle.simulateLost("Camera disconnected")
        // Now late inset onOpened arrives!
        backend.flushAll()

        assertNull(coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertTrue(backend.openHandles.isEmpty())
        assertTrue(backend.events.none { it.startsWith("configure:INSET:") }, "late inset configured: ${backend.events}")
        assertEquals(listOf("0"), mainLost)
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun p1NewSceneRequestedWhileLostCameraClosesStillReconcilesAfterClose() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(autoComplete = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        backend.flushAll()
        assertEquals("0", coordinator.activeMainId)

        // Main is lost and starts closing asynchronously.
        backend.openHandles.single().simulateLost("Camera disconnected")
        // While lost camera is still closing, user switches to Front scene ("1").
        coordinator.setTarget(CameraTarget("1", null, canvas720p))
        backend.flushAll()

        assertEquals("1", coordinator.activeMainId)
        assertEquals(1, backend.openHandles.size)
        assertEquals("1", backend.openHandles.single().cameraId)
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun p1AsyncMainDisconnectBeforeOpenedTriggersMainLostRecovery() {
        val caps = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(allowedConcurrentPairs = emptySet())
        backend.failOpenRecoverableIds += "0"
        val mainLost = mutableListOf<String>()
        val mainErrors = mutableListOf<String>()
        val coordinator = ConcurrentCameraCoordinator(
            caps,
            backend,
            onMainError = { mainErrors += it },
            onMainLost = { mainLost += it },
        )

        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        assertEquals(listOf("0"), mainLost)
        assertEquals(1, mainErrors.size)
        // Does not auto-retry in a loop until recovery calls restart().
        assertEquals(1, backend.openAttemptsByCamera["0"])

        backend.failOpenRecoverableIds.clear()
        coordinator.restart()
        assertEquals("0", coordinator.activeMainId)
        assertEquals(2, backend.openAttemptsByCamera["0"])
    }

    @Test
    fun p2InsetLostBeforeMainConfiguresDoesNotClearWarningOrReportPhantomInset() {
        val caps = FakeCapabilities(pairs = setOf(setOf("0", "1")), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(autoComplete = false)
        val statuses = mutableListOf<String?>()
        val configuredPairs = mutableListOf<Pair<String?, String?>>()
        val coordinator = ConcurrentCameraCoordinator(
            caps,
            backend,
            onInsetStatus = { statuses += it },
            onPairConfigured = { m, _, i, _ -> configuredPairs += m to i },
        )

        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        assertTrue(backend.stepMatching("opened:MAIN:0"))
        assertTrue(backend.stepMatching("opened:INSET:1"))
        // Inset configures first, then disconnects and finishes closing BEFORE main configures!
        assertTrue(backend.stepMatching("configured:INSET:1"))
        backend.openHandles.first { it.slot == CameraSlot.INSET }.simulateLost("Camera disconnected")
        assertTrue(backend.stepMatching("closed:INSET:1"))
        // Now main finishes configuring!
        assertTrue(backend.stepMatching("configured:MAIN:0"))
        backend.flushAll()

        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        // Last status must STILL show the calm inset disconnect warning (not cleared by main!).
        assertNotNull(statuses.lastOrNull())
        // Main's onPairConfigured must report insetId = null (no phantom inset).
        assertEquals("0" to null, configuredPairs.last())
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun p2AddingSameCameraWidgetWhileMainIsOpeningStillEnablesSameCameraReuse() {
        val caps = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(allowedConcurrentPairs = emptySet(), autoComplete = false)
        val coordinator = ConcurrentCameraCoordinator(caps, backend)

        // Start opening main camera 0 without inset.
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        // While main is still opening, add a same-camera widget (main=0, inset=0).
        coordinator.setTarget(CameraTarget("0", "0", canvas720p))
        backend.flushAll()

        assertEquals("0", coordinator.activeMainId)
        assertNull(coordinator.activeInsetId)
        assertTrue(coordinator.usingSameCamera)
        assertEquals(1, backend.openAttemptsByCamera["0"])
        assertTrue(backend.violations.isEmpty())
    }

    @Test
    fun p2AdoptingRunningMainPreservesItForSameCameraAndUnsupportedWidgets() {
        val caps = FakeCapabilities(pairs = emptySet(), sizes = defaultSizes, mandatory = defaultMandatory)
        val backend = RealisticFakeBackend(allowedConcurrentPairs = emptySet())
        val statuses = mutableListOf<String?>()
        val coordinator = ConcurrentCameraCoordinator(caps, backend, onInsetStatus = { statuses += it })

        var adoptedClosed = false
        val adopted = object : CameraBackend.DeviceHandle {
            override val cameraId: String = "0"
            override val slot: CameraSlot = CameraSlot.MAIN
            override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) = Unit
            override fun close(onClosed: () -> Unit) {
                adoptedClosed = true
                onClosed()
            }
        }
        coordinator.adoptRunningMain(adopted, PixelSize(1280, 720))

        // Add same-camera widget -> adopted main stays open untouched!
        coordinator.setTarget(CameraTarget("0", "0", canvas720p))
        assertFalse(adoptedClosed)
        assertTrue(coordinator.usingSameCamera)
        assertEquals(0, backend.events.size)

        // Change to unsupported pair (0 + 1 on API < 30) -> adopted main STILL stays open untouched!
        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        assertFalse(adoptedClosed)
        assertFalse(coordinator.usingSameCamera)
        assertEquals(0, backend.events.size)
        assertEquals(ConcurrentCameraPlanner.REASON_PAIR_UNSUPPORTED, statuses.lastOrNull())
    }

    // 5. Late, missing and refused answers

    private val backFrontCaps = FakeCapabilities(
        pairs = setOf(setOf("0", "1")),
        sizes = defaultSizes,
        mandatory = defaultMandatory,
    )

    @Test
    fun lateAnswerForAnUnselectedCameraNeverPutsItLive() {
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        val probes = ArrayDeque<() -> Unit>()
        val submitter = CameraTargetSubmitter(
            cachedPlan = { _, _, _ -> null },
            computePlan = { main, inset, canvas -> ConcurrentCameraPlanner.plan(main, inset, canvas, backFrontCaps) },
            runProbe = { probes += it },
            runOnOwner = { it() },
            apply = { target, plan, restart ->
                if (restart) coordinator.restart(target, plan) else coordinator.setTarget(target, plan)
            },
        )
        val selection = CameraSelection()

        fun pick(id: String) {
            if (selection.pick(id, force = false, lostId = null)) {
                submitter.submit(CameraTarget(id, "0", canvas720p, retryLostMain = true))
            }
        }
        selection.want("0")
        submitter.submit(CameraTarget("0", "0", canvas720p))
        assertEquals("0", coordinator.activeMainId)

        pick("1")
        pick("0")
        probes.forEach { it() }

        assertEquals("0", coordinator.activeMainId)
        assertNull(backend.openAttemptsByCamera["1"])
        assertEquals(1, backend.openAttemptsByCamera["0"])
    }

    @Test
    fun pickedCameraSurvivesTheFirstWidgetDuringItsSwitch() {
        val selection = CameraSelection()
        selection.want("0")
        // Front is picked; while Back still closes, the first widget hands both cameras over.
        assertTrue(selection.pick("1", force = false, lostId = null))
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        coordinator.setTarget(CameraTarget(selection.wantedId, "0", canvas720p))

        assertEquals("1", coordinator.activeMainId)
        assertEquals("0", coordinator.activeInsetId)
    }

    @Test
    fun lostMainPickedAgainByHandOpensOnceItIsFree() {
        val backend = RealisticFakeBackend()
        var recovery: CameraRecovery? = null
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend, onMainLost = { recovery!!.lost(it) })
        val target = CameraTarget("0", null, canvas720p)
        val selection = CameraSelection().apply { want("0") }
        var now = 0L
        val later = ArrayList<() -> Unit>()
        recovery = CameraRecovery(
            nowNanos = { now },
            postDelayed = { _, action -> later += action },
            watch = {},
            reopen = { coordinator.setTarget(target.copy(retryLostMain = true)) },
        )
        coordinator.setTarget(target)
        backend.openHandles.single().simulateLost()
        assertNull(coordinator.activeMainId)

        // Another app still holds it when the user picks it again.
        backend.failOpenRecoverableIds += "0"
        assertTrue(selection.pick("0", force = false, lostId = recovery.lostId))
        recovery.stop()
        coordinator.setTarget(target.copy(retryLostMain = true))
        assertNull(coordinator.activeMainId)
        assertEquals("0", recovery.lostId)
        assertEquals(2, backend.openAttemptsByCamera["0"])

        backend.failOpenRecoverableIds.clear()
        now = 60_000_000_000L
        recovery.available("0")
        assertEquals("0", coordinator.activeMainId)
        assertEquals(3, backend.openAttemptsByCamera["0"])
    }

    @Test
    fun insetComesBackWithTheMainCameraAfterAnotherAppHeldBoth() {
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        val target = CameraTarget("1", "0", canvas720p)
        coordinator.setTarget(target)
        assertEquals("0", coordinator.activeInsetId)

        backend.failOpenRecoverableIds += setOf("0", "1")
        backend.openHandles.first { it.slot == CameraSlot.MAIN }.simulateLost()
        repeat(2) { coordinator.setTarget(target.copy(retryLostMain = true)) }
        assertNull(coordinator.activeMainId)

        backend.failOpenRecoverableIds.clear()
        coordinator.setTarget(target.copy(retryLostMain = true))
        assertEquals("1", coordinator.activeMainId)
        assertEquals("0", coordinator.activeInsetId)
    }

    @Test
    fun retryLeavesARunningMainCameraAlone() {
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        coordinator.setTarget(CameraTarget("0", null, canvas720p, retryLostMain = true))
        assertEquals(1, backend.openAttemptsByCamera["0"])
    }

    @Test
    fun openWithoutAnyAnswerDoesNotBlockLaterSwitches() {
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend, schedule = backend::schedule)
        backend.silentIds += "1"
        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        // The widget goes away and Front becomes the main camera; the silent open is still pending.
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        assertNull(coordinator.activeMainId)

        backend.passTime()
        assertEquals("0", coordinator.activeMainId)

        backend.answerLate()
        assertEquals(1, backend.openHandles.size, "the late camera was not closed")
        assertEquals("0", coordinator.activeMainId)
        assertEquals(1, coordinator.unfinishedDeviceCount)
    }

    @Test
    fun mainCameraWithoutAnyAnswerCountsAsLost() {
        val backend = RealisticFakeBackend()
        val lost = mutableListOf<String>()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend, onMainLost = { lost += it }, schedule = backend::schedule)
        backend.silentIds += "0"
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        backend.passTime()
        assertEquals(listOf("0"), lost)

        var releaseDone = false
        coordinator.release { releaseDone = true }
        assertTrue(releaseDone)
    }

    @Test
    fun mainCameraThatCannotBeSetUpIsReportedForRecovery() {
        val backend = RealisticFakeBackend()
        val lost = mutableListOf<String>()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend, onMainLost = { lost += it })
        backend.failConfigureIds += "0"
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        assertEquals(listOf("0"), lost)
        assertEquals(1, backend.openAttemptsByCamera["0"])
    }

    @Test
    fun forcedReopenSurvivesANewerTargetForTheSameCamera() {
        val backend = RealisticFakeBackend(autoComplete = false)
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        coordinator.setTarget(CameraTarget("0", "1", canvas720p))
        backend.flushAll()
        // Only the inset closes; the reopen has to wait for it, and a plain refresh comes in between.
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        coordinator.setTarget(CameraTarget("0", null, canvas720p, forceMainReopen = true))
        coordinator.setTarget(CameraTarget("0", null, canvas720p))
        backend.flushAll()
        assertEquals(2, backend.openAttemptsByCamera["0"])
        assertEquals("0", coordinator.activeMainId)
    }

    @Test
    fun adoptedMainKeepsItsSizeWhenThePlannerWouldChooseAnother() {
        val backend = RealisticFakeBackend()
        val coordinator = ConcurrentCameraCoordinator(backFrontCaps, backend)
        var closed = false
        val adopted = object : CameraBackend.DeviceHandle {
            override val cameraId = "0"
            override val slot = CameraSlot.MAIN

            override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) = Unit

            override fun close(onClosed: () -> Unit) {
                closed = true
                onClosed()
            }
        }
        // A portrait canvas: the single-camera path rates sizes differently from the planner.
        val running = PixelSize(640, 480)
        val portrait = PixelSize(1080, 1920)
        assertTrue(ConcurrentCameraPlanner.chooseSingleSize(defaultSizes["0"]!!, portrait) != running)
        coordinator.adoptRunningMain(adopted, running)
        coordinator.setTarget(CameraTarget("0", "0", portrait))
        coordinator.setTarget(CameraTarget("0", null, portrait))
        assertFalse(closed)
        assertEquals(running, coordinator.activeMainSize)
        assertTrue(backend.events.isEmpty())
    }

    // 6. Multi-seed randomized stress test with realistic contention & arbitrary callback order

    @Test
    fun randomizedMultiSeedStressMaintainsAllStateMachineInvariants() {
        val caps = FakeCapabilities(
            pairs = setOf(setOf("0", "1")),
            sizes = defaultSizes,
            mandatory = mapOf(
                "0" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
                "1" to listOf(PixelSize(640, 480), PixelSize(1280, 720)),
                "2" to listOf(PixelSize(640, 480)),
            ),
            sessionFilter = { mainId, mainSize, insetId, _ ->
                setOf(mainId, insetId) == setOf("0", "1") && mainSize.width <= 1280
            },
        )
        val targets = listOf(
            CameraTarget("0", null, canvas720p),
            CameraTarget("0", "1", canvas720p),
            CameraTarget("0", "1", canvas1080p),
            CameraTarget("0", "2", canvas720p), // unsupported pair
            CameraTarget("0", "0", canvas720p), // same camera
            CameraTarget("1", null, canvas720p),
            CameraTarget("1", "0", canvas720p),
            CameraTarget(null, "1", canvas720p), // Case A
            CameraTarget(null, "0", canvas720p), // Case A
            CameraTarget(null, null, canvas720p), // None
        )

        for (seed in 1L..50L) {
            val rng = Random(seed)
            val backend = RealisticFakeBackend(allowedConcurrentPairs = setOf(setOf("0", "1")), autoComplete = false)
            var lostMain: String? = null
            val coordinator = ConcurrentCameraCoordinator(
                caps,
                backend,
                onMainLost = { lostMain = it },
                schedule = backend::schedule,
            )
            var lastTarget = targets[0]

            // Four seconds later: every camera that answers at all has answered by then.
            fun waitForSilentCameras() {
                backend.flushRandom(rng)
                backend.passTime()
                if (rng.nextBoolean()) {
                    backend.answerLate()
                }
            }

            repeat(30) {
                // Inject random transient inset failures or disconnects on some steps.
                if (rng.nextInt(10) == 0 && backend.openHandles.any { it.slot == CameraSlot.INSET }) {
                    backend.openHandles.first { it.slot == CameraSlot.INSET }.simulateLost("Camera disconnected")
                }
                if (rng.nextInt(10) == 0) {
                    backend.openHandles.firstOrNull { it.slot == CameraSlot.MAIN }?.simulateLost("Camera disconnected")
                }
                // The lost main camera is free again, or picked again by hand.
                if (lostMain != null && lostMain == lastTarget.mainCameraId && rng.nextInt(2) == 0) {
                    lostMain = null
                    coordinator.setTarget(lastTarget.copy(retryLostMain = true))
                }
                if (rng.nextInt(12) == 0) {
                    coordinator.restart(lastTarget)
                }
                backend.silentIds.clear()
                if (rng.nextInt(8) == 0) {
                    backend.silentIds += listOf("0", "1", "2").random(rng)
                }
                backend.failOpenRecoverableIds.clear()
                if (rng.nextInt(12) == 0) {
                    backend.failOpenRecoverableIds += listOf("0", "1").random(rng)
                }
                if (rng.nextInt(6) == 0) {
                    waitForSilentCameras()
                }
                if (rng.nextInt(12) == 0) {
                    backend.failConfigureIds.add("1")
                } else {
                    backend.failConfigureIds.remove("1")
                }

                lastTarget = targets[rng.nextInt(targets.size)]
                coordinator.setTarget(lastTarget)

                // Interleave 0..3 random-order async callback completions.
                repeat(rng.nextInt(4)) {
                    backend.stepRandom(rng)
                }
            }

            // Settle onto a final clean target with main available.
            backend.failOpenIds.clear()
            backend.failOpenRecoverableIds.clear()
            backend.failConfigureIds.clear()
            backend.silentIds.clear()
            val finalTarget = targets[rng.nextInt(targets.size)]
            if (finalTarget == lastTarget) {
                // A refused inset stays off for the same pair until somebody restarts the cameras.
                coordinator.restart(finalTarget)
            } else {
                coordinator.setTarget(finalTarget.copy(retryLostMain = true))
            }
            waitForSilentCameras()
            backend.flushRandom(rng)

            // Invariant 1: NEVER two unfinished opens of one physical device.
            assertTrue(backend.violations.isEmpty(), "Seed $seed violated device contention: ${backend.violations}")

            // Invariant 2: Last target always wins & main always ends up running if requested and available.
            assertEquals(finalTarget.mainCameraId, coordinator.activeMainId, "Seed $seed wrong main for $finalTarget")
            if (finalTarget.mainCameraId != null) {
                val expectedSingle = ConcurrentCameraPlanner.chooseSingleSize(
                    defaultSizes[finalTarget.mainCameraId]!!,
                    finalTarget.canvasSize,
                )
                if (finalTarget.insetCameraId == null ||
                    finalTarget.insetCameraId == finalTarget.mainCameraId ||
                    finalTarget.insetCameraId == "2"
                ) {
                    assertEquals(expectedSingle, coordinator.activeMainSize, "Seed $seed main size not restored")
                    assertNull(coordinator.activeInsetId, "Seed $seed unexpected inset")
                } else {
                    assertEquals(finalTarget.insetCameraId, coordinator.activeInsetId, "Seed $seed missing concurrent inset")
                }
            } else {
                assertEquals(finalTarget.insetCameraId, coordinator.activeInsetId, "Seed $seed wrong Case A inset")
            }

            // Invariant 3: Bounded total opens (no retry storm).
            val totalOpens = backend.openAttemptsByCamera.values.sum()
            assertTrue(totalOpens <= 80, "Seed $seed opened too many times ($totalOpens)")

            // Invariant 4: No device left open or unfinished after release().
            var releaseDone = false
            coordinator.release { releaseDone = true }
            backend.answerLate()
            backend.flushRandom(rng)
            assertTrue(releaseDone, "Seed $seed release did not complete")
            assertEquals(0, backend.openHandles.size, "Seed $seed leaked open handles")
            assertEquals(0, backend.busyCameraIds.size, "Seed $seed leaked busy cameras")
            assertEquals(0, coordinator.unfinishedDeviceCount, "Seed $seed leaked tracked devices")
        }
    }
}
