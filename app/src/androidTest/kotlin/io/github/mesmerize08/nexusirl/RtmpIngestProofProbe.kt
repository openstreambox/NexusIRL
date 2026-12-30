package io.github.mesmerize08.nexusirl

import android.Manifest
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServerStream
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.stream.StreamConfig
import io.github.mesmerize08.nexusirl.stream.StreamController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end emulator probe for RTMP server ingest (skipped via [assumeTrue] unless `-e rtmpProof 1`
 * is passed, so ordinary `instrument` runs report it as skipped rather than silently passed).
 *
 * Host scripts forward a TCP port to the emulator and publish real H.264+AAC / HEVC+AAC via ffmpeg
 * while capturing the app's outgoing stream at a local receiver.
 */
@RunWith(AndroidJUnit4::class)
class RtmpIngestProofProbe {
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private data class FrameSample(
        val red: Triple<Int, Int, Int>,
        val green: Triple<Int, Int, Int>,
        val blue: Triple<Int, Int, Int>,
        val luminance: Double,
    ) {
        val isRgbBars: Boolean
            get() {
                val redOk = red.first > 150 && red.second < 90 && red.third < 90
                val greenOk = green.second > 150 && green.first < 90 && green.third < 90
                val blueOk = blue.third > 150 && blue.first < 90 && blue.second < 90
                return redOk && greenOk && blueOk
            }

        fun describe(): String = String.format(
            Locale.US,
            "R=(%d,%d,%d) G=(%d,%d,%d) B=(%d,%d,%d) lum=%.3f",
            red.first,
            red.second,
            red.third,
            green.first,
            green.second,
            green.third,
            blue.first,
            blue.second,
            blue.third,
            luminance,
        )
    }

    private fun grantPermissions() {
        val pkg = instrumentation.targetContext.packageName
        listOfNotNull(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.POST_NOTIFICATIONS else null,
        ).forEach { instrumentation.uiAutomation.grantRuntimePermission(pkg, it) }
    }

    private fun emit(line: String) {
        Log.i(TAG, line)
        instrumentation.sendStatus(
            1,
            Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n$line\n") },
        )
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    private fun captureBitmap(): Bitmap? {
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        StreamController.currentFrame(320) {
            bitmap = it
            latch.countDown()
        }
        if (!latch.await(3, TimeUnit.SECONDS)) return null
        return bitmap
    }

    private fun sampleBitmap(bmp: Bitmap): FrameSample {
        fun rgbAt(x: Int, y: Int): Triple<Int, Int, Int> {
            val px = bmp.getPixel(x.coerceIn(0, bmp.width - 1), y.coerceIn(0, bmp.height - 1))
            return Triple(Color.red(px), Color.green(px), Color.blue(px))
        }
        val barY = bmp.height / 4
        val red = rgbAt(bmp.width / 6, barY)
        val green = rgbAt(bmp.width / 2, barY)
        val blue = rgbAt(bmp.width * 5 / 6, barY)
        var sum = 0.0
        var count = 0
        for (y in 0 until bmp.height step 4) {
            for (x in 0 until bmp.width step 4) {
                val pixel = bmp.getPixel(x, y)
                sum += (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)) / 255.0
                count++
            }
        }
        return FrameSample(red, green, blue, if (count == 0) 0.0 else sum / count)
    }

    private fun savePng(bmp: Bitmap, name: String): String {
        val dir = File(instrumentation.targetContext.getExternalFilesDir(null), "proof-frames").apply { mkdirs() }
        val file = File(dir, "$name.png")
        file.outputStream().use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
        return file.absolutePath
    }

    /** Waits for a snapshot matching [predicate], optionally saving it as PNG; returns the matched sample. */
    private fun waitForFrame(timeoutMs: Long, saveAs: String? = null, predicate: (FrameSample) -> Boolean): FrameSample? {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var last: FrameSample? = null
        while (System.nanoTime() < deadline) {
            val bmp = captureBitmap()
            if (bmp != null) {
                try {
                    val sample = sampleBitmap(bmp)
                    last = sample
                    if (predicate(sample)) {
                        if (saveAs != null) savePng(bmp, saveAs)
                        return sample
                    }
                } finally {
                    bmp.recycle()
                }
            }
            Thread.sleep(60)
        }
        return null.also {
            if (last != null) emit("RTMP_PROOF_FRAME_TIMEOUT last=${last.describe()}")
        }
    }

    private fun ingestThreads(): List<String> = Thread.getAllStackTraces().keys
        .map { it.name }
        .filter { name ->
            name.startsWith("ingest-video-") ||
                name.startsWith("ingest-audio-") ||
                name.startsWith("rtmp-server") ||
                name == "audio-ingest"
        }
        .sorted()

    @Test
    fun runProbe() {
        assumeTrue("Pass -e rtmpProof 1 to run RTMP ingest emulator proof", args.getString("rtmpProof") == "1")
        grantPermissions()
        when (args.getString("phase") ?: "av") {
            "av" -> runAvPhase()
            "resilience" -> runResiliencePhase()
            "security" -> runSecurityAndImportPhase()
            else -> error("Unknown phase: ${args.getString("phase")}")
        }
    }

    private fun runAvPhase() {
        val port = args.getString("port")?.toInt() ?: 19350
        val key = args.getString("streamKey") ?: "proof-key-alpha"
        val latencyMs = args.getString("latencyMs")?.toInt() ?: 500
        val outUrl = args.getString("outUrl") ?: "rtmp://127.0.0.1:11936/rtmp"
        val durationSec = args.getString("durationSec")?.toInt() ?: 25
        val width = args.getString("width")?.toInt() ?: 320
        val height = args.getString("height")?.toInt() ?: 180
        val fps = args.getString("fps")?.toInt() ?: 25
        val software = args.getString("software") == "1"
        val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")
        val rtmpSceneId = UUID.fromString("11111111-2222-3333-4444-555555555555")

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val store = StreamController.settings(activity)
                val rtmpStream = SettingsRtmpServerStream(id = streamId, name = "ActionCam", streamKey = key, latency = latencyMs)
                val rtmpScene = SettingsScene(
                    id = rtmpSceneId,
                    name = "ActionCam",
                    cameraPosition = "RTMP",
                    rtmpCameraId = streamId,
                    overrideMic = true,
                    micId = rtmpStream.micId,
                )
                store.update { db ->
                    db.copy(
                        rtmpServer = SettingsRtmpServer(enabled = true, port = port, streams = listOf(rtmpStream), enabledChecked = true),
                        ingestsSoftwareVideoDecoding = software,
                        scenes = listOf(SettingsScene(name = "Back", cameraPosition = "Back"), rtmpScene),
                    )
                }
                StreamController.selectScene(activity, rtmpSceneId)
            }
            assertTrue("RTMP server did not start", waitUntil(10_000) { IngestController.state.value.running })
            scenario.onActivity { activity ->
                val video = VideoEncoderSettings(width = width, height = height, fps = fps, bitrate = 400_000)
                val err = StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
                assertEquals(null, err)
            }
            // Wait for the live pipeline & outgoing RTMP connection to settle before the camera connects.
            Thread.sleep(2_000)
            emit("RTMP_PROOF_READY port=${IngestController.state.value.port}")
            assertTrue("Ingest picture never arrived", waitUntil(30_000) { IngestController.isStreamReady(streamId) })
            emit(
                "RTMP_PROOF_STREAM_READY ready=${IngestController.isStreamReady(streamId)} " +
                    "status=${IngestController.remoteStatusText()} decoding=${IngestSource.decodingSourceCount}",
            )
            Thread.sleep(durationSec * 1_000L)
            emit(
                "RTMP_PROOF_AV_DONE ready=${IngestController.isStreamReady(streamId)} " +
                    "status=${IngestController.remoteStatusText()} decoding=${IngestSource.decodingSourceCount}",
            )

            scenario.onActivity { activity ->
                StreamController.stop(activity)
                StreamController.settings(activity).update { db ->
                    db.copy(rtmpServer = db.rtmpServer.copy(enabled = false))
                }
            }
            assertTrue("Server did not stop", waitUntil(10_000) { !IngestController.state.value.running })
            assertTrue("Decoders leaked", waitUntil(5_000) { IngestSource.decodingSourceCount == 0 })
        } finally {
            scenario.close()
        }
    }

    private fun runResiliencePhase() {
        val port = args.getString("port")?.toInt() ?: 19350
        val key = args.getString("streamKey") ?: "proof-key-resilience"
        val outUrl = args.getString("outUrl") ?: "rtmp://127.0.0.1:11936/rtmp"
        val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")
        val backSceneId = UUID.fromString("22222222-2222-3333-4444-555555555555")
        val rtmpSceneId = UUID.fromString("11111111-2222-3333-4444-555555555555")

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            val beforeThreads = ingestThreads()
            val beforeDecoders = IngestSource.decodingSourceCount
            emit("RTMP_PROOF_BEFORE decoders=$beforeDecoders threads=${beforeThreads.size}")

            scenario.onActivity { activity ->
                val store = StreamController.settings(activity)
                val rtmpStream = SettingsRtmpServerStream(id = streamId, name = "ActionCam", streamKey = key, latency = 400)
                val backScene = SettingsScene(id = backSceneId, name = "Back", cameraPosition = "Back")
                val rtmpScene = SettingsScene(
                    id = rtmpSceneId,
                    name = "ActionCam",
                    cameraPosition = "RTMP",
                    rtmpCameraId = streamId,
                    overrideMic = true,
                    micId = rtmpStream.micId,
                )
                store.update { db ->
                    db.copy(
                        rtmpServer = SettingsRtmpServer(enabled = true, port = port, streams = listOf(rtmpStream), enabledChecked = true),
                        scenes = listOf(backScene, rtmpScene),
                    )
                }
                StreamController.selectScene(activity, rtmpSceneId)
                val video = VideoEncoderSettings(width = 320, height = 180, fps = 25, bitrate = 800_000)
                StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
            }
            assertTrue("RTMP server did not start", waitUntil(10_000) { IngestController.state.value.running })
            emit("RTMP_PROOF_WAIT_PUB1 port=$port")

            // 1. Wait for publisher #1 RGB bars.
            val pub1Sample = waitForFrame(30_000, saveAs = "pub1_rtmp") {
                IngestController.isStreamReady(streamId) && it.isRgbBars
            }
            assertNotNull("Publisher 1 RGB bars did not appear", pub1Sample)
            emit("RTMP_PROOF_PUB1_READY ${pub1Sample!!.describe()}")

            // 2. Wait for publisher #1 to stop, then publisher #2 (in auto-reconnect loop) to connect.
            assertTrue("Publisher 1 did not disconnect", waitUntil(30_000) { !IngestController.isStreamConnected(streamId) })
            emit("RTMP_PROOF_PUB1_STOPPED")
            val pub2Sample = waitForFrame(30_000, saveAs = "pub2_rtmp") {
                IngestController.isStreamReady(streamId) && it.isRgbBars
            }
            assertNotNull("Publisher 2 RGB bars did not return", pub2Sample)
            emit("RTMP_PROOF_PUB2_READY ${pub2Sample!!.describe()}")

            // 3. Real background while live: host presses KEYCODE_HOME for 30 s, then brings app back.
            emit("RTMP_PROOF_BG_HOME_READY")
            assertTrue(
                "Activity did not enter real background after KEYCODE_HOME",
                waitUntil(20_000) { !StreamController.isUiVisibleForTest },
            )
            val bgEnteredMs = System.currentTimeMillis()
            emit("RTMP_PROOF_BG_ENTERED")
            // Stay alive through the full 30 s background period until host brings MainActivity back.
            val bgDeadline = System.nanoTime() + 60_000_000_000L
            var bgPolls = 0
            while (!StreamController.isUiVisibleForTest && System.nanoTime() < bgDeadline) {
                assertTrue("Server stopped in real background while live", IngestController.state.value.running)
                assertTrue("Ingest lost in real background while live", IngestController.isStreamReady(streamId))
                assertTrue("Outgoing stream stopped in real background", StreamController.isLive)
                bgPolls++
                Thread.sleep(500)
            }
            assertTrue("Activity did not return to foreground", StreamController.isUiVisibleForTest)
            val bgElapsedMs = System.currentTimeMillis() - bgEnteredMs
            assertTrue("Background duration too short: ${bgElapsedMs}ms", bgElapsedMs >= 29_000L)
            val afterBgSource = checkNotNull(IngestController.activeSource(streamId))
            val beforeBgReturnFrames = afterBgSource.renderedFrameCount
            val bgSample = waitForFrame(10_000, saveAs = "after_bg_30s") {
                afterBgSource.renderedFrameCount > beforeBgReturnFrames && it.isRgbBars
            }
            assertNotNull("RGB bars missing after returning from 30 s background", bgSample)
            emit("RTMP_PROOF_BG_OK bgMs=$bgElapsedMs polls=$bgPolls ${bgSample!!.describe()}")

            // 4. Outgoing stream stops and restarts: RGB bars stay/return.
            scenario.onActivity { activity -> StreamController.stop(activity) }
            assertTrue("Stream did not stop", waitUntil(10_000) { !StreamController.isLive })
            Thread.sleep(1_500)
            assertTrue("Server stopped while visible", IngestController.state.value.running)
            scenario.onActivity { activity ->
                val video = VideoEncoderSettings(width = 320, height = 180, fps = 25, bitrate = 800_000)
                StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
            }
            val restartSource = checkNotNull(IngestController.activeSource(streamId))
            val beforeRestartFrames = restartSource.renderedFrameCount
            val restartSample = waitForFrame(10_000) {
                restartSource.renderedFrameCount > beforeRestartFrames && it.isRgbBars
            }
            assertNotNull("RGB bars lost after stream restart", restartSample)
            emit("RTMP_PROOF_STREAM_RESTART_OK ${restartSample!!.describe()}")

            // 5. Kill the decoder once via test hook: server disconnects that exact publisher,
            //    camera reconnects on its own, and fresh RGB bars return.
            val doomedSource = checkNotNull(IngestController.activeSource(streamId))
            emit("RTMP_PROOF_DECODER_KILL_START")
            assertTrue(
                "Failed to trigger decoder failure hook",
                IngestController.failActiveSourceForTest(streamId, "Simulated decoder failure"),
            )
            assertTrue("Doomed source did not end", waitUntil(5_000) { doomedSource.isEnded })
            assertTrue(
                "Camera did not reconnect after decoder failure",
                waitUntil(25_000) {
                    val current = IngestController.activeSource(streamId)
                    current != null && current !== doomedSource && current.hasVideo
                },
            )
            val reconnectedSource = checkNotNull(IngestController.activeSource(streamId))
            val reconnectSample = waitForFrame(10_000, saveAs = "after_decoder_kill_reconnect") {
                reconnectedSource.hasVideo && it.isRgbBars
            }
            assertNotNull("RGB bars did not return after decoder kill auto-reconnect", reconnectSample)
            emit("RTMP_PROOF_DECODER_KILL_OK ${reconnectSample!!.describe()}")

            // 6. Capture the Back (emulated) camera scene once and save a PNG to explain the earlier 0.926 luminance.
            scenario.onActivity { activity -> StreamController.selectScene(activity, backSceneId) }
            val backSample = waitForFrame(8_000, saveAs = "back_camera") { !it.isRgbBars && it.luminance > 0.1 }
            emit("RTMP_PROOF_BACK_CAMERA ${backSample?.describe() ?: "none"}")
            // Switch immediately to RTMP and capture the brief Blur transition frame too (for comparison).
            scenario.onActivity { activity -> StreamController.selectScene(activity, rtmpSceneId) }
            Thread.sleep(50)
            captureBitmap()?.let { bmp ->
                try {
                    savePng(bmp, "rtmp_blur_transition")
                    emit("RTMP_PROOF_BLUR_TRANSITION ${sampleBitmap(bmp).describe()}")
                } finally {
                    bmp.recycle()
                }
            }
            val initialSwitchSource = checkNotNull(IngestController.activeSource(streamId))
            val initialBefore = initialSwitchSource.renderedFrameCount
            assertNotNull(
                "RTMP RGB bars did not latch after Back camera probe",
                waitForFrame(5_000) { initialSwitchSource.renderedFrameCount > initialBefore && it.isRgbBars },
            )

            // 7. 20 scene switches Back <-> RTMP: verify FRESH RGB bars after EVERY SINGLE switch!
            var builtInShownAfterLatch = 0
            for (i in 1..20) {
                scenario.onActivity { activity -> StreamController.selectScene(activity, backSceneId) }
                Thread.sleep(250)
                val source = checkNotNull(IngestController.activeSource(streamId)) { "Source lost on switch $i" }
                val renderedBefore = source.renderedFrameCount
                scenario.onActivity { activity -> StreamController.selectScene(activity, rtmpSceneId) }
                val saveName = when (i) {
                    1 -> "switch_01_rtmp"
                    10 -> "switch_10_rtmp"
                    20 -> "switch_20_rtmp"
                    else -> null
                }
                val sample = waitForFrame(5_000, saveAs = saveName) {
                    source.renderedFrameCount > renderedBefore && it.isRgbBars
                }
                assertNotNull("Switch $i did not deliver fresh RGB bars", sample)
                val delta = source.renderedFrameCount - renderedBefore
                // Double-check 200 ms later on switches 1, 10, 20 that no late camera frame overwrote the RTMP picture.
                if (i == 1 || i == 10 || i == 20) {
                    Thread.sleep(200)
                    val holdBmp = captureBitmap()
                    if (holdBmp != null) {
                        try {
                            val hold = sampleBitmap(holdBmp)
                            if (!hold.isRgbBars) {
                                builtInShownAfterLatch++
                                savePng(holdBmp, "switch_${i}_unexpected_non_rgb")
                            }
                        } finally {
                            holdBmp.recycle()
                        }
                    }
                }
                emit("RTMP_PROOF_SWITCH i=$i freshDelta=$delta ${sample!!.describe()}")
            }
            assertEquals("Built-in camera appeared after RTMP latched", 0, builtInShownAfterLatch)
            val midDecoders = IngestSource.decodingSourceCount
            val midThreads = ingestThreads()
            emit(
                "RTMP_PROOF_SWITCH20_OK switches=20/20 builtInAfterLatch=$builtInShownAfterLatch " +
                    "decoders=$midDecoders threads=${midThreads.size}",
            )
            assertEquals("Expected exactly 1 decoding source", 1, midDecoders)

            // 8. Stop stream, disable server, verify clean teardown (0 decoders, 0 ingest threads).
            scenario.onActivity { activity ->
                StreamController.stop(activity)
                StreamController.settings(activity).update { db ->
                    db.copy(rtmpServer = db.rtmpServer.copy(enabled = false))
                }
            }
            assertTrue("Server did not stop", waitUntil(10_000) { !IngestController.state.value.running })
            assertTrue(
                "Decoders or threads leaked",
                waitUntil(10_000) { IngestSource.decodingSourceCount == 0 && ingestThreads().isEmpty() },
            )
            val afterThreads = ingestThreads()
            val afterDecoders = IngestSource.decodingSourceCount
            emit("RTMP_PROOF_AFTER decoders=$afterDecoders threads=${afterThreads.size}")
            assertEquals(beforeDecoders, afterDecoders)
            assertEquals(beforeThreads, afterThreads)
        } finally {
            runCatching { scenario.close() }
        }
    }

    private fun runSecurityAndImportPhase() {
        val port = args.getString("port")?.toInt() ?: 19350
        val key = args.getString("streamKey") ?: "proof-secret-never-log-991"
        val rtmpSceneId = UUID.fromString("11111111-2222-3333-4444-555555555555")

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            // Proof 4: iOS Moblin settings import keeps unknown keys and never turns the server on.
            scenario.onActivity { activity ->
                val store = StreamController.settings(activity)
                store.update { db -> db.copy(rtmpServer = db.rtmpServer.copy(enabled = false)) }
                val iosJson = """
                    {
                      "rtmpServer": {
                        "enabled": true,
                        "port": $port,
                        "streams": [
                          {"id": "0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11", "name": "Drone", "streamKey": "$key", "latency": 500, "iosStreamExtra": 77}
                        ],
                        "iosServerExtra": "preserved"
                      },
                      "iosTopExtra": "yes",
                      "scenes": [
                        {"id": "11111111-2222-3333-4444-555555555555", "name": "Drone", "cameraPosition": "RTMP", "rtmpCameraId": "0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}
                      ]
                    }
                """.trimIndent()
                store.import(iosJson)
                assertFalse("Import turned RTMP server on!", store.current.rtmpServer.enabled)
                val exported = store.exportJson(includeSecrets = false)
                assertTrue("Lost iosStreamExtra", "\"iosStreamExtra\":77" in exported)
                assertTrue("Lost iosServerExtra", "\"iosServerExtra\":\"preserved\"" in exported)
                assertTrue("Lost iosTopExtra", "\"iosTopExtra\":\"yes\"" in exported)
                assertFalse("Secret leaked into export without keys", key in exported)
                assertEquals(key, store.resolve(store.current.rtmpServer.streams.single().streamKey))
            }
            assertTrue("Server must stay stopped after import", waitUntil(3_000) { !IngestController.state.value.running })
            emit("RTMP_PROOF_IMPORT_OK")

            // Proof 3a: Server off -> host tests connection refused.
            emit("RTMP_PROOF_SERVER_OFF port=$port")
            Thread.sleep(5_000)

            // Proof 3b & 3c: Server on -> host tests wrong key refused, then second publisher on same key.
            scenario.onActivity { activity ->
                val store = StreamController.settings(activity)
                store.update { db -> db.copy(rtmpServer = db.rtmpServer.copy(enabled = true)) }
                StreamController.selectScene(activity, rtmpSceneId)
            }
            assertTrue("Server did not start", waitUntil(10_000) { IngestController.state.value.running })
            emit("RTMP_PROOF_SECURITY_ON port=$port")
            Thread.sleep(25_000)

            scenario.onActivity { activity ->
                StreamController.settings(activity).update { db -> db.copy(rtmpServer = db.rtmpServer.copy(enabled = false)) }
            }
            assertTrue("Server did not stop", waitUntil(10_000) { !IngestController.state.value.running })
            assertTrue("Decoders leaked", waitUntil(5_000) { IngestSource.decodingSourceCount == 0 })
            emit("RTMP_PROOF_SECURITY_DONE decoders=${IngestSource.decodingSourceCount}")
        } finally {
            scenario.close()
        }
    }

    private companion object {
        const val TAG = "RtmpIngestProof"
    }
}
