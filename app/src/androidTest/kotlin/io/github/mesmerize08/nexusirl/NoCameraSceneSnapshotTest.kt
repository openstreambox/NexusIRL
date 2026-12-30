package io.github.mesmerize08.nexusirl

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.CameraManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.media.pipeline.Overlay
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Switching to a scene without a camera, as the app does it: the camera's picture is gone at once. */
@RunWith(AndroidJUnit4::class)
class NoCameraSceneSnapshotTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun VideoPipeline.requestSnapshot() = CompletableFuture<Bitmap?>().also { result -> takeSnapshot { result.complete(it) } }

    private fun CompletableFuture<Bitmap?>.await(): Bitmap? = get(5, TimeUnit.SECONDS)

    /** Mean brightness (0 to 1) of the picture's [left] or right half. */
    private fun Bitmap.brightness(left: Boolean): Double {
        val columns = if (left) 8 until width / 2 - 8 else width / 2 + 8 until width - 8
        val pixels = (8 until height - 8 step 8).flatMap { y -> (columns step 8).map { x -> getPixel(x, y) } }
        return pixels.sumOf { (0.299 * Color.red(it) + 0.587 * Color.green(it) + 0.114 * Color.blue(it)) / 255 } / pixels.size
    }

    private fun VideoPipeline.waitForBrightness(what: String, left: Boolean, accept: (Double) -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        var last: Double? = null
        while (System.nanoTime() < deadline) {
            last = requestSnapshot().await()?.brightness(left)
            if (last != null && accept(last)) return
            Thread.sleep(50)
        }
        throw AssertionError("$what never appeared, last brightness $last")
    }

    @Test
    fun noSnapshotShowsTheCameraAfterTheSwitch() {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.CAMERA)
        assumeTrue("no camera", context.getSystemService(CameraManager::class.java).cameraIdList.isNotEmpty())
        val camera = SettingsScene(name = "Back", cameraPosition = "Back")
        val noCamera = SettingsScene(name = "None", cameraPosition = "None")
        val pipeline = VideoPipeline(context, VideoEncoderSettings(640, 360, 30, 1_000_000), onError = {})
        try {
            IngestController.attachToNewPipeline(pipeline, camera)
            pipeline.start()
            // After the start: a pipeline that does not run yet takes no widgets.
            val widget = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            pipeline.setOverlays(listOf(Overlay(id = "widget", bitmap = widget, x = 0f, y = 0f, width = 320f, height = 360f)))
            repeat(5) { round ->
                pipeline.waitForBrightness("the camera's picture", left = false) { it > 0.1 }
                IngestController.applySceneToPipeline(pipeline, noCamera, null)
                // The first is taken before the next picture is composed, the others around it.
                val snapshots = List(4) { index ->
                    if (index > 0) Thread.sleep(15)
                    pipeline.requestSnapshot()
                }
                val brightness = snapshots.map { it.await()?.brightness(left = false) }
                assertTrue("round $round shows the camera after the switch: $brightness", brightness.all { it == null || it < 0.02 })
                pipeline.waitForBrightness("the widget", left = true) { it > 0.9 }
                pipeline.waitForBrightness("black beside the widget", left = false) { it < 0.02 }
                IngestController.applySceneToPipeline(pipeline, camera, null)
            }
        } finally {
            pipeline.stop()
        }
    }
}
