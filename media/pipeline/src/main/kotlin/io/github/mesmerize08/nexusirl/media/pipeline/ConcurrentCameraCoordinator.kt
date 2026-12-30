package io.github.mesmerize08.nexusirl.media.pipeline

/** Role of a camera handle owned by [ConcurrentCameraCoordinator]. */
enum class CameraSlot { MAIN, INSET }

/**
 * Abstraction over opening, configuring and closing Camera2 devices so the concurrent open-order,
 * contention, refusal, loss, quick-switch and release rules are tested deterministically on the JVM.
 */
interface CameraBackend {
    interface DeviceHandle {
        val cameraId: String
        val slot: CameraSlot

        /** Configures the capture session on an already-opened device. */
        fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit)

        /** Closes the device and invokes [onClosed] once closed. */
        fun close(onClosed: () -> Unit)
    }

    interface OpenCallbacks {
        fun onOpened(handle: DeviceHandle)

        /**
         * The device failed to open and is gone: a failed device that still has to close is
         * reported only after that. [recoverable] is true when the camera is likely to be free
         * again later (so the main camera registers availability recovery, matching the
         * single-camera path).
         */
        fun onOpenFailed(reason: String, recoverable: Boolean = false)

        fun onLost(reason: String)
    }

    /** Opens [cameraId] without configuring a capture session yet. */
    fun openDevice(slot: CameraSlot, cameraId: String, callbacks: OpenCallbacks)
}

/**
 * Snapshot of desired camera hardware targets (null means that slot does not need a phone camera).
 * [forceMainReopen] closes a running main camera and opens it again. [retryLostMain] only gives a
 * lost main camera another try (somebody picked it again) and leaves a running one alone.
 */
data class CameraTarget(
    val mainCameraId: String?,
    val insetCameraId: String?,
    val canvasSize: PixelSize,
    val forceMainReopen: Boolean = false,
    val retryLostMain: Boolean = false,
)

/**
 * Single serialized state machine coordinating main and inset camera devices.
 *
 * Invariants:
 * - Every `openDevice()` is tracked in [liveDevices] from call until `onOpenFailed()` or `onClosed()`,
 *   even after becoming stale or aborted.
 * - No replacement `openDevice()` starts while any device is opening, aborting, or closing; when
 *   all outstanding transitions finish, [drain] reconciles once against the single latest [desired].
 * - Case B opens both devices before configuring either capture session.
 * - Inset refusal or loss keeps the main camera running (or opens it alone once) and suppresses
 *   that pair until the target changes or [restart] is called.
 * - Main returns to its single-camera size after an inset is removed, refused, or lost, but only
 *   when that size actually differs from the running concurrent size.
 */
class ConcurrentCameraCoordinator(
    private val capabilities: ConcurrentCameraCapabilities,
    private val backend: CameraBackend,
    private val onInsetStatus: (String?) -> Unit = {},
    private val onMainError: (String) -> Unit = {},
    private val onMainLost: (String) -> Unit = {},
    private val onPairConfigured: (mainId: String?, mainSize: PixelSize?, insetId: String?, insetSize: PixelSize?) -> Unit =
        { _, _, _, _ -> },
    private val onInsetCleared: () -> Unit = {},
    /** Runs an action later on the coordinator's thread; bounds an open that never answers. */
    private val schedule: (delayMillis: Long, action: () -> Unit) -> Unit = { _, _ -> },
) {
    private enum class DevicePhase { OPENING, OPEN_UNCONFIGURED, CONFIGURING, ACTIVE, CLOSING }

    private class TrackedDevice(
        val slot: CameraSlot,
        val cameraId: String,
        val attemptId: Long,
        var plannedSize: PixelSize,
        var isConcurrentAttempt: Boolean,
        /** Already ran before the coordinator existed, at a size it did not choose. */
        val adopted: Boolean = false,
    ) {
        var phase: DevicePhase = DevicePhase.OPENING
        var handle: CameraBackend.DeviceHandle? = null
        var abortRequested: Boolean = false
    }

    private sealed class WantedState {
        data object Idle : WantedState()
        data class MainOnly(val mainId: String, val mainSize: PixelSize, val insetStatus: String? = null) : WantedState()

        data class InsetOnly(val insetId: String, val insetSize: PixelSize) : WantedState()
        data class Concurrent(val mainId: String, val mainSize: PixelSize, val insetId: String, val insetSize: PixelSize) : WantedState()
    }

    private data class PairKey(val mainId: String?, val insetId: String)
    private data class SuppressedFailure(val key: PairKey, val reason: String)

    private var released = false
    private var attemptGeneration = 0L
    private var desired: CameraTarget? = null
    private var precomputedPlan: Pair<PairKey, ConcurrentPairPlan>? = null
    private val liveDevices = LinkedHashSet<TrackedDevice>()
    private var suppressedFailure: SuppressedFailure? = null
    private var mainAwaitingExternalRecovery = false
    private var lastLostMainId: String? = null
    private var lastStatus: String? = null
    private var statusInitialized = false
    private val releaseCallbacks = ArrayList<() -> Unit>()

    private val activeMainDevice: TrackedDevice?
        get() = liveDevices.firstOrNull { it.slot == CameraSlot.MAIN && it.phase == DevicePhase.ACTIVE && !it.abortRequested }

    private val activeInsetDevice: TrackedDevice?
        get() = liveDevices.firstOrNull { it.slot == CameraSlot.INSET && it.phase == DevicePhase.ACTIVE && !it.abortRequested }

    /** Active main camera id once configured (null when none, opening, or closing). */
    val activeMainId: String?
        get() = activeMainDevice?.cameraId

    /** Active inset camera id once configured (null when none, same-camera, opening, or closing). */
    val activeInsetId: String?
        get() = activeInsetDevice?.cameraId

    /** Active main camera size once configured. */
    val activeMainSize: PixelSize?
        get() = activeMainDevice?.plannedSize

    /** Active inset camera size once configured. */
    val activeInsetSize: PixelSize?
        get() = activeInsetDevice?.plannedSize

    /**
     * Derived directly from live state and the latest target: true when the inset widget should
     * draw the running main camera's texture with zero second open.
     */
    val usingSameCamera: Boolean
        get() {
            val main = activeMainDevice ?: return false
            val target = desired ?: return false
            return target.mainCameraId != null &&
                target.insetCameraId != null &&
                target.mainCameraId == target.insetCameraId &&
                main.cameraId == target.mainCameraId
        }

    /** Number of currently opened (not yet closed) devices tracked by the coordinator. */
    val openDeviceCount: Int
        get() = liveDevices.count { it.handle != null && it.phase != DevicePhase.CLOSING }

    /** Total tracked devices including opening and closing ones (0 when completely idle). */
    val unfinishedDeviceCount: Int
        get() = liveDevices.size

    /**
     * Adopts an already-running single main camera (opened before any widget existed) into the
     * coordinator without closing it, preserving torch, zoom, and live frames when adding a
     * same-camera, unsupported, or None widget.
     */
    fun adoptRunningMain(handle: CameraBackend.DeviceHandle, size: PixelSize) {
        if (released || liveDevices.isNotEmpty()) {
            return
        }
        val tracked = TrackedDevice(
            slot = CameraSlot.MAIN,
            cameraId = handle.cameraId,
            attemptId = ++attemptGeneration,
            plannedSize = size,
            isConcurrentAttempt = false,
            adopted = true,
        ).apply {
            this.handle = handle
            this.phase = DevicePhase.ACTIVE
        }
        liveDevices += tracked
    }

    /** Notifies the coordinator that an adopted main camera was lost externally. */
    fun notifyAdoptedMainLost(cameraId: String, reason: String) {
        val device = liveDevices.firstOrNull { it.slot == CameraSlot.MAIN && it.cameraId == cameraId } ?: return
        handleLost(device, reason)
    }

    /**
     * Sets the single latest desired camera target and reconciles once any outstanding opens or
     * closes finish. An optional [plan] precomputed off the GL thread avoids blocking GL with
     * synchronous `isConcurrentSessionConfigurationSupported` IPCs.
     */
    fun setTarget(target: CameraTarget, plan: ConcurrentPairPlan? = null) {
        if (released) {
            return
        }
        val pairKey = target.insetCameraId?.let { PairKey(target.mainCameraId, it) }
        if (pairKey != suppressedFailure?.key) {
            suppressedFailure = null
        }
        if (mainAwaitingExternalRecovery && target.retryLostMain) {
            // Another app held the cameras, so the pair failed for that reason: try it again too.
            suppressedFailure = null
        }
        if (target.forceMainReopen || target.retryLostMain || target.mainCameraId != lastLostMainId) {
            mainAwaitingExternalRecovery = false
            lastLostMainId = null
        }
        // A reopen that still waits for a close must survive a newer target for the same camera.
        val reopenPending = desired?.forceMainReopen == true && desired?.mainCameraId == target.mainCameraId
        desired = if (reopenPending) target.copy(forceMainReopen = true) else target
        precomputedPlan = if (pairKey != null && plan != null) pairKey to plan else null
        drain()
    }

    /** Clears remembered inset failures and external recovery hold, then reconciles once. */
    fun restart(target: CameraTarget? = null, plan: ConcurrentPairPlan? = null) {
        if (released) {
            return
        }
        suppressedFailure = null
        mainAwaitingExternalRecovery = false
        lastLostMainId = null
        val updated = (target ?: desired)?.copy(forceMainReopen = true)
        desired = updated
        val pairKey = updated?.insetCameraId?.let { PairKey(updated.mainCameraId, it) }
        precomputedPlan = if (pairKey != null && plan != null) pairKey to plan else null
        drain()
    }

    /** Closes/aborts all tracked devices and runs [onDone] once every device has closed. */
    fun release(onDone: () -> Unit = {}) {
        if (released) {
            if (liveDevices.isEmpty()) {
                onDone()
            } else {
                releaseCallbacks += onDone
            }
            return
        }
        released = true
        desired = null
        precomputedPlan = null
        attemptGeneration++
        onInsetCleared()
        if (liveDevices.isEmpty()) {
            onDone()
            return
        }
        releaseCallbacks += onDone
        liveDevices.toList().forEach { abortDevice(it) }
        if (liveDevices.isEmpty()) {
            flushReleaseCallbacks()
        }
    }

    private fun reportStatus(message: String?) {
        if (!statusInitialized || lastStatus != message) {
            statusInitialized = true
            lastStatus = message
            onInsetStatus(message)
        }
    }

    /**
     * The size the main camera runs at when it is alone. An adopted camera keeps the size it
     * already delivers: reopening it for another one would drop its zoom and torch for nothing.
     */
    private fun resolveSingleMainSize(mainId: String, canvasSize: PixelSize): PixelSize =
        liveDevices.firstOrNull { it.adopted && it.cameraId == mainId && !it.abortRequested }?.plannedSize
            ?: ConcurrentCameraPlanner.chooseSingleSize(capabilities.outputSizes(mainId), canvasSize)

    private fun computeWanted(target: CameraTarget?): WantedState {
        if (target == null) {
            return WantedState.Idle
        }
        val mainId = target.mainCameraId
        val insetId = target.insetCameraId
        if (mainId == null && insetId == null) {
            return WantedState.Idle
        }
        if (insetId == null) {
            return WantedState.MainOnly(mainId!!, resolveSingleMainSize(mainId, target.canvasSize), insetStatus = null)
        }
        val key = PairKey(mainId, insetId)
        val suppressed = suppressedFailure
        if (suppressed != null && suppressed.key == key) {
            return if (mainId != null) {
                WantedState.MainOnly(mainId, resolveSingleMainSize(mainId, target.canvasSize), insetStatus = suppressed.reason)
            } else {
                WantedState.Idle
            }
        }
        val plan = precomputedPlan?.takeIf { it.first == key }?.second
            ?: ConcurrentCameraPlanner.plan(mainId, insetId, target.canvasSize, capabilities)
        return when (plan) {
            is ConcurrentPairPlan.SameCamera ->
                WantedState.MainOnly(plan.cameraId, resolveSingleMainSize(plan.cameraId, target.canvasSize), insetStatus = null)
            is ConcurrentPairPlan.SingleInset ->
                WantedState.InsetOnly(plan.insetId, plan.insetSize)
            is ConcurrentPairPlan.ConcurrentPair ->
                WantedState.Concurrent(plan.mainId, plan.mainSize, plan.insetId, plan.insetSize)
            is ConcurrentPairPlan.Unsupported -> {
                if (mainId != null) {
                    WantedState.MainOnly(mainId, resolveSingleMainSize(mainId, target.canvasSize), insetStatus = plan.reason)
                } else {
                    reportStatus(plan.reason)
                    WantedState.Idle
                }
            }
        }
    }

    /**
     * Single serialized reconciliation gate: waits until every aborted, closing, or opening device
     * settles, then reconciles once against the single latest [desired].
     */
    private fun drain() {
        if (released) {
            liveDevices.toList().forEach { abortDevice(it) }
            if (liveDevices.isEmpty()) {
                flushReleaseCallbacks()
            }
            return
        }
        // Wait if any device is already closing or aborted; never start a new open until it finishes.
        if (liveDevices.any { it.abortRequested || it.phase == DevicePhase.CLOSING }) {
            return
        }
        val target = desired
        val forceMain = target?.forceMainReopen == true
        val wanted = computeWanted(target)

        // Check if current live devices already match the wanted state (or can smoothly exit Case B).
        val curMain = liveDevices.firstOrNull { it.slot == CameraSlot.MAIN }
        val curInset = liveDevices.firstOrNull { it.slot == CameraSlot.INSET }

        if (!forceMain && matchesLive(wanted, curMain, curInset)) {
            when (wanted) {
                WantedState.Idle -> if (suppressedFailure == null) reportStatus(null)
                is WantedState.MainOnly -> reportStatus(wanted.insetStatus)
                is WantedState.InsetOnly -> reportStatus(null)
                is WantedState.Concurrent -> if (curInset?.phase == DevicePhase.ACTIVE) reportStatus(null)
            }
            return
        }

        // Smooth exit from concurrent mode -> MainOnly when main id AND single-camera size already
        // match: close ONLY the inset camera so the main picture never blinks.
        if (!forceMain &&
            wanted is WantedState.MainOnly &&
            curMain != null &&
            curInset != null &&
            curMain.cameraId == wanted.mainId &&
            curMain.plannedSize == wanted.mainSize &&
            (curMain.phase == DevicePhase.ACTIVE || curMain.phase == DevicePhase.CONFIGURING)
        ) {
            curMain.isConcurrentAttempt = false
            reportStatus(wanted.insetStatus)
            abortDevice(curInset)
            return
        }

        // Any existing live device (opening, unconfigured, configuring, or active) that does not
        // match must be aborted/closed completely before opening the new state.
        if (liveDevices.isNotEmpty()) {
            attemptGeneration++
            liveDevices.toList().forEach { abortDevice(it) }
            return
        }

        // Consume forceMainReopen once we are actually about to open from clean idle.
        if (forceMain) {
            desired = target.copy(forceMainReopen = false)
        }

        // All previous devices are fully closed: open the wanted state once.
        when (wanted) {
            WantedState.Idle -> {
                if (suppressedFailure == null) {
                    reportStatus(null)
                }
            }
            is WantedState.MainOnly -> {
                reportStatus(wanted.insetStatus)
                if (mainAwaitingExternalRecovery && wanted.mainId == lastLostMainId) {
                    return
                }
                openSingle(CameraSlot.MAIN, wanted.mainId, wanted.mainSize)
            }
            is WantedState.InsetOnly -> {
                reportStatus(null)
                openSingle(CameraSlot.INSET, wanted.insetId, wanted.insetSize)
            }
            is WantedState.Concurrent -> {
                reportStatus(null)
                if (mainAwaitingExternalRecovery && wanted.mainId == lastLostMainId) {
                    return
                }
                openConcurrentPair(wanted)
            }
        }
    }

    private fun matchesLive(wanted: WantedState, curMain: TrackedDevice?, curInset: TrackedDevice?): Boolean = when (wanted) {
        WantedState.Idle -> curMain == null && curInset == null
        is WantedState.MainOnly ->
            curMain != null &&
                curInset == null &&
                curMain.cameraId == wanted.mainId &&
                curMain.plannedSize == wanted.mainSize
        is WantedState.InsetOnly ->
            curMain == null &&
                curInset != null &&
                curInset.cameraId == wanted.insetId &&
                curInset.plannedSize == wanted.insetSize
        is WantedState.Concurrent ->
            curMain != null &&
                curInset != null &&
                curMain.cameraId == wanted.mainId &&
                curMain.plannedSize == wanted.mainSize &&
                curInset.cameraId == wanted.insetId &&
                curInset.plannedSize == wanted.insetSize
    }

    private fun openSingle(slot: CameraSlot, cameraId: String, size: PixelSize) {
        val gen = ++attemptGeneration
        val device = TrackedDevice(slot, cameraId, gen, size, isConcurrentAttempt = false)
        liveDevices += device
        open(device)
    }

    /**
     * Opens [device], but never waits for it without end: a callback that does not come counts as
     * a refusal, so later switches go on. If the camera opens after all, [handleOpened] closes it.
     */
    private fun open(device: TrackedDevice) {
        schedule(OPEN_TIMEOUT_MILLIS) {
            if (device.phase == DevicePhase.OPENING) {
                handleOpenFailed(device, "Camera did not open", recoverable = true)
            }
        }
        backend.openDevice(device.slot, device.cameraId, callbacksFor(device))
    }

    /**
     * Case B: Android Camera2 requires opening BOTH devices before calling `createCaptureSession`
     * on either. Both opens share [attemptGeneration] and stay tracked in [liveDevices].
     */
    private fun openConcurrentPair(wanted: WantedState.Concurrent) {
        val gen = ++attemptGeneration
        val mainDev = TrackedDevice(CameraSlot.MAIN, wanted.mainId, gen, wanted.mainSize, isConcurrentAttempt = true)
        val insetDev = TrackedDevice(CameraSlot.INSET, wanted.insetId, gen, wanted.insetSize, isConcurrentAttempt = true)
        liveDevices += mainDev
        liveDevices += insetDev
        open(mainDev)
        // If main failed synchronously inside openDevice, inset was already aborted/removed.
        if (!insetDev.abortRequested && insetDev.attemptId == attemptGeneration) {
            open(insetDev)
        } else {
            liveDevices.remove(insetDev)
            drain()
        }
    }

    private fun callbacksFor(device: TrackedDevice): CameraBackend.OpenCallbacks = object : CameraBackend.OpenCallbacks {
        override fun onOpened(handle: CameraBackend.DeviceHandle) = handleOpened(device, handle)

        override fun onOpenFailed(reason: String, recoverable: Boolean) = handleOpenFailed(device, reason, recoverable)

        override fun onLost(reason: String) = handleLost(device, reason)
    }

    private fun handleOpened(device: TrackedDevice, handle: CameraBackend.DeviceHandle) {
        if (device !in liveDevices) {
            // Defensive: never leak a handle even if callback arrived unexpectedly.
            handle.close {}
            return
        }
        device.handle = handle
        device.phase = DevicePhase.OPEN_UNCONFIGURED
        if (released || device.abortRequested || device.attemptId != attemptGeneration) {
            beginClose(device)
            return
        }
        if (!device.isConcurrentAttempt) {
            startConfigure(device)
            return
        }
        // Concurrent pair: wait for both devices to open before configuring either session.
        val siblingSlot = if (device.slot == CameraSlot.MAIN) CameraSlot.INSET else CameraSlot.MAIN
        val sibling = liveDevices.firstOrNull { it.slot == siblingSlot && it.attemptId == device.attemptId }
        when {
            sibling == null -> {
                if (device.slot == CameraSlot.MAIN) {
                    // Inset already failed to open: configure main alone at full single-camera size.
                    val singleSize = resolveSingleMainSize(device.cameraId, desired?.canvasSize ?: device.plannedSize)
                    device.plannedSize = singleSize
                    device.isConcurrentAttempt = false
                    startConfigure(device)
                } else {
                    // Main already failed or was lost: never configure inset against a missing main.
                    beginClose(device)
                }
            }
            sibling.abortRequested || sibling.phase == DevicePhase.CLOSING -> {
                beginClose(device)
            }
            sibling.phase == DevicePhase.OPEN_UNCONFIGURED -> {
                // Both devices are open: now configure both capture sessions.
                val mainDev = if (device.slot == CameraSlot.MAIN) device else sibling
                val insetDev = if (device.slot == CameraSlot.INSET) device else sibling
                startConfigure(mainDev)
                if (insetDev in liveDevices && !insetDev.abortRequested && insetDev.phase == DevicePhase.OPEN_UNCONFIGURED) {
                    startConfigure(insetDev)
                }
            }
            else -> {
                // Sibling is still OPENING: wait for its onOpened or onOpenFailed.
            }
        }
    }

    private fun handleOpenFailed(device: TrackedDevice, reason: String, recoverable: Boolean) {
        if (device !in liveDevices) {
            return
        }
        liveDevices.remove(device)
        if (released || device.abortRequested || device.attemptId != attemptGeneration) {
            drain()
            return
        }
        if (device.slot == CameraSlot.INSET) {
            val pairKey = PairKey(desired?.mainCameraId, device.cameraId)
            recordInsetFailure(pairKey, calmInsetReason(reason))
            onInsetCleared()
            if (device.isConcurrentAttempt) {
                val mainSibling = liveDevices.firstOrNull {
                    it.slot == CameraSlot.MAIN && it.attemptId == device.attemptId && !it.abortRequested
                }
                if (mainSibling != null && mainSibling.phase == DevicePhase.OPEN_UNCONFIGURED) {
                    // Main already opened and was waiting for inset: configure main alone at full size.
                    val singleSize = resolveSingleMainSize(mainSibling.cameraId, desired?.canvasSize ?: mainSibling.plannedSize)
                    mainSibling.plannedSize = singleSize
                    mainSibling.isConcurrentAttempt = false
                    startConfigure(mainSibling)
                    return
                }
            }
            drain()
            return
        }
        // MAIN failed to open.
        if (device.isConcurrentAttempt) {
            // Suppress this concurrent pair, close/abort inset, and let drain() try MainOnly ONCE.
            val insetId = liveDevices.firstOrNull { it.slot == CameraSlot.INSET && it.attemptId == device.attemptId }?.cameraId
                ?: desired?.insetCameraId
            if (insetId != null) {
                recordInsetFailure(PairKey(device.cameraId, insetId), ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED)
            }
            onInsetCleared()
            attemptGeneration++
            liveDevices.toList().forEach { abortDevice(it) }
            drain()
            return
        }
        // Single-mode MAIN open failed: stop retrying and report error (+ onLost if async device failure).
        mainAwaitingExternalRecovery = true
        lastLostMainId = device.cameraId
        onMainError(reason)
        if (recoverable) {
            onMainLost(device.cameraId)
        }
        drain()
    }

    private fun startConfigure(device: TrackedDevice) {
        val handle = device.handle ?: return
        device.phase = DevicePhase.CONFIGURING
        val size = device.plannedSize
        handle.configureSession(
            size,
            onConfigured = {
                if (released || device.abortRequested || device.phase != DevicePhase.CONFIGURING || device !in liveDevices) {
                    return@configureSession
                }
                device.phase = DevicePhase.ACTIVE
                val liveMain = activeMainDevice
                val liveInset = activeInsetDevice
                if (liveInset != null) {
                    reportStatus(null)
                }
                onPairConfigured(liveMain?.cameraId, liveMain?.plannedSize, liveInset?.cameraId, liveInset?.plannedSize)
                drain()
            },
            onConfigureFailed = { reason ->
                if (released || device.abortRequested || device !in liveDevices) {
                    return@configureSession
                }
                if (device.slot == CameraSlot.INSET) {
                    val pairKey = PairKey(desired?.mainCameraId, device.cameraId)
                    recordInsetFailure(pairKey, calmInsetReason(reason))
                    beginClose(device)
                    return@configureSession
                }
                // MAIN session configuration failed.
                if (device.isConcurrentAttempt) {
                    val insetId = liveDevices.firstOrNull { it.slot == CameraSlot.INSET }?.cameraId ?: desired?.insetCameraId
                    if (insetId != null) {
                        recordInsetFailure(PairKey(device.cameraId, insetId), ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED)
                    }
                    onInsetCleared()
                    attemptGeneration++
                    liveDevices.toList().forEach { abortDevice(it) }
                    drain()
                    return@configureSession
                }
                mainAwaitingExternalRecovery = true
                lastLostMainId = device.cameraId
                onMainError(reason)
                onMainLost(device.cameraId)
                beginClose(device)
            },
        )
    }

    private fun handleLost(device: TrackedDevice, reason: String) {
        if (released || device.abortRequested || device !in liveDevices) {
            return
        }
        if (device.slot == CameraSlot.INSET) {
            // Inset lost: close ONLY inset (drain restores main size if downscaled), no retry storm.
            val pairKey = PairKey(desired?.mainCameraId, device.cameraId)
            recordInsetFailure(pairKey, calmInsetReason(reason))
            beginClose(device)
            return
        }
        // MAIN lost at any phase (including while inset is OPENING or CONFIGURING):
        // invalidate generation and abort/close ALL devices so a late inset can never configure.
        attemptGeneration++
        mainAwaitingExternalRecovery = true
        lastLostMainId = device.cameraId
        onInsetCleared()
        liveDevices.toList().forEach { abortDevice(it) }
        onMainError(reason)
        onMainLost(device.cameraId)
        drain()
    }

    private fun abortDevice(device: TrackedDevice) {
        device.abortRequested = true
        if (device.slot == CameraSlot.INSET) {
            onInsetCleared()
        }
        if (device.handle != null && device.phase != DevicePhase.CLOSING) {
            beginClose(device)
        }
    }

    private fun beginClose(device: TrackedDevice) {
        if (device.phase == DevicePhase.CLOSING) {
            return
        }
        device.phase = DevicePhase.CLOSING
        device.abortRequested = true
        if (device.slot == CameraSlot.INSET) {
            onInsetCleared()
        }
        val handle = device.handle
        if (handle == null) {
            liveDevices.remove(device)
            drain()
            return
        }
        handle.close {
            liveDevices.remove(device)
            drain()
        }
    }

    private fun recordInsetFailure(key: PairKey, message: String) {
        suppressedFailure = SuppressedFailure(key, message)
        reportStatus(message)
    }

    private fun flushReleaseCallbacks() {
        val callbacks = releaseCallbacks.toList()
        releaseCallbacks.clear()
        callbacks.forEach { it() }
    }

    private fun calmInsetReason(raw: String): String = when {
        raw.contains("permission", ignoreCase = true) -> "Second camera needs camera permission"
        raw.contains("disconnect", ignoreCase = true) -> "Second camera disconnected"
        raw.contains("Session", ignoreCase = true) || raw.contains("config", ignoreCase = true) ->
            "Second camera could not start with this camera"
        else -> "Second camera unavailable"
    }

    internal companion object {
        /** A camera opens in well under a second; this only guards against a lost callback. */
        const val OPEN_TIMEOUT_MILLIS = 4_000L
    }
}
