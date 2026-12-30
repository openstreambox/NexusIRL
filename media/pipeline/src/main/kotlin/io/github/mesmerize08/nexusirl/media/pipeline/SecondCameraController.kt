package io.github.mesmerize08.nexusirl.media.pipeline

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.util.Log
import android.util.Size
import io.github.mesmerize08.nexusirl.media.pipeline.gl.VideoSourceRectRenderer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Manages the second camera ("Video source" widget) for [VideoPipeline]:
 * - Case A: single inset phone camera over an RTMP ingest or None main picture.
 * - Case B: concurrent main + inset phone cameras (API 30+ pairs, open-both-before-configure,
 *   guaranteed concurrent sizes probed off the GL thread and cached).
 * - Same camera as main: draws the main camera texture twice with zero second open.
 *
 * Confined to the pipeline's GL thread; never drives the frame timer or alters output timestamps.
 */
internal class SecondCameraController(
    private val context: Context,
    private val glHandler: Handler,
    private val settings: VideoEncoderSettings,
    private val mainSurfaceTexture: () -> SurfaceTexture?,
    private val makeNothingCurrent: () -> Unit,
    private val onMainCameraAttached: (CameraSource, PixelSize) -> Unit,
    private val onMainCameraDetached: (CameraSource) -> Unit,
    private val onMainCameraStarting: () -> Unit,
    private val onMainError: (String) -> Unit,
    private val onMainLost: (String) -> Unit,
    private val onInsetStatus: (String?) -> Unit,
    private val stabilization: () -> Boolean,
    private val torchLevel: () -> Float,
) {
    /** Per-lens OES texture and SurfaceTexture, scoped strictly to one inset device open. */
    private class InsetSurface(val generation: Long, val textureId: Int, val surfaceTexture: SurfaceTexture) {
        var released = false
    }

    private val appContext = context.applicationContext
    private val debugLogging = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val capabilities = AndroidConcurrentCameraCapabilities(appContext)
    private val offeredPairsSummary: String by lazy {
        ConcurrentCameraSupport.formatPairs(capabilities.concurrentCameraIds())
    }

    private var probeExecutor: ExecutorService? = null
    private var probeGeneration = 0L
    private var stopped = false

    private var specs: List<VideoSourceWidgetSpec> = emptyList()
    private val specsById = HashMap<String, VideoSourceWidgetSpec>()
    private val drawnIds = HashSet<String>()

    private var insetRenderer: VideoSourceRectRenderer? = null
    private var insetSurfaceGeneration = 0L
    private var activeInsetSurface: InsetSurface? = null
    private val liveInsetSurfaces = LinkedHashSet<InsetSurface>()
    private var insetCameraAspect = 16f / 9f
    private val insetTextureMatrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
    private val drawTexMatrix = FloatArray(16)
    private val scratchA = FloatArray(16)
    private val scratchB = FloatArray(16)

    @Volatile
    private var insetFrameAvailable = false
    private var insetLatched = false
    private var lastDesiredMainId: String? = null
    private var lastDesiredInsetId: String? = null
    private var unsupportedWidgetNote: String? = null
    private var coordinatorNote: String? = null
    private var lastPublishedNote: String? = null
    private var notePublished = false

    // Debug FPS counters for both cameras (read/updated on GL thread, published as volatile).
    private var mainFramesWindow = 0
    private var insetFramesWindow = 0
    private var fpsWindowStartNanos = 0L

    @Volatile
    var mainCameraFps = 0
        private set

    @Volatile
    var insetCameraFps = 0
        private set

    @Volatile
    private var activeInsetTextureGauge = 0

    @Volatile
    private var activeInsetCameraGauge = 0

    /** Live OES textures allocated specifically for an inset camera (0 when none is open). */
    val activeInsetTextureCount: Int
        get() = activeInsetTextureGauge

    /** Active separate inset camera count (0 or 1). */
    val activeInsetCameraCount: Int
        get() = activeInsetCameraGauge

    /** Total Camera2 devices currently open under coordinator control. */
    val openCameraDeviceCount: Int
        get() = coordinator.openDeviceCount

    /** True once the separate inset camera has latched at least one frame. */
    val hasInsetFrame: Boolean
        get() = insetLatched

    private val configureListeners = HashMap<CameraSource, Pair<() -> Unit, (String) -> Unit>>()
    private val liveSources = LinkedHashSet<CameraSource>()

    private val backend: CameraBackend = object : CameraBackend {
        override fun openDevice(slot: CameraSlot, cameraId: String, callbacks: CameraBackend.OpenCallbacks) {
            val threadName = if (slot == CameraSlot.MAIN) "camera" else "camera-inset"
            val source = CameraSource(appContext, threadName = threadName)
            liveSources += source
            if (slot == CameraSlot.MAIN) {
                source.setStabilization(stabilization())
                source.setTorchLevel(torchLevel())
                onMainCameraStarting()
            }
            var closed = false
            var ownedInsetSurface: InsetSurface? = null
            val handle = object : CameraBackend.DeviceHandle {
                override val cameraId: String = cameraId
                override val slot: CameraSlot = slot

                override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) {
                    if (closed || stopped) {
                        return
                    }
                    val texture = if (slot == CameraSlot.MAIN) {
                        mainSurfaceTexture()
                    } else {
                        val surface = createScopedInsetSurface()
                        ownedInsetSurface = surface
                        activeInsetSurface = surface
                        insetLatched = false
                        insetFrameAvailable = false
                        surface.surfaceTexture
                    }
                    if (texture == null) {
                        onConfigureFailed("No output surface")
                        return
                    }
                    if (slot == CameraSlot.MAIN) {
                        onMainCameraAttached(source, size)
                    } else {
                        insetCameraAspect = size.aspect
                    }
                    configureListeners[source] = onConfigured to onConfigureFailed
                    source.configureDeferredSession(texture, Size(size.width, size.height), settings.fps)
                }

                override fun close(onClosed: () -> Unit) {
                    if (closed) {
                        onClosed()
                        return
                    }
                    closed = true
                    configureListeners.remove(source)
                    val surfaceToRelease = ownedInsetSurface
                    ownedInsetSurface = null
                    if (slot == CameraSlot.MAIN) {
                        onMainCameraDetached(source)
                    } else {
                        if (surfaceToRelease != null && activeInsetSurface === surfaceToRelease) {
                            activeInsetSurface = null
                            insetLatched = false
                            insetFrameAvailable = false
                        }
                        activeInsetCameraGauge = 0
                    }
                    source.release {
                        glHandler.post {
                            liveSources.remove(source)
                            if (surfaceToRelease != null) {
                                destroyInsetSurface(surfaceToRelease)
                            }
                            onClosed()
                        }
                    }
                }
            }
            val listener = object : CameraSource.Listener {
                override fun onError(message: String) {
                    // Routed via openFailed / configureFailed / onLost so inset errors stay calm.
                }

                override fun onLost(cameraId: String) {
                    glHandler.post {
                        if (!closed) {
                            callbacks.onLost("Camera disconnected")
                        }
                    }
                }

                override fun onConfigured() {
                    glHandler.post {
                        if (!closed) {
                            if (slot == CameraSlot.INSET) {
                                activeInsetCameraGauge = 1
                            }
                            configureListeners.remove(source)?.first?.invoke()
                        }
                    }
                }

                override fun onConfigureFailed(message: String) {
                    glHandler.post {
                        if (!closed) {
                            configureListeners.remove(source)?.second?.invoke(message)
                        }
                    }
                }
            }
            source.openDevice(
                cameraId = cameraId,
                listener = listener,
                onDeviceOpened = {
                    glHandler.post {
                        if (closed || stopped) {
                            source.release { glHandler.post { liveSources.remove(source) } }
                        } else {
                            callbacks.onOpened(handle)
                        }
                    }
                },
                onOpenFailed = { reason, recoverable ->
                    glHandler.post {
                        source.release { glHandler.post { liveSources.remove(source) } }
                        if (!closed) {
                            callbacks.onOpenFailed(reason, recoverable)
                        }
                    }
                },
            )
        }
    }

    private val coordinator: ConcurrentCameraCoordinator = ConcurrentCameraCoordinator(
        capabilities = capabilities,
        backend = backend,
        onInsetStatus = { note ->
            coordinatorNote = note
            publishCombinedNote()
        },
        onMainError = onMainError,
        onMainLost = onMainLost,
        onPairConfigured = { mainId, mainSize, insetId, insetSize ->
            activeInsetCameraGauge = if (insetId != null) 1 else 0
            if (debugLogging && (insetId != null || specs.isNotEmpty())) {
                logConcurrentStats(mainId, mainSize, insetId, insetSize)
            }
        },
        onInsetCleared = {
            activeInsetSurface = null
            insetLatched = false
            insetFrameAvailable = false
            activeInsetCameraGauge = 0
        },
    )

    /**
     * Adopts an already-running main [CameraSource] opened before any video source widget existed,
     * so adding a same-camera, unsupported, or None widget keeps the live camera, torch, and zoom.
     */
    fun adoptRunningMain(source: CameraSource, cameraId: String, size: PixelSize) {
        liveSources += source
        var closed = false
        val handle = object : CameraBackend.DeviceHandle {
            override val cameraId: String = cameraId
            override val slot: CameraSlot = CameraSlot.MAIN

            override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) = Unit

            override fun close(onClosed: () -> Unit) {
                if (closed) {
                    onClosed()
                    return
                }
                closed = true
                onMainCameraDetached(source)
                source.release {
                    glHandler.post {
                        liveSources.remove(source)
                        onClosed()
                    }
                }
            }
        }
        coordinator.adoptRunningMain(handle, size)
    }

    /** Routes an external loss of an adopted main camera through the coordinator state machine. */
    fun onAdoptedMainLost(cameraId: String, reason: String) {
        coordinator.notifyAdoptedMainLost(cameraId, reason)
    }

    /** Resolves [requestedId] against available Camera2 devices, defaulting to the first back camera. */
    fun resolveMainCameraId(requestedId: String?): String? {
        val manager = appContext.getSystemService(android.hardware.camera2.CameraManager::class.java) ?: return null
        val ids = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            emptyList()
        }
        if (ids.isEmpty()) {
            return null
        }
        if (requestedId != null && requestedId in ids) {
            return requestedId
        }
        return ids.firstOrNull { id ->
            try {
                manager.getCameraCharacteristics(id)
                    .get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraMetadata.LENS_FACING_BACK
            } catch (e: Exception) {
                false
            }
        } ?: ids.first()
    }

    /** Updates widget specs and reconciles the main + inset camera targets. GL thread only. */
    fun update(widgets: List<VideoSourceWidgetSpec>, mainCameraId: String?, forceMainReopen: Boolean = false) {
        if (stopped) {
            return
        }
        specs = widgets
        specsById.clear()
        for (spec in widgets) {
            specsById[spec.overlayId] = spec
        }
        val phoneCameraIds = widgets.mapNotNull { it.cameraId }.distinct()
        val chosenInsetId = phoneCameraIds.firstOrNull()
        unsupportedWidgetNote = when {
            phoneCameraIds.size > 1 -> "Only one extra phone camera can run at a time"
            else -> widgets.firstNotNullOfOrNull { it.unsupportedReason }
        }
        lastDesiredMainId = mainCameraId
        lastDesiredInsetId = chosenInsetId

        val canvasSize = PixelSize(settings.width, settings.height)
        val target = CameraTarget(
            mainCameraId = mainCameraId,
            insetCameraId = chosenInsetId,
            canvasSize = canvasSize,
            forceMainReopen = forceMainReopen,
        )
        submitTargetWithOffGlProbe(target, restart = false)
        publishCombinedNote()
    }

    /** Re-evaluates camera targets after a main camera change, ingest switch, or recovery. GL thread only. */
    fun reconcile(mainCameraId: String?, forceMainReopen: Boolean = false) {
        update(specs, mainCameraId, forceMainReopen)
    }

    /** Clears capability caches and retries once (e.g. after camera permission granted). GL thread only. */
    fun restart(mainCameraId: String?) {
        if (stopped) {
            return
        }
        capabilities.clearCache()
        lastDesiredMainId = mainCameraId
        val target = CameraTarget(
            mainCameraId = mainCameraId,
            insetCameraId = lastDesiredInsetId,
            canvasSize = PixelSize(settings.width, settings.height),
            forceMainReopen = true,
        )
        submitTargetWithOffGlProbe(target, restart = true)
    }

    /**
     * Avoids running `isConcurrentSessionConfigurationSupported` binder IPCs on the GL thread:
     * - No inset, Case A, SameCamera, or cache hit: applies immediately on GL.
     * - Uncached Case B pair: probes on a dedicated background thread and posts the cached plan
     *   back to GL guarded by [probeGeneration].
     */
    private fun submitTargetWithOffGlProbe(target: CameraTarget, restart: Boolean) {
        val mainId = target.mainCameraId
        val insetId = target.insetCameraId
        val needsConcurrentProbe = mainId != null && insetId != null && mainId != insetId
        if (!needsConcurrentProbe) {
            probeGeneration++
            applyTarget(target, plan = null, restart = restart)
            return
        }
        val cached = capabilities.cachedPlan(mainId, insetId, target.canvasSize)
        if (cached != null) {
            probeGeneration++
            applyTarget(target, plan = cached, restart = restart)
            return
        }
        val gen = ++probeGeneration
        val executor = probeExecutor ?: Executors.newSingleThreadExecutor { Thread(it, "camera-probe") }.also {
            probeExecutor = it
        }
        executor.execute {
            val plan = capabilities.computeAndCachePlan(mainId, insetId, target.canvasSize)
            glHandler.post {
                if (stopped || gen != probeGeneration) {
                    return@post
                }
                applyTarget(target, plan = plan, restart = restart)
            }
        }
    }

    private fun applyTarget(target: CameraTarget, plan: ConcurrentPairPlan?, restart: Boolean) {
        if (restart) {
            coordinator.restart(target, plan)
        } else {
            coordinator.setTarget(target, plan)
        }
    }

    /** Bumps main-camera arrival counter for debug FPS logging. GL thread only. */
    fun onMainFrameArrived() {
        mainFramesWindow++
    }

    /**
     * Latches any newly arrived inset camera frame into its active scoped OES texture before
     * binding the canvas framebuffer. Returns true if the inset picture changed. GL thread only.
     */
    fun latchInsetFrameIfAvailable(): Boolean {
        val changed = if (insetFrameAvailable) {
            insetFrameAvailable = false
            val surface = activeInsetSurface
            if (surface != null && !surface.released) {
                surface.surfaceTexture.updateTexImage()
                surface.surfaceTexture.getTransformMatrix(insetTextureMatrix)
                insetLatched = true
                insetFramesWindow++
                true
            } else {
                false
            }
        } else {
            false
        }
        maybeLogFpsWindow()
        return changed
    }

    /** Resets per-frame drawn-widget tracking before iterating `drawOrder`. GL thread only. */
    fun beginFrame() {
        drawnIds.clear()
    }

    /**
     * Draws [overlayId] if it belongs to a registered "Video source" widget. Returns true when
     * handled (even if no frame is available yet, so no bitmap overlay lookup runs). GL thread only.
     */
    fun drawIfVideoSource(
        overlayId: String,
        mainTextureId: Int,
        mainTextureMatrix: FloatArray,
        mainCameraAspect: Float,
        mainHasFrame: Boolean,
        displayRotationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
    ): Boolean {
        val spec = specsById[overlayId] ?: return false
        drawnIds += overlayId
        drawSpec(
            spec = spec,
            mainTextureId = mainTextureId,
            mainTextureMatrix = mainTextureMatrix,
            mainCameraAspect = mainCameraAspect,
            mainHasFrame = mainHasFrame,
            displayRotationDegrees = displayRotationDegrees,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
        return true
    }

    /** Draws any registered video source widgets that were not listed in `drawOrder`. GL thread only. */
    fun drawRemaining(
        mainTextureId: Int,
        mainTextureMatrix: FloatArray,
        mainCameraAspect: Float,
        mainHasFrame: Boolean,
        displayRotationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
    ) {
        if (specs.isEmpty() || drawnIds.size == specs.size) {
            return
        }
        for (spec in specs) {
            if (spec.overlayId !in drawnIds) {
                drawSpec(
                    spec = spec,
                    mainTextureId = mainTextureId,
                    mainTextureMatrix = mainTextureMatrix,
                    mainCameraAspect = mainCameraAspect,
                    mainHasFrame = mainHasFrame,
                    displayRotationDegrees = displayRotationDegrees,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight,
                )
            }
        }
    }

    private fun drawSpec(
        spec: VideoSourceWidgetSpec,
        mainTextureId: Int,
        mainTextureMatrix: FloatArray,
        mainCameraAspect: Float,
        mainHasFrame: Boolean,
        displayRotationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
    ) {
        val wantedId = spec.cameraId ?: return
        val useMain = coordinator.usingSameCamera && mainHasFrame && wantedId == coordinator.activeMainId
        val insetSurface = activeInsetSurface
        val textureId: Int
        val texMatrix: FloatArray
        val camAspect: Float
        when {
            useMain -> {
                textureId = mainTextureId
                texMatrix = mainTextureMatrix
                camAspect = mainCameraAspect
            }
            insetLatched &&
                insetSurface != null &&
                !insetSurface.released &&
                wantedId == coordinator.activeInsetId -> {
                textureId = insetSurface.textureId
                texMatrix = insetTextureMatrix
                camAspect = insetCameraAspect
            }
            else -> return
        }
        val uprightAspect = VideoSourceGeometry.uprightAspect(camAspect, texMatrix, displayRotationDegrees)
        val rect = VideoSourceGeometry.place(spec, uprightAspect, targetWidth, targetHeight)
        VideoSourceGeometry.buildTextureMatrix(texMatrix, displayRotationDegrees, spec, drawTexMatrix, scratchA, scratchB)
        val renderer = insetRenderer ?: VideoSourceRectRenderer().also { insetRenderer = it }
        renderer.draw(
            textureId = textureId,
            textureMatrix = drawTexMatrix,
            x = rect.x,
            y = rect.y,
            width = rect.width,
            height = rect.height,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            cornerRadiusPx = VideoSourceGeometry.cornerRadiusPixels(spec.cornerRadius, rect.width, rect.height),
            borderWidthPx = VideoSourceGeometry.borderWidthPixels(spec.borderWidth, rect.width, rect.height),
            borderColorArgb = spec.borderColorArgb,
        )
    }

    /**
     * Closes all coordinator-owned cameras (plus any optional [extraSource]) in parallel with one
     * bounded wait ([STOP_WAIT_MILLIS]) and releases all GL resources. Runs only during
     * [VideoPipeline.stop] after output has already stopped. GL thread only.
     */
    fun stop(extraSource: CameraSource? = null) {
        stopped = true
        probeGeneration++
        probeExecutor?.shutdownNow()
        probeExecutor = null
        coordinator.release()
        val remaining = LinkedHashSet(liveSources)
        if (extraSource != null) {
            remaining += extraSource
        }
        liveSources.clear()
        configureListeners.clear()
        if (remaining.isNotEmpty()) {
            val closed = CountDownLatch(remaining.size)
            remaining.forEach { it.release { closed.countDown() } }
            closed.await(STOP_WAIT_MILLIS, TimeUnit.MILLISECONDS)
        }
        activeInsetSurface = null
        insetFrameAvailable = false
        insetLatched = false
        liveInsetSurfaces.toList().forEach { destroyInsetSurface(it) }
        insetRenderer?.release()
        insetRenderer = null
        specs = emptyList()
        specsById.clear()
        drawnIds.clear()
        activeInsetCameraGauge = 0
        activeInsetTextureGauge = 0
    }

    private fun createScopedInsetSurface(): InsetSurface {
        makeNothingCurrent()
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val texId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val st = SurfaceTexture(texId)
        val surface = InsetSurface(++insetSurfaceGeneration, texId, st)
        // Scoped to this exact InsetSurface: late frames from an older lens are ignored.
        st.setOnFrameAvailableListener({
            if (activeInsetSurface === surface && !surface.released) {
                insetFrameAvailable = true
            }
        }, glHandler)
        liveInsetSurfaces += surface
        activeInsetTextureGauge = liveInsetSurfaces.size
        return surface
    }

    private fun destroyInsetSurface(surface: InsetSurface) {
        if (surface.released) {
            return
        }
        surface.released = true
        if (activeInsetSurface === surface) {
            activeInsetSurface = null
            insetFrameAvailable = false
            insetLatched = false
        }
        surface.surfaceTexture.setOnFrameAvailableListener(null)
        surface.surfaceTexture.release()
        makeNothingCurrent()
        GLES20.glDeleteTextures(1, intArrayOf(surface.textureId), 0)
        liveInsetSurfaces.remove(surface)
        activeInsetTextureGauge = liveInsetSurfaces.size
    }

    private fun publishCombinedNote() {
        val combined = coordinatorNote ?: unsupportedWidgetNote
        if (!notePublished || lastPublishedNote != combined) {
            notePublished = true
            lastPublishedNote = combined
            onInsetStatus(combined)
        }
    }

    private fun maybeLogFpsWindow() {
        val now = System.nanoTime()
        if (fpsWindowStartNanos == 0L) {
            fpsWindowStartNanos = now
            return
        }
        val elapsedNanos = now - fpsWindowStartNanos
        if (elapsedNanos < FPS_LOG_INTERVAL_NANOS) {
            return
        }
        val seconds = elapsedNanos / 1e9
        mainCameraFps = (mainFramesWindow / seconds).toInt()
        insetCameraFps = (insetFramesWindow / seconds).toInt()
        mainFramesWindow = 0
        insetFramesWindow = 0
        fpsWindowStartNanos = now
        if (debugLogging && (coordinator.activeInsetId != null || coordinator.usingSameCamera)) {
            logConcurrentStats(
                mainId = coordinator.activeMainId,
                mainSize = coordinator.activeMainSize,
                insetId = coordinator.activeInsetId,
                insetSize = coordinator.activeInsetSize,
            )
        }
    }

    private fun logConcurrentStats(mainId: String?, mainSize: PixelSize?, insetId: String?, insetSize: PixelSize?) {
        val mode = when {
            coordinator.usingSameCamera -> "same-camera"
            mainId != null && insetId != null -> "concurrent"
            insetId != null -> "inset-only"
            else -> "main-only"
        }
        Log.i(
            TAG,
            "SecondCamera pairs=$offeredPairsSummary mode=$mode " +
                "main=${mainId ?: "none"}@${mainSize ?: "-"} ${mainCameraFps}fps " +
                "inset=${insetId ?: "none"}@${insetSize ?: "-"} ${insetCameraFps}fps",
        )
    }

    private companion object {
        const val TAG = "SecondCamera"
        const val FPS_LOG_INTERVAL_NANOS = 2_000_000_000L

        /** Single bounded close wait during pipeline shutdown (well below VideoPipeline's 3 s latch). */
        const val STOP_WAIT_MILLIS = 1_000L
    }
}
