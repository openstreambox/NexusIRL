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
import java.util.concurrent.TimeUnit

/**
 * Manages the second camera ("Video source" widget) for [VideoPipeline]:
 * - Case A: single inset phone camera over an RTMP ingest or None main picture.
 * - Case B: concurrent main + inset phone cameras (API 30+ pairs, open-both-before-configure,
 *   guaranteed concurrent sizes).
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
    private val appContext = context.applicationContext
    private val debugLogging = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val capabilities = AndroidConcurrentCameraCapabilities(appContext)
    private val offeredPairsSummary: String by lazy {
        ConcurrentCameraSupport.formatPairs(capabilities.concurrentCameraIds())
    }

    private var specs: List<VideoSourceWidgetSpec> = emptyList()
    private val specsById = HashMap<String, VideoSourceWidgetSpec>()
    private val drawnIds = HashSet<String>()

    private var insetRenderer: VideoSourceRectRenderer? = null
    private var insetTextureId = 0
    private var insetSurfaceTexture: SurfaceTexture? = null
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
            val handle = object : CameraBackend.DeviceHandle {
                override val cameraId: String = cameraId
                override val slot: CameraSlot = slot

                override fun configureSession(size: PixelSize, onConfigured: () -> Unit, onConfigureFailed: (String) -> Unit) {
                    if (closed) {
                        return
                    }
                    val texture = if (slot == CameraSlot.MAIN) {
                        mainSurfaceTexture()
                    } else {
                        ensureInsetSurfaceTexture()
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
                    if (slot == CameraSlot.MAIN) {
                        onMainCameraDetached(source)
                    } else {
                        activeInsetCameraGauge = 0
                    }
                    source.release {
                        glHandler.post {
                            liveSources.remove(source)
                            if (slot == CameraSlot.INSET && coordinator.activeInsetId == null && lastDesiredInsetId == null) {
                                releaseInsetTexture()
                            }
                            onClosed()
                        }
                    }
                }
            }
            val listener = object : CameraSource.Listener {
                override fun onError(message: String) {
                    // Routed via openFailed / configureFailed / onLost below so inset errors stay calm.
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
                        if (closed) {
                            source.release()
                        } else {
                            callbacks.onOpened(handle)
                        }
                    }
                },
                onOpenFailed = { reason ->
                    glHandler.post {
                        liveSources.remove(source)
                        source.release()
                        if (!closed) {
                            callbacks.onOpenFailed(reason)
                        }
                    }
                },
            )
        }
    }

    private val configureListeners = HashMap<CameraSource, Pair<() -> Unit, (String) -> Unit>>()
    private val liveSources = LinkedHashSet<CameraSource>()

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
            if (insetId == null && lastDesiredInsetId == null) {
                releaseInsetTexture()
            }
            if (debugLogging && (insetId != null || specs.isNotEmpty())) {
                logConcurrentStats(mainId, mainSize, insetId, insetSize)
            }
        },
        onInsetCleared = {
            insetLatched = false
            insetFrameAvailable = false
            activeInsetCameraGauge = 0
            if (lastDesiredInsetId == null) {
                releaseInsetTexture()
            }
        },
    )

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
        specs = widgets
        specsById.clear()
        for (spec in widgets) {
            specsById[spec.overlayId] = spec
        }
        val phoneCameraIds = widgets.mapNotNull { it.cameraId }.distinct()
        val chosenInsetId = phoneCameraIds.firstOrNull()
        val extraUnsupported = when {
            phoneCameraIds.size > 1 -> "Only one extra phone camera can run at a time"
            else -> widgets.firstNotNullOfOrNull { it.unsupportedReason }
        }
        unsupportedWidgetNote = extraUnsupported
        lastDesiredMainId = mainCameraId
        lastDesiredInsetId = chosenInsetId

        coordinator.setTarget(
            CameraTarget(
                mainCameraId = mainCameraId,
                insetCameraId = chosenInsetId,
                canvasSize = PixelSize(settings.width, settings.height),
                forceMainReopen = forceMainReopen,
            ),
        )
        if (chosenInsetId == null && coordinator.activeInsetId == null) {
            releaseInsetTexture()
        }
        publishCombinedNote()
    }

    /** Re-evaluates camera targets after a main camera change, ingest switch, or recovery. GL thread only. */
    fun reconcile(mainCameraId: String?, forceMainReopen: Boolean = false) {
        update(specs, mainCameraId, forceMainReopen)
    }

    /** Retries after camera permission is granted or an explicit restart. GL thread only. */
    fun restart(mainCameraId: String?) {
        lastDesiredMainId = mainCameraId
        coordinator.setTarget(
            CameraTarget(
                mainCameraId = mainCameraId,
                insetCameraId = lastDesiredInsetId,
                canvasSize = PixelSize(settings.width, settings.height),
                forceMainReopen = true,
            ),
        )
        coordinator.restart()
    }

    /** Bumps main-camera arrival counter for debug FPS logging. GL thread only. */
    fun onMainFrameArrived() {
        mainFramesWindow++
    }

    /**
     * Latches any newly arrived inset camera frame into its OES texture before binding the canvas
     * framebuffer. Returns true if the inset picture changed since the last tick. GL thread only.
     */
    fun latchInsetFrameIfAvailable(): Boolean {
        val changed = if (insetFrameAvailable) {
            insetFrameAvailable = false
            val st = insetSurfaceTexture
            if (st != null && insetTextureId != 0) {
                st.updateTexImage()
                st.getTransformMatrix(insetTextureMatrix)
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

    /**
     * Draws any registered video source widgets that were not listed in `drawOrder` (e.g. when a
     * test sets video source widgets directly without a matching `setOverlays` call). GL thread only.
     */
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
        val useInset = !useMain && insetLatched && insetTextureId != 0 && wantedId == coordinator.activeInsetId
        val textureId: Int
        val texMatrix: FloatArray
        val camAspect: Float
        when {
            useMain -> {
                textureId = mainTextureId
                texMatrix = mainTextureMatrix
                camAspect = mainCameraAspect
            }
            useInset -> {
                textureId = insetTextureId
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

    /** Closes all coordinator-owned cameras synchronously and releases GL resources. GL thread only. */
    fun stop() {
        coordinator.release()
        val remaining = liveSources.toList()
        liveSources.clear()
        configureListeners.clear()
        if (remaining.isNotEmpty()) {
            val closed = CountDownLatch(remaining.size)
            remaining.forEach { it.release { closed.countDown() } }
            closed.await(2, TimeUnit.SECONDS)
        }
        releaseInsetTexture()
        insetRenderer?.release()
        insetRenderer = null
        specs = emptyList()
        specsById.clear()
        drawnIds.clear()
        activeInsetCameraGauge = 0
    }

    private fun ensureInsetSurfaceTexture(): SurfaceTexture {
        insetSurfaceTexture?.let { return it }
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
        // Only mark frame available: never drive render(), frameClock, or timestamps.
        st.setOnFrameAvailableListener({ insetFrameAvailable = true }, glHandler)
        insetTextureId = texId
        insetSurfaceTexture = st
        insetLatched = false
        insetFrameAvailable = false
        activeInsetTextureGauge = 1
        return st
    }

    private fun releaseInsetTexture() {
        insetFrameAvailable = false
        insetLatched = false
        insetSurfaceTexture?.let { st ->
            st.setOnFrameAvailableListener(null)
            st.release()
        }
        insetSurfaceTexture = null
        if (insetTextureId != 0) {
            makeNothingCurrent()
            GLES20.glDeleteTextures(1, intArrayOf(insetTextureId), 0)
            insetTextureId = 0
        }
        activeInsetTextureGauge = 0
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
    }
}
