package io.github.mesmerize08.nexusirl.media.pipeline

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.util.Size
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * Queries Android's Camera2 concurrent camera capabilities (API 30+: `getConcurrentCameraIds`,
 * `SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS`, `isConcurrentSessionConfigurationSupported`).
 * Below API 30, no concurrent pairs are offered (Case A and same-camera insets still work).
 */
object ConcurrentCameraSupport {
    /** Sets of camera IDs the phone offers for concurrent capture (empty below API 30). */
    fun concurrentCameraIds(context: Context): Set<Set<String>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return emptySet()
        }
        val manager = context.getSystemService(CameraManager::class.java) ?: return emptySet()
        return try {
            manager.concurrentCameraIds
        } catch (e: Exception) {
            emptySet()
        }
    }

    /** True when [mainCameraId] and [insetCameraId] can be shown together on this phone. */
    fun isPairSupported(context: Context, mainCameraId: String, insetCameraId: String): Boolean {
        if (mainCameraId == insetCameraId) {
            return true
        }
        return concurrentCameraIds(context).any { set -> mainCameraId in set && insetCameraId in set }
    }

    /** Formats offered pairs cleanly for debug logs (e.g. `[[0,1]]` or `none`). */
    fun formatPairs(pairs: Set<Set<String>>): String {
        if (pairs.isEmpty()) {
            return "none"
        }
        return pairs
            .map { set -> set.sorted().joinToString(",", "[", "]") }
            .sorted()
            .joinToString(",", "[", "]")
    }
}

/**
 * Android Camera2 implementation of [ConcurrentCameraCapabilities] with thread-safe caching so
 * expensive `isConcurrentSessionConfigurationSupported` IPCs run off the GL thread at most once per
 * `(mainId, insetId, canvasSize)` tuple.
 */
internal class AndroidConcurrentCameraCapabilities(context: Context) : ConcurrentCameraCapabilities {
    private data class PlanCacheKey(val mainId: String?, val insetId: String, val canvasSize: PixelSize)

    private val appContext = context.applicationContext
    private val manager: CameraManager? = appContext.getSystemService(CameraManager::class.java)

    @Volatile
    private var cachedPairs: Set<Set<String>>? = null
    private val outputSizeCache = ConcurrentHashMap<String, List<PixelSize>>()
    private val mandatorySizeCache = ConcurrentHashMap<String, List<PixelSize>>()
    private val planCache = ConcurrentHashMap<PlanCacheKey, ConcurrentPairPlan>()

    /** Clears all cached capability and session-plan results (e.g. on permission grant / restart). */
    fun clearCache() {
        cachedPairs = null
        outputSizeCache.clear()
        mandatorySizeCache.clear()
        planCache.clear()
    }

    /** Returns an already-cached plan for `(mainId, insetId, canvasSize)`, or null if probing is needed. */
    fun cachedPlan(mainId: String?, insetId: String, canvasSize: PixelSize): ConcurrentPairPlan? =
        planCache[PlanCacheKey(mainId, insetId, canvasSize)]

    /** Computes and caches the plan for `(mainId, insetId, canvasSize)` (safe to call off the GL thread). */
    fun computeAndCachePlan(mainId: String?, insetId: String, canvasSize: PixelSize): ConcurrentPairPlan {
        val key = PlanCacheKey(mainId, insetId, canvasSize)
        return planCache[key] ?: ConcurrentCameraPlanner.plan(mainId, insetId, canvasSize, this).also {
            planCache[key] = it
        }
    }

    override fun concurrentCameraIds(): Set<Set<String>> =
        cachedPairs ?: ConcurrentCameraSupport.concurrentCameraIds(appContext).also { cachedPairs = it }

    override fun outputSizes(cameraId: String): List<PixelSize> = outputSizeCache.getOrPut(cameraId) {
        val manager = manager ?: return@getOrPut emptyList()
        try {
            val map = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@getOrPut emptyList()
            map.getOutputSizes(SurfaceTexture::class.java)
                ?.map { PixelSize(it.width, it.height) }
                .orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun mandatoryConcurrentSizes(cameraId: String): List<PixelSize> = mandatorySizeCache.getOrPut(cameraId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return@getOrPut emptyList()
        }
        val manager = manager ?: return@getOrPut emptyList()
        try {
            val combinations = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.SCALER_MANDATORY_CONCURRENT_STREAM_COMBINATIONS)
                ?: return@getOrPut emptyList()
            val singlePrivate = combinations
                .filter { combo ->
                    val streams = combo.streamsInformation
                    streams.size == 1 && !streams[0].isInput && streams[0].format == ImageFormat.PRIVATE
                }
                .flatMap { it.streamsInformation[0].availableSizes }
            val sizes = singlePrivate.ifEmpty {
                combinations
                    .flatMap { it.streamsInformation }
                    .filter { !it.isInput && it.format == ImageFormat.PRIVATE }
                    .flatMap { it.availableSizes }
            }
            sizes.map { PixelSize(it.width, it.height) }.distinct().sortedBy { it.area }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    override fun isConcurrentSessionSupported(mainId: String, mainSize: PixelSize, insetId: String, insetSize: PixelSize): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false
        }
        if (appContext.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val manager = manager ?: return false
        return try {
            val mainConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(Size(mainSize.width, mainSize.height), SurfaceTexture::class.java)),
                DIRECT_EXECUTOR,
                NOOP_SESSION_CALLBACK,
            )
            val insetConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(OutputConfiguration(Size(insetSize.width, insetSize.height), SurfaceTexture::class.java)),
                DIRECT_EXECUTOR,
                NOOP_SESSION_CALLBACK,
            )
            manager.isConcurrentSessionConfigurationSupported(mapOf(mainId to mainConfig, insetId to insetConfig))
        } catch (e: CameraAccessException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    private companion object {
        val DIRECT_EXECUTOR = Executor { it.run() }
        val NOOP_SESSION_CALLBACK = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {}

            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }
    }
}
