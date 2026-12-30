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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end emulator probe for RTMP server ingest (does nothing unless `-e rtmpProof 1` is passed,
 * like `EncoderRateControlProbe`, so ordinary `instrument` runs skip it immediately).
 *
 * Host scripts forward a TCP port to the emulator and publish real H.264+AAC / HEVC via ffmpeg
 * while capturing the app's outgoing stream at a local receiver.
 */
@RunWith(AndroidJUnit4::class)
class RtmpIngestProofProbe {
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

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
            Thread.sleep(100)
        }
        return condition()
    }

    private fun snapshotLuminance(): Double {
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        StreamController.currentFrame(320) {
            bitmap = it
            latch.countDown()
        }
        if (!latch.await(3, TimeUnit.SECONDS)) return 0.0
        val bmp = bitmap ?: return 0.0
        try {
            var sum = 0.0
            var count = 0
            for (y in 0 until bmp.height step 4) {
                for (x in 0 until bmp.width step 4) {
                    val pixel = bmp.getPixel(x, y)
                    sum += (0.299 * Color.red(pixel) + 0.587 * Color.green(pixel) + 0.114 * Color.blue(pixel)) / 255.0
                    count++
                }
            }
            return if (count == 0) 0.0 else sum / count
        } finally {
            bmp.recycle()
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
        if (args.getString("rtmpProof") != "1") {
            return
        }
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
        val outUrl = args.getString("outUrl") ?: "rtmp://127.0.0.1:11935/rtmp"
        val durationSec = args.getString("durationSec")?.toInt() ?: 22
        val width = args.getString("width")?.toInt() ?: 320
        val height = args.getString("height")?.toInt() ?: 180
        val fps = args.getString("fps")?.toInt() ?: 20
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
            emit("RTMP_PROOF_READY port=${IngestController.state.value.port}")

            scenario.onActivity { activity ->
                val video = VideoEncoderSettings(width = width, height = height, fps = fps, bitrate = 800_000)
                val err = StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
                assertEquals(null, err)
            }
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
        val outUrl = args.getString("outUrl") ?: "rtmp://127.0.0.1:11935/rtmp"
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
                val video = VideoEncoderSettings(width = 320, height = 180, fps = 20, bitrate = 800_000)
                StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
            }
            assertTrue("RTMP server did not start", waitUntil(10_000) { IngestController.state.value.running })
            emit("RTMP_PROOF_WAIT_PUB1 port=$port")

            // 1. Wait for publisher #1 (allowing one frame tick for GL to latch the rendered picture).
            var lum1 = 0.0
            assertTrue(
                "Publisher 1 picture did not appear",
                waitUntil(30_000) {
                    IngestController.isStreamReady(streamId) && snapshotLuminance().also { lum1 = it } > 0.1
                },
            )
            emit("RTMP_PROOF_PUB1_READY lum=$lum1")

            // 2. Wait for publisher #1 to stop, then publisher #2 to return.
            assertTrue("Publisher 1 did not disconnect", waitUntil(30_000) { !IngestController.isStreamConnected(streamId) })
            emit("RTMP_PROOF_PUB1_STOPPED")
            var lum2 = 0.0
            assertTrue(
                "Publisher 2 picture did not return",
                waitUntil(30_000) {
                    IngestController.isStreamReady(streamId) && snapshotLuminance().also { lum2 = it } > 0.1
                },
            )
            emit("RTMP_PROOF_PUB2_READY lum=$lum2")

            // 3. Background while live: server & ingest stay alive.
            scenario.onActivity { activity -> StreamController.setUiVisible(activity, false) }
            Thread.sleep(3_000)
            assertTrue("Server stopped in background while live", IngestController.state.value.running)
            assertTrue("Ingest lost in background while live", IngestController.isStreamReady(streamId))
            scenario.onActivity { activity -> StreamController.setUiVisible(activity, true) }
            var lumBg = 0.0
            assertTrue(
                "Picture black after returning from background",
                waitUntil(10_000) {
                    IngestController.isStreamReady(streamId) && snapshotLuminance().also { lumBg = it } > 0.1
                },
            )
            emit("RTMP_PROOF_BG_OK lum=$lumBg")

            // 4. Outgoing stream stops and restarts: picture stays/returns.
            scenario.onActivity { activity -> StreamController.stop(activity) }
            assertTrue("Stream did not stop", waitUntil(10_000) { !StreamController.isLive })
            Thread.sleep(1_500)
            assertTrue("Server stopped while visible", IngestController.state.value.running)
            scenario.onActivity { activity ->
                val video = VideoEncoderSettings(width = 320, height = 180, fps = 20, bitrate = 800_000)
                StreamController.goLive(activity, StreamConfig(url = outUrl, video = video, srtLatency = 2000))
            }
            var lumRestart = 0.0
            assertTrue(
                "Ingest picture lost after stream restart",
                waitUntil(10_000) {
                    IngestController.isStreamReady(streamId) && snapshotLuminance().also { lumRestart = it } > 0.1
                },
            )
            emit("RTMP_PROOF_STREAM_RESTART_OK lum=$lumRestart")

            // 5. Switch scenes back and forth 20 times.
            for (i in 1..20) {
                scenario.onActivity { activity -> StreamController.selectScene(activity, backSceneId) }
                Thread.sleep(150)
                scenario.onActivity { activity -> StreamController.selectScene(activity, rtmpSceneId) }
                Thread.sleep(150)
            }
            assertTrue(
                "Picture did not return after 20 scene switches",
                waitUntil(5_000) { IngestController.isStreamReady(streamId) && snapshotLuminance() > 0.1 },
            )
            val lumSwitch = snapshotLuminance()
            val midDecoders = IngestSource.decodingSourceCount
            val midThreads = ingestThreads()
            emit("RTMP_PROOF_SWITCH20_OK lum=$lumSwitch decoders=$midDecoders threads=${midThreads.size}")
            assertEquals("Expected exactly 1 decoding source", 1, midDecoders)

            // 6. Stop stream, disable server, verify clean teardown (0 decoders, 0 ingest threads).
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
            scenario.close()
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
            // Give host up to 25 s to run wrong-key + same-key replacement checks.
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
