package io.github.mesmerize08.nexusirl.media.pipeline

/** Role of a camera handle owned by [ConcurrentCameraCoordinator]. */
enum class CameraSlot { MAIN, INSET }

/**
 * Abstraction over opening, configuring and closing Camera2 devices so the concurrent open-order,
 * refusal, loss, quick-switch and release rules are tested deterministically on the JVM.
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
        fun onOpenFailed(reason: String)
        fun onLost(reason: String)
    }

    /** Opens [cameraId] without configuring a capture session yet. */
    fun openDevice(slot: CameraSlot, cameraId: String, callbacks: OpenCallbacks)
}

/** Snapshot of desired camera hardware targets (null means that slot does not need a phone camera). */
data class CameraTarget(
    val mainCameraId: String?,
    val insetCameraId: String?,
    val canvasSize: PixelSize,
    val forceMainReopen: Boolean = false,
)

/**
 * Coordinates opening, configuring, switching and closing main + inset cameras.
 *
 * Guarantees:
 * - Same camera (`main == inset`) opens only main (zero second open).
 * - Case A (`main == null, inset != null`) opens only inset.
 * - Case B (`main != null, inset != null, main != inset`) closes any open cameras first, validates
 *   the pair and sizes via [ConcurrentCameraPlanner], opens BOTH devices before configuring either
 *   capture session, and falls back to main-only on refusal or loss without retrying in a loop.
 * - Every callback is guarded by a monotonic generation so stale callbacks never disturb a newer
 *   camera.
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
) {
    private sealed class WantedState {
        data object Idle : WantedState()
        data class MainOnly(val mainId: String, val mainSize: PixelSize, val sameCamera: Boolean, val insetStatus: String? = null) :
            WantedState()

        data class InsetOnly(val insetId: String, val insetSize: PixelSize) : WantedState()
        data class Concurrent(val mainId: String, val mainSize: PixelSize, val insetId: String, val insetSize: PixelSize) : WantedState()
    }

    private class PendingConcurrent(
        val gen: Long,
        val mainId: String,
        val mainSize: PixelSize,
        val insetId: String,
        val insetSize: PixelSize,
        val singleMainSize: PixelSize,
    ) {
        var mainHandle: CameraBackend.DeviceHandle? = null
        var insetHandle: CameraBackend.DeviceHandle? = null
        var mainFailed = false
        var insetFailed = false
        var sessionsStarted = false
        var mainConfigured = false
        var insetConfigured = false
    }

    private data class InsetFailureKey(val mainId: String?, val insetId: String)

    private var released = false
    private var generation = 0L
    private var desired: CameraTarget? = null
    private var mainHandle: CameraBackend.DeviceHandle? = null
    private var insetHandle: CameraBackend.DeviceHandle? = null
    private var closingCount = 0
    private var pendingConcurrent: PendingConcurrent? = null
    private var openingSingleSlot: CameraSlot? = null
    private var openingSingleCameraId: String? = null
    private var lastStatus: String? = null
    private var statusInitialized = false
    private var failedInsetKey: InsetFailureKey? = null
    private var failedInsetReason: String? = null
    private val releaseCallbacks = ArrayList<() -> Unit>()

    /** Active main camera id once open/configured (null when none or closing). */
    var activeMainId: String? = null
        private set

    /** Active inset camera id once open/configured (null when none, same-camera, or closing). */
    var activeInsetId: String? = null
        private set

    /** True when the inset widget should draw the main camera's texture (no second open). */
    var usingSameCamera: Boolean = false
        private set

    /** Last active sizes chosen for main and inset. */
    var activeMainSize: PixelSize? = null
        private set
    var activeInsetSize: PixelSize? = null
        private set

    /** Number of currently open (not yet closed) handles tracked by the coordinator. */
    val openDeviceCount: Int
        get() = (if (mainHandle != null) 1 else 0) + (if (insetHandle != null) 1 else 0)

    /** True while any camera is open, opening or closing under coordinator control. */
    val isBusy: Boolean
        get() = openDeviceCount > 0 || closingCount > 0 || pendingConcurrent != null || openingSingleSlot != null

    /** Updates the desired camera pair and reconciles hardware state. */
    fun setTarget(target: CameraTarget) {
        if (released) {
            return
        }
        val key = target.insetCameraId?.let { InsetFailureKey(target.mainCameraId, it) }
        if (key != failedInsetKey) {
            failedInsetKey = null
            failedInsetReason = null
        }
        desired = target
        reconcile()
    }

    /** Clears remembered inset failures (e.g. after camera permission granted) and re-reconciles. */
    fun restart() {
        if (released) {
            return
        }
        failedInsetKey = null
        failedInsetReason = null
        desired = desired?.copy(forceMainReopen = true)
        reconcile()
    }

    /** Closes all open cameras and runs [onDone] once every device has closed. */
    fun release(onDone: () -> Unit = {}) {
        if (released) {
            if (closingCount == 0 && openDeviceCount == 0) {
                onDone()
            } else {
                releaseCallbacks += onDone
            }
            return
        }
        released = true
        desired = null
        generation++
        pendingConcurrent = null
        openingSingleSlot = null
        openingSingleCameraId = null
        activeMainId = null
        activeInsetId = null
        activeMainSize = null
        activeInsetSize = null
        usingSameCamera = false
        onInsetCleared()
        val handles = listOfNotNull(mainHandle, insetHandle)
        mainHandle = null
        insetHandle = null
        if (handles.isEmpty() && closingCount == 0) {
            onDone()
            return
        }
        releaseCallbacks += onDone
        handles.forEach { closeTracked(it) }
    }

    private fun reportStatus(message: String?) {
        if (!statusInitialized || lastStatus != message) {
            statusInitialized = true
            lastStatus = message
            onInsetStatus(message)
        }
    }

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
            val size = ConcurrentCameraPlanner.chooseSingleSize(capabilities.outputSizes(mainId!!), target.canvasSize)
            return WantedState.MainOnly(mainId, size, sameCamera = false, insetStatus = null)
        }
        // If this exact inset pair already failed or was lost, keep main running without retrying.
        val failureKey = InsetFailureKey(mainId, insetId)
        if (failureKey == failedInsetKey) {
            return if (mainId != null) {
                val size = ConcurrentCameraPlanner.chooseSingleSize(capabilities.outputSizes(mainId), target.canvasSize)
                WantedState.MainOnly(mainId, size, sameCamera = false, insetStatus = failedInsetReason)
            } else {
                WantedState.Idle
            }
        }
        return when (val plan = ConcurrentCameraPlanner.plan(mainId, insetId, target.canvasSize, capabilities)) {
            is ConcurrentPairPlan.SameCamera -> {
                val size = ConcurrentCameraPlanner.chooseSingleSize(capabilities.outputSizes(plan.cameraId), target.canvasSize)
                WantedState.MainOnly(plan.cameraId, size, sameCamera = true, insetStatus = null)
            }
            is ConcurrentPairPlan.SingleInset -> WantedState.InsetOnly(plan.insetId, plan.insetSize)
            is ConcurrentPairPlan.ConcurrentPair ->
                WantedState.Concurrent(plan.mainId, plan.mainSize, plan.insetId, plan.insetSize)
            is ConcurrentPairPlan.Unsupported -> {
                if (mainId != null) {
                    val size = ConcurrentCameraPlanner.chooseSingleSize(capabilities.outputSizes(mainId), target.canvasSize)
                    WantedState.MainOnly(mainId, size, sameCamera = false, insetStatus = plan.reason)
                } else {
                    reportStatus(plan.reason)
                    WantedState.Idle
                }
            }
        }
    }

    private fun reconcile() {
        if (released) {
            if (closingCount == 0 && openDeviceCount == 0) {
                flushReleaseCallbacks()
            }
            return
        }
        if (closingCount > 0) {
            return
        }
        val target = desired
        val forceMain = target?.forceMainReopen == true
        if (forceMain) {
            desired = target.copy(forceMainReopen = false)
        }
        val wanted = computeWanted(desired)

        // 1. Check if current hardware state already matches wanted.
        if (!forceMain && pendingConcurrent == null && openingSingleSlot == null) {
            when (wanted) {
                WantedState.Idle -> if (mainHandle == null && insetHandle == null) {
                    usingSameCamera = false
                    if (failedInsetKey == null) reportStatus(null)
                    return
                }
                is WantedState.MainOnly -> {
                    if (mainHandle?.cameraId == wanted.mainId && insetHandle == null) {
                        usingSameCamera = wanted.sameCamera
                        reportStatus(wanted.insetStatus)
                        return
                    }
                    // Smooth exit from concurrent mode to main-only on the same main camera:
                    // close ONLY the inset camera so the main picture never blinks.
                    if (mainHandle?.cameraId == wanted.mainId && insetHandle != null) {
                        val oldInset = insetHandle!!
                        insetHandle = null
                        activeInsetId = null
                        activeInsetSize = null
                        usingSameCamera = wanted.sameCamera
                        onInsetCleared()
                        reportStatus(wanted.insetStatus)
                        closeTracked(oldInset)
                        return
                    }
                }
                is WantedState.InsetOnly -> {
                    if (mainHandle == null && insetHandle?.cameraId == wanted.insetId) {
                        usingSameCamera = false
                        reportStatus(null)
                        return
                    }
                }
                is WantedState.Concurrent -> {
                    if (mainHandle?.cameraId == wanted.mainId && insetHandle?.cameraId == wanted.insetId) {
                        usingSameCamera = false
                        reportStatus(null)
                        return
                    }
                }
            }
        }

        // 2. Check if an in-flight open already matches wanted (avoid aborting an identical open).
        if (!forceMain) {
            val inflight = pendingConcurrent
            if (inflight != null &&
                wanted is WantedState.Concurrent &&
                inflight.mainId == wanted.mainId &&
                inflight.insetId == wanted.insetId
            ) {
                return
            }
            if (openingSingleSlot == CameraSlot.MAIN && wanted is WantedState.MainOnly && openingSingleCameraId == wanted.mainId) {
                usingSameCamera = wanted.sameCamera
                reportStatus(wanted.insetStatus)
                return
            }
            if (openingSingleSlot == CameraSlot.INSET && wanted is WantedState.InsetOnly && openingSingleCameraId == wanted.insetId) {
                return
            }
        }

        // 3. Any open handles or mismatched in-flight opens must be closed/cancelled first.
        if (mainHandle != null || insetHandle != null || pendingConcurrent != null || openingSingleSlot != null) {
            generation++
            pendingConcurrent = null
            openingSingleSlot = null
            openingSingleCameraId = null
            val toClose = listOfNotNull(mainHandle, insetHandle)
            mainHandle = null
            insetHandle = null
            activeMainId = null
            activeInsetId = null
            activeMainSize = null
            activeInsetSize = null
            usingSameCamera = false
            onInsetCleared()
            if (toClose.isNotEmpty()) {
                toClose.forEach { closeTracked(it) }
                return
            }
        }

        // 4. All previous cameras are closed: start opening the wanted state.
        when (wanted) {
            WantedState.Idle -> {
                if (failedInsetKey == null) {
                    reportStatus(null)
                }
            }
            is WantedState.MainOnly -> {
                reportStatus(wanted.insetStatus)
                openMainOnly(wanted)
            }
            is WantedState.InsetOnly -> {
                reportStatus(null)
                openInsetOnly(wanted)
            }
            is WantedState.Concurrent -> {
                reportStatus(null)
                openConcurrentPair(wanted)
            }
        }
    }

    private fun openMainOnly(wanted: WantedState.MainOnly) {
        val gen = ++generation
        openingSingleSlot = CameraSlot.MAIN
        openingSingleCameraId = wanted.mainId
        backend.openDevice(
            CameraSlot.MAIN,
            wanted.mainId,
            object : CameraBackend.OpenCallbacks {
                override fun onOpened(handle: CameraBackend.DeviceHandle) {
                    if (gen != generation || released) {
                        closeSilently(handle)
                        return
                    }
                    openingSingleSlot = null
                    openingSingleCameraId = null
                    mainHandle = handle
                    handle.configureSession(
                        wanted.mainSize,
                        onConfigured = {
                            if (gen != generation || released || mainHandle !== handle) {
                                return@configureSession
                            }
                            activeMainId = wanted.mainId
                            activeMainSize = wanted.mainSize
                            activeInsetId = null
                            activeInsetSize = null
                            usingSameCamera = wanted.sameCamera
                            onPairConfigured(wanted.mainId, wanted.mainSize, null, null)
                        },
                        onConfigureFailed = { reason ->
                            if (gen != generation || released || mainHandle !== handle) {
                                return@configureSession
                            }
                            mainHandle = null
                            activeMainId = null
                            activeMainSize = null
                            usingSameCamera = false
                            onMainError(reason)
                            closeTracked(handle, reconcileWhenDone = false)
                        },
                    )
                }

                override fun onOpenFailed(reason: String) {
                    if (gen != generation || released) {
                        return
                    }
                    openingSingleSlot = null
                    openingSingleCameraId = null
                    activeMainId = null
                    usingSameCamera = false
                    onMainError(reason)
                }

                override fun onLost(reason: String) {
                    if (gen != generation || released || mainHandle == null) {
                        return
                    }
                    val lost = mainHandle!!
                    mainHandle = null
                    activeMainId = null
                    activeMainSize = null
                    usingSameCamera = false
                    onMainError(reason)
                    onMainLost(wanted.mainId)
                    closeTracked(lost, reconcileWhenDone = false)
                }
            },
        )
    }

    private fun openInsetOnly(wanted: WantedState.InsetOnly) {
        val gen = ++generation
        openingSingleSlot = CameraSlot.INSET
        openingSingleCameraId = wanted.insetId
        val failureKey = InsetFailureKey(null, wanted.insetId)
        backend.openDevice(
            CameraSlot.INSET,
            wanted.insetId,
            object : CameraBackend.OpenCallbacks {
                override fun onOpened(handle: CameraBackend.DeviceHandle) {
                    if (gen != generation || released) {
                        closeSilently(handle)
                        return
                    }
                    openingSingleSlot = null
                    openingSingleCameraId = null
                    insetHandle = handle
                    handle.configureSession(
                        wanted.insetSize,
                        onConfigured = {
                            if (gen != generation || released || insetHandle !== handle) {
                                return@configureSession
                            }
                            activeMainId = null
                            activeMainSize = null
                            activeInsetId = wanted.insetId
                            activeInsetSize = wanted.insetSize
                            usingSameCamera = false
                            reportStatus(null)
                            onPairConfigured(null, null, wanted.insetId, wanted.insetSize)
                        },
                        onConfigureFailed = { reason ->
                            if (gen != generation || released || insetHandle !== handle) {
                                return@configureSession
                            }
                            insetHandle = null
                            activeInsetId = null
                            activeInsetSize = null
                            onInsetCleared()
                            recordInsetFailure(failureKey, calmInsetReason(reason))
                            closeTracked(handle)
                        },
                    )
                }

                override fun onOpenFailed(reason: String) {
                    if (gen != generation || released) {
                        return
                    }
                    openingSingleSlot = null
                    openingSingleCameraId = null
                    activeInsetId = null
                    onInsetCleared()
                    recordInsetFailure(failureKey, calmInsetReason(reason))
                }

                override fun onLost(reason: String) {
                    if (gen != generation || released || insetHandle == null) {
                        return
                    }
                    val lost = insetHandle!!
                    insetHandle = null
                    activeInsetId = null
                    activeInsetSize = null
                    onInsetCleared()
                    recordInsetFailure(failureKey, calmInsetReason(reason))
                    closeTracked(lost)
                }
            },
        )
    }

    /**
     * Case B: Android Camera2 requires opening BOTH devices before calling `createCaptureSession`
     * on either. Both `openDevice` calls start here; `configureConcurrentSessions` runs only once
     * both `onOpened` callbacks have arrived.
     */
    private fun openConcurrentPair(wanted: WantedState.Concurrent) {
        val gen = ++generation
        val singleMainSize = ConcurrentCameraPlanner.chooseSingleSize(
            capabilities.outputSizes(wanted.mainId),
            desired?.canvasSize ?: wanted.mainSize,
        )
        val pending = PendingConcurrent(gen, wanted.mainId, wanted.mainSize, wanted.insetId, wanted.insetSize, singleMainSize)
        pendingConcurrent = pending
        val failureKey = InsetFailureKey(wanted.mainId, wanted.insetId)

        backend.openDevice(
            CameraSlot.MAIN,
            wanted.mainId,
            object : CameraBackend.OpenCallbacks {
                override fun onOpened(handle: CameraBackend.DeviceHandle) {
                    if (gen != generation || released) {
                        closeSilently(handle)
                        return
                    }
                    pending.mainHandle = handle
                    mainHandle = handle
                    if (pending.insetFailed) {
                        pendingConcurrent = null
                        configureMainFallback(gen, handle, pending.singleMainSize)
                    } else if (pending.insetHandle != null && !pending.sessionsStarted) {
                        configureConcurrentSessions(pending, failureKey)
                    }
                }

                override fun onOpenFailed(reason: String) {
                    if (gen != generation || released) {
                        return
                    }
                    pending.mainFailed = true
                    pendingConcurrent = null
                    val openInset = pending.insetHandle
                    if (openInset != null) {
                        pending.insetHandle = null
                        if (insetHandle === openInset) {
                            insetHandle = null
                        }
                        onInsetCleared()
                        closeTracked(openInset)
                    }
                    onMainError(reason)
                }

                override fun onLost(reason: String) {
                    if (gen != generation || released || mainHandle == null) {
                        return
                    }
                    pendingConcurrent = null
                    val lostMain = mainHandle!!
                    val openInset = insetHandle
                    mainHandle = null
                    insetHandle = null
                    activeMainId = null
                    activeInsetId = null
                    activeMainSize = null
                    activeInsetSize = null
                    usingSameCamera = false
                    onInsetCleared()
                    onMainError(reason)
                    onMainLost(wanted.mainId)
                    closeTracked(lostMain, reconcileWhenDone = false)
                    if (openInset != null) {
                        closeTracked(openInset, reconcileWhenDone = false)
                    }
                }
            },
        )

        backend.openDevice(
            CameraSlot.INSET,
            wanted.insetId,
            object : CameraBackend.OpenCallbacks {
                override fun onOpened(handle: CameraBackend.DeviceHandle) {
                    if (gen != generation || released || pending.mainFailed) {
                        closeSilently(handle)
                        return
                    }
                    pending.insetHandle = handle
                    insetHandle = handle
                    if (pending.mainHandle != null && !pending.sessionsStarted) {
                        configureConcurrentSessions(pending, failureKey)
                    }
                }

                override fun onOpenFailed(reason: String) {
                    if (gen != generation || released) {
                        return
                    }
                    pending.insetFailed = true
                    onInsetCleared()
                    recordInsetFailure(failureKey, calmInsetReason(reason))
                    val openedMain = pending.mainHandle
                    if (openedMain != null && !pending.sessionsStarted) {
                        pendingConcurrent = null
                        configureMainFallback(gen, openedMain, pending.singleMainSize)
                    }
                }

                override fun onLost(reason: String) {
                    if (gen != generation || released || insetHandle == null) {
                        return
                    }
                    // Inset lost: close ONLY the inset camera, keep main running, no retry storm.
                    val lostInset = insetHandle!!
                    insetHandle = null
                    activeInsetId = null
                    activeInsetSize = null
                    onInsetCleared()
                    recordInsetFailure(failureKey, calmInsetReason(reason))
                    closeTracked(lostInset)
                }
            },
        )
    }

    private fun configureConcurrentSessions(pending: PendingConcurrent, failureKey: InsetFailureKey) {
        val gen = pending.gen
        val main = pending.mainHandle ?: return
        val inset = pending.insetHandle ?: return
        pending.sessionsStarted = true
        pendingConcurrent = null

        main.configureSession(
            pending.mainSize,
            onConfigured = {
                if (gen != generation || released || mainHandle !== main) {
                    return@configureSession
                }
                pending.mainConfigured = true
                activeMainId = pending.mainId
                activeMainSize = pending.mainSize
                usingSameCamera = false
                if (pending.insetConfigured) {
                    reportStatus(null)
                    onPairConfigured(pending.mainId, pending.mainSize, pending.insetId, pending.insetSize)
                } else {
                    onPairConfigured(pending.mainId, pending.mainSize, activeInsetId, activeInsetSize)
                }
            },
            onConfigureFailed = { _ ->
                if (gen != generation || released || mainHandle !== main) {
                    return@configureSession
                }
                // Main concurrent session refused: drop inset and fall back to single main camera.
                recordInsetFailure(failureKey, ConcurrentCameraPlanner.REASON_SESSION_UNSUPPORTED)
                onInsetCleared()
                generation++
                val toClose = listOfNotNull(mainHandle, insetHandle)
                mainHandle = null
                insetHandle = null
                activeMainId = null
                activeInsetId = null
                activeMainSize = null
                activeInsetSize = null
                toClose.forEach { closeTracked(it) }
                if (toClose.isEmpty()) {
                    reconcile()
                }
            },
        )

        inset.configureSession(
            pending.insetSize,
            onConfigured = {
                if (gen != generation || released || insetHandle !== inset) {
                    return@configureSession
                }
                pending.insetConfigured = true
                activeInsetId = pending.insetId
                activeInsetSize = pending.insetSize
                usingSameCamera = false
                reportStatus(null)
                if (pending.mainConfigured) {
                    onPairConfigured(pending.mainId, pending.mainSize, pending.insetId, pending.insetSize)
                }
            },
            onConfigureFailed = { reason ->
                if (gen != generation || released || insetHandle !== inset) {
                    return@configureSession
                }
                // Inset session refused: close ONLY inset, main keeps running uninterrupted.
                insetHandle = null
                activeInsetId = null
                activeInsetSize = null
                onInsetCleared()
                recordInsetFailure(failureKey, calmInsetReason(reason))
                closeTracked(inset)
            },
        )
    }

    private fun configureMainFallback(gen: Long, main: CameraBackend.DeviceHandle, size: PixelSize) {
        main.configureSession(
            size,
            onConfigured = {
                if (gen != generation || released || mainHandle !== main) {
                    return@configureSession
                }
                activeMainId = main.cameraId
                activeMainSize = size
                activeInsetId = null
                activeInsetSize = null
                usingSameCamera = false
                onPairConfigured(main.cameraId, size, null, null)
            },
            onConfigureFailed = { reason ->
                if (gen != generation || released || mainHandle !== main) {
                    return@configureSession
                }
                mainHandle = null
                activeMainId = null
                activeMainSize = null
                onMainError(reason)
                closeTracked(main, reconcileWhenDone = false)
            },
        )
    }

    private fun recordInsetFailure(key: InsetFailureKey, message: String) {
        failedInsetKey = key
        failedInsetReason = message
        reportStatus(message)
    }

    private fun closeTracked(handle: CameraBackend.DeviceHandle, reconcileWhenDone: Boolean = true) {
        closingCount++
        handle.close {
            closingCount = (closingCount - 1).coerceAtLeast(0)
            if (closingCount == 0) {
                if (released) {
                    flushReleaseCallbacks()
                } else if (reconcileWhenDone) {
                    reconcile()
                }
            }
        }
    }

    private fun closeSilently(handle: CameraBackend.DeviceHandle) {
        handle.close {}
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
}
