// Port of Moblin/VideoEffects/VideoSourceEffect.swift @6c649424f and layout/shape math from
// Moblin/VideoEffects/{EffectUtils,ShapeEffect}.swift @6c649424f.
package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Alignment corner for a video source inset (mirrors `WidgetAlignment` without depending on `:settings`). */
enum class InsetAlignment {
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    TOP_CENTER,
    BOTTOM_CENTER,
    LEFT_CENTER,
    RIGHT_CENTER,
    CENTER,
    ;

    val isLeft: Boolean
        get() = this == TOP_LEFT || this == BOTTOM_LEFT || this == LEFT_CENTER

    val isHorizontalCenter: Boolean
        get() = this == TOP_CENTER || this == BOTTOM_CENTER || this == CENTER

    val isVerticalCenter: Boolean
        get() = this == LEFT_CENTER || this == RIGHT_CENTER || this == CENTER

    val isTop: Boolean
        get() = this == TOP_LEFT || this == TOP_RIGHT || this == TOP_CENTER
}

/**
 * Placement and rendering parameters for one "Video source" widget on the canvas.
 *
 * Layout percentages match `SettingsSceneWidget`; actual pixel size is computed on the GL thread
 * from the source camera's live upright aspect ratio so landscape and portrait never stretch.
 */
data class VideoSourceWidgetSpec(
    val overlayId: String,
    /** Resolved Android Camera2 id, or null when set to None or an unsupported source. */
    val cameraId: String?,
    val isFront: Boolean = false,
    val xPercent: Double = 0.0,
    val yPercent: Double = 0.0,
    val sizePercent: Double = 28.0,
    val alignment: InsetAlignment = InsetAlignment.BOTTOM_RIGHT,
    /** Clockwise rotation in degrees: 0, 90, 180 or 270. */
    val rotationDegrees: Int = 0,
    val mirror: Boolean = false,
    val cropEnabled: Boolean = false,
    val cropX: Double = 0.25,
    val cropY: Double = 0.0,
    val cropWidth: Double = 0.5,
    val cropHeight: Double = 1.0,
    val cornerRadius: Float = 0f,
    val borderWidth: Double = 0.0,
    val borderColorArgb: Int = 0xFF000000.toInt(),
    /** Non-null when the widget selects a source Android does not draw (e.g. RTMP stream inset). */
    val unsupportedReason: String? = null,
)

/** Pixel rectangle on the canvas, top-left origin. */
data class InsetRect(val x: Float, val y: Float, val width: Float, val height: Float)

/**
 * Pure-Kotlin placement, aspect ratio, front-camera mirroring and 4x4 GL texture matrix math for
 * "Video source" widgets. Keeps matrix math independent of `android.opengl.Matrix` so JVM unit
 * tests exercise the exact code path.
 */
object VideoSourceGeometry {
    /**
     * Upright width/height aspect ratio of the camera frame given its sensor buffer [cameraAspect],
     * the Camera2 `SurfaceTexture` transform [textureMatrix], and the UI's [displayRotationDegrees].
     */
    fun uprightAspect(cameraAspect: Float, textureMatrix: FloatArray, displayRotationDegrees: Int): Float {
        if (cameraAspect <= 0f) {
            return 1f
        }
        val transformRotates = abs(textureMatrix[0]) < 0.5f
        val quarterTurns = ((if (transformRotates) 1 else 0) + ((displayRotationDegrees / 90) and 3)) % 2
        return if (quarterTurns == 1) 1f / cameraAspect else cameraAspect
    }

    /**
     * Whether a horizontal flip must be added in GL for this camera and widget setting.
     *
     * Camera2 `SurfaceTexture` buffers are stored top-left while GL is bottom-left, so an
     * unmirrored camera transform has a negative 2x2 determinant (`det < 0`). When Camera2 HAL
     * already mirrors a front camera (`NATIVE_WINDOW_TRANSFORM_FLIP_H`), the two reflections cancel
     * to `det > 0`. Moblin mirrors the front camera on stream by default, so we only add a front
     * mirror when `SurfaceTexture` did not already apply one, then XOR with [widgetMirror].
     */
    fun effectiveMirror(isFront: Boolean, textureMatrix: FloatArray, widgetMirror: Boolean): Boolean {
        val det = textureMatrix[0] * textureMatrix[5] - textureMatrix[1] * textureMatrix[4]
        val alreadyMirroredBySurfaceTexture = det > 0f
        return (isFront && !alreadyMirroredBySurfaceTexture) xor widgetMirror
    }

    /** Computes the widget's pixel rectangle on [canvasWidth]x[canvasHeight], rotating before cropping like Moblin. */
    fun place(spec: VideoSourceWidgetSpec, uprightAspect: Float, canvasWidth: Int, canvasHeight: Int): InsetRect {
        var contentW = uprightAspect.toDouble().coerceAtLeast(0.01)
        var contentH = 1.0
        val rotation = normalizeRotation(spec.rotationDegrees)
        if (rotation == 90 || rotation == 270) {
            val tmp = contentW
            contentW = contentH
            contentH = tmp
        }
        if (spec.cropEnabled) {
            val cropW = spec.cropWidth.coerceIn(0.05, 1.0)
            val cropH = spec.cropHeight.coerceIn(0.05, 1.0)
            contentW *= cropW
            contentH *= cropH
        }
        val boxW = spec.sizePercent * canvasWidth / 100.0
        val boxH = spec.sizePercent * canvasHeight / 100.0
        val factor = minOf(boxW / contentW, boxH / contentH).coerceAtLeast(0.0)
        val width = contentW * factor
        val height = contentH * factor
        val x = offset(spec.xPercent, width, canvasWidth.toDouble(), spec.alignment.isHorizontalCenter, spec.alignment.isLeft)
        val y = offset(spec.yPercent, height, canvasHeight.toDouble(), spec.alignment.isVerticalCenter, spec.alignment.isTop)
        return InsetRect(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat())
    }

    /** Upstream `shapeCornerRadiusPixels`: 0..1 fraction of half the shorter side. */
    fun cornerRadiusPixels(cornerRadius: Float, width: Float, height: Float): Float =
        minOf(width, height) * 0.5f * cornerRadius.coerceIn(0f, 1f)

    /** Upstream `shapeBorderWidthPixels`: `0.025 * borderWidth * min(w, h)`, clamped to half the shorter side. */
    fun borderWidthPixels(borderWidth: Double, width: Float, height: Float): Float {
        if (borderWidth <= 0.0) {
            return 0f
        }
        val minSide = minOf(width, height)
        return (0.025 * borderWidth.coerceIn(0.0, 1.0) * minSide).toFloat().coerceIn(0f, minSide * 0.5f)
    }

    /**
     * Builds the 4x4 column-major texture matrix mapping widget screen UV `(0..1, 0..1)` (GL
     * bottom-left origin) to the camera OES texture sample coordinates, rotating before cropping
     * to match Moblin:
     * `out = textureMatrix * M_displayRot(-displayRotation) * M_widgetRot(+rotation) * M_crop * M_mirror`.
     *
     * Pass reusable 16-float [scratchA] and [scratchB] arrays on the GL thread to avoid per-frame
     * allocations.
     */
    fun buildTextureMatrix(
        textureMatrix: FloatArray,
        displayRotationDegrees: Int,
        spec: VideoSourceWidgetSpec,
        out: FloatArray,
        scratchA: FloatArray = FloatArray(16),
        scratchB: FloatArray = FloatArray(16),
    ) {
        // Start with textureMatrix * M_displayRot(-displayRotationDegrees).
        setRotationAroundCenter(scratchA, -displayRotationDegrees.toFloat())
        multiplyMM(out, textureMatrix, scratchA)

        // Widget clockwise rotation (0, 90, 180, 270) before cropping, matching Moblin.
        val widgetRotation = normalizeRotation(spec.rotationDegrees)
        if (widgetRotation != 0) {
            setRotationAroundCenter(scratchA, widgetRotation.toFloat())
            multiplyMM(scratchB, out, scratchA)
            scratchB.copyInto(out)
        }

        // Crop in rotated upright top-left normalized coordinates (converted to GL bottom-left).
        if (spec.cropEnabled) {
            val cropW = spec.cropWidth.coerceIn(0.05, 1.0).toFloat()
            val cropH = spec.cropHeight.coerceIn(0.05, 1.0).toFloat()
            val cropX = spec.cropX.coerceIn(0.0, 1.0 - cropW).toFloat()
            val cropY = spec.cropY.coerceIn(0.0, 1.0 - cropH).toFloat()
            setIdentity(scratchA)
            scratchA[0] = cropW
            scratchA[5] = cropH
            scratchA[12] = cropX
            scratchA[13] = 1f - cropY - cropH
            multiplyMM(scratchB, out, scratchA)
            scratchB.copyInto(out)
        }

        // Horizontal mirror in widget screen space.
        if (effectiveMirror(spec.isFront, textureMatrix, spec.mirror)) {
            setIdentity(scratchA)
            scratchA[0] = -1f
            scratchA[12] = 1f
            multiplyMM(scratchB, out, scratchA)
            scratchB.copyInto(out)
        }
    }

    /** Transforms 2D UV `(u, v)` by column-major 4x4 matrix [m] (helper for tests). */
    internal fun transformUv(m: FloatArray, u: Float, v: Float): Pair<Float, Float> {
        val x = m[0] * u + m[4] * v + m[12]
        val y = m[1] * u + m[5] * v + m[13]
        return x to y
    }

    private fun normalizeRotation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> 90
        180 -> 180
        270 -> 270
        else -> 0
    }

    private fun offset(percent: Double, size: Double, canvas: Double, isCenter: Boolean, isNear: Boolean): Double = when {
        isCenter -> (canvas - size) / 2.0
        isNear -> percent * canvas / 100.0
        else -> canvas - (percent * canvas / 100.0) - size
    }

    private fun setIdentity(m: FloatArray) {
        m.fill(0f)
        m[0] = 1f
        m[5] = 1f
        m[10] = 1f
        m[15] = 1f
    }

    /** Rotation around `(0.5, 0.5)` by [degrees] counter-clockwise in UV space (column-major). */
    private fun setRotationAroundCenter(m: FloatArray, degrees: Float) {
        setIdentity(m)
        val radians = Math.toRadians(degrees.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        // T(0.5, 0.5) * R(deg) * T(-0.5, -0.5)
        m[0] = c
        m[1] = s
        m[4] = -s
        m[5] = c
        m[12] = 0.5f - 0.5f * c + 0.5f * s
        m[13] = 0.5f - 0.5f * s - 0.5f * c
    }

    /** Column-major 4x4 matrix multiply: `result = lhs * rhs` (must not alias [lhs] or [rhs]). */
    private fun multiplyMM(result: FloatArray, lhs: FloatArray, rhs: FloatArray) {
        for (col in 0..3) {
            val colOffset = col * 4
            for (row in 0..3) {
                result[colOffset + row] =
                    lhs[row] * rhs[colOffset] +
                    lhs[4 + row] * rhs[colOffset + 1] +
                    lhs[8 + row] * rhs[colOffset + 2] +
                    lhs[12 + row] * rhs[colOffset + 3]
            }
        }
    }
}
