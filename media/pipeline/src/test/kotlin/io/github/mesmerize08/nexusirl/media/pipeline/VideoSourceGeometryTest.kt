package io.github.mesmerize08.nexusirl.media.pipeline

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoSourceGeometryTest {
    // Back camera in portrait (sensor 90°): rotates UV and flips Y (det = -1, unmirrored).
    private val backPortraitTexMatrix = floatArrayOf(
        0f, -1f, 0f, 0f,
        -1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        1f, 1f, 0f, 1f,
    )

    // Front camera in portrait where Camera2 HAL already mirrors (det = +1).
    private val frontHalMirroredTexMatrix = floatArrayOf(
        0f, -1f, 0f, 0f,
        1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    // Unrotated Y-flipped SurfaceTexture matrix (e.g. landscape sensor or emulator, det = -1).
    private val identityYFlipTexMatrix = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 1f, 0f, 1f,
    )

    @Test
    fun uprightAspectAdaptsBetweenPortraitAndLandscapeWithoutStretching() {
        val cam16by9 = 16f / 9f
        // Portrait phone (displayRotation = 0) with 90°-rotated sensor -> upright is 9:16.
        assertEquals(9f / 16f, VideoSourceGeometry.uprightAspect(cam16by9, backPortraitTexMatrix, 0), 0.001f)
        // Landscape phone (displayRotation = 90) with 90°-rotated sensor -> upright is 16:9.
        assertEquals(16f / 9f, VideoSourceGeometry.uprightAspect(cam16by9, backPortraitTexMatrix, 90), 0.001f)
        assertEquals(16f / 9f, VideoSourceGeometry.uprightAspect(cam16by9, backPortraitTexMatrix, 270), 0.001f)
        // Upside-down portrait (displayRotation = 180) -> upright is 9:16.
        assertEquals(9f / 16f, VideoSourceGeometry.uprightAspect(cam16by9, backPortraitTexMatrix, 180), 0.001f)
    }

    @Test
    fun placementPreservesAspectInLandscapePortraitCropAndRotation() {
        val spec = VideoSourceWidgetSpec(
            overlayId = "vs:1",
            cameraId = "1",
            xPercent = 2.0,
            yPercent = 3.0,
            sizePercent = 28.0,
            alignment = InsetAlignment.BOTTOM_RIGHT,
        )
        // Landscape 1280x720 canvas with 16:9 upright camera -> exact 28% box (358.4 x 201.6).
        val landscapeRect = VideoSourceGeometry.place(spec, 16f / 9f, 1280, 720)
        assertEquals(16f / 9f, landscapeRect.width / landscapeRect.height, 0.001f)
        assertEquals(1280f * 0.28f, landscapeRect.width, 0.1f)
        assertEquals(1280f - 1280f * 0.02f - landscapeRect.width, landscapeRect.x, 0.1f)
        assertEquals(720f - 720f * 0.03f - landscapeRect.height, landscapeRect.y, 0.1f)

        // Portrait 9:16 camera on a landscape 1280x720 canvas -> fits inside 28% height (201.6) with 9:16 width!
        val portraitInset = VideoSourceGeometry.place(spec, 9f / 16f, 1280, 720)
        assertEquals(9f / 16f, portraitInset.width / portraitInset.height, 0.001f)
        assertEquals(720f * 0.28f, portraitInset.height, 0.1f)

        // 90° widget rotation swaps aspect ratio from 16:9 to 9:16.
        val rotatedRect = VideoSourceGeometry.place(spec.copy(rotationDegrees = 90), 16f / 9f, 1280, 720)
        assertEquals(9f / 16f, rotatedRect.width / rotatedRect.height, 0.001f)

        // Crop enabled (50% width, 100% height of 16:9 -> 8:9 aspect ratio).
        val croppedRect = VideoSourceGeometry.place(
            spec.copy(cropEnabled = true, cropX = 0.25, cropY = 0.0, cropWidth = 0.5, cropHeight = 1.0),
            16f / 9f,
            1280,
            720,
        )
        assertEquals(8f / 9f, croppedRect.width / croppedRect.height, 0.001f)
    }

    @Test
    fun frontCameraMirrorDoesNotDoubleFlipWhenHalMirrors() {
        // Real HAL already mirrors front camera (det > 0): default widget (mirror=false) adds no extra flip.
        assertFalse(VideoSourceGeometry.effectiveMirror(isFront = true, frontHalMirroredTexMatrix, widgetMirror = false))
        // Toggling mirror on widget flips it.
        assertTrue(VideoSourceGeometry.effectiveMirror(isFront = true, frontHalMirroredTexMatrix, widgetMirror = true))

        // HAL that does NOT mirror front camera (det < 0): default widget mirrors it like Moblin.
        assertTrue(VideoSourceGeometry.effectiveMirror(isFront = true, identityYFlipTexMatrix, widgetMirror = false))
        assertFalse(VideoSourceGeometry.effectiveMirror(isFront = true, identityYFlipTexMatrix, widgetMirror = true))

        // Back camera: unmirrored by default, mirrored when widget mirror is on.
        assertFalse(VideoSourceGeometry.effectiveMirror(isFront = false, identityYFlipTexMatrix, widgetMirror = false))
        assertTrue(VideoSourceGeometry.effectiveMirror(isFront = false, identityYFlipTexMatrix, widgetMirror = true))
    }

    @Test
    fun textureMatrixAppliesMirrorCropAndRotationCorrectly() {
        val out = FloatArray(16)
        val backSpec = VideoSourceWidgetSpec(overlayId = "vs:1", cameraId = "0", isFront = false)

        // Unmodified back camera with Y-flip: (0,0) -> (0,1), (1,1) -> (1,0).
        VideoSourceGeometry.buildTextureMatrix(identityYFlipTexMatrix, 0, backSpec, out)
        val (blX, blY) = VideoSourceGeometry.transformUv(out, 0f, 0f)
        val (trX, trY) = VideoSourceGeometry.transformUv(out, 1f, 1f)
        assertEquals(0f, blX, 0.001f)
        assertEquals(1f, blY, 0.001f)
        assertEquals(1f, trX, 0.001f)
        assertEquals(0f, trY, 0.001f)

        // Mirror flips X: (0,0) -> (1,1), (1,0) -> (0,1).
        VideoSourceGeometry.buildTextureMatrix(identityYFlipTexMatrix, 0, backSpec.copy(mirror = true), out)
        assertEquals(1f, VideoSourceGeometry.transformUv(out, 0f, 0f).first, 0.001f)
        assertEquals(0f, VideoSourceGeometry.transformUv(out, 1f, 0f).first, 0.001f)

        // Crop middle half horizontally (0.25..0.75) and top half vertically (y=0..0.5 in top-left -> buffer y=0..0.5).
        val cropped = backSpec.copy(cropEnabled = true, cropX = 0.25, cropY = 0.0, cropWidth = 0.5, cropHeight = 0.5)
        VideoSourceGeometry.buildTextureMatrix(identityYFlipTexMatrix, 0, cropped, out)
        val (cTopLeftX, cTopLeftY) = VideoSourceGeometry.transformUv(out, 0f, 1f)
        val (cBotRightX, cBotRightY) = VideoSourceGeometry.transformUv(out, 1f, 0f)
        assertEquals(0.25f, cTopLeftX, 0.001f)
        assertEquals(0.0f, cTopLeftY, 0.001f)
        assertEquals(0.75f, cBotRightX, 0.001f)
        assertEquals(0.5f, cBotRightY, 0.001f)

        // 90° clockwise widget rotation: top-center of widget (0.5, 1) samples left-center of source (0, 0.5).
        VideoSourceGeometry.buildTextureMatrix(identityYFlipTexMatrix, 0, backSpec.copy(rotationDegrees = 90), out)
        val (rotX, rotY) = VideoSourceGeometry.transformUv(out, 0.5f, 1f)
        assertTrue(abs(rotX - 0f) < 0.001f && abs(rotY - 0.5f) < 0.001f, "got ($rotX, $rotY)")

        // Moblin order (rotate before cropping): at 90° CW, original bottom is now on the left, so
        // cropping the left half (cropX=0, cropWidth=0.5) must sample the original bottom half
        // (y_buf in 0.5..1.0) and produce aspect (9 * 0.5) / 16 = 4.5 / 16.
        val rot90LeftCrop = backSpec.copy(
            rotationDegrees = 90,
            cropEnabled = true,
            cropX = 0.0,
            cropY = 0.0,
            cropWidth = 0.5,
            cropHeight = 1.0,
        )
        VideoSourceGeometry.buildTextureMatrix(identityYFlipTexMatrix, 0, rot90LeftCrop, out)
        val (midX, midY) = VideoSourceGeometry.transformUv(out, 0.5f, 0.5f)
        assertEquals(0.5f, midX, 0.001f)
        assertEquals(0.75f, midY, 0.001f) // bottom half of original buffer (top-left origin)
        val rot90CropRect = VideoSourceGeometry.place(rot90LeftCrop, 16f / 9f, 1280, 720)
        assertEquals((9f * 0.5f) / 16f, rot90CropRect.width / rot90CropRect.height, 0.001f)
    }

    @Test
    fun cornerRadiusAndBorderMatchMoblinFormulas() {
        assertEquals(0f, VideoSourceGeometry.cornerRadiusPixels(0f, 200f, 100f), 0.001f)
        assertEquals(50f, VideoSourceGeometry.cornerRadiusPixels(1f, 200f, 100f), 0.001f)
        assertEquals(0f, VideoSourceGeometry.borderWidthPixels(0.0, 200f, 100f), 0.001f)
        assertEquals(2.5f, VideoSourceGeometry.borderWidthPixels(1.0, 200f, 100f), 0.001f)
    }
}
