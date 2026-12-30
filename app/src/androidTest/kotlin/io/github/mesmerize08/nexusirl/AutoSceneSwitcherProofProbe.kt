package io.github.mesmerize08.nexusirl

import android.Manifest
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.scene.AutoSceneSwitcherController
import io.github.mesmerize08.nexusirl.settings.RgbColor
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcherScene
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitchers
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServerStream
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsSceneWidget
import io.github.mesmerize08.nexusirl.settings.SettingsWidget
import io.github.mesmerize08.nexusirl.settings.SettingsWidgetText
import io.github.mesmerize08.nexusirl.settings.WidgetType
import io.github.mesmerize08.nexusirl.stream.StreamController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * End-to-end emulator proof for automatic scene switching (extends the [RtmpIngestProofProbe]
 * pattern; skipped via [assumeTrue] unless `-e autoSceneProof 1` is passed so normal `instrument`
 * runs report it as skipped).
 *
 * Exercises:
 * 1. Three scenes (Back, RTMP, Back + widget) at short times; RTMP is skipped while nothing is sent.
 * 2. Audio-only RTMP publisher stays connected (`isStreamConnected == true`), has no usable video
 *    (`isStreamVideoAvailable == false`), and its scene is never selected.
 * 3. With a video+audio RTMP publisher, all three scenes cycle in order and RTMP RGB bars appear.
 * 4. Stopping the RTMP camera after fresh RGB bars appear in that same turn leaves immediately;
 *    asserts disconnect observed and measures both time-to-scene-change and time-to-fallback-picture.
 * 5. Stopping the RTMP camera while another scene is on air changes nothing.
 * 6. Background while capturing keeps switching scenes on schedule.
 * 7. Turning the switcher off stops further switches.
 */
@RunWith(AndroidJUnit4::class)
class AutoSceneSwitcherProofProbe {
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

    private fun waitUntil(timeoutMs: Long, stepMs: Long = 25L, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            Thread.sleep(stepMs)
        }
        return condition()
    }

    private fun sampleCurrentFrame(): FrameSample? {
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        StreamController.currentFrame(320) {
            bitmap = it
            latch.countDown()
        }
        if (!latch.await(3, TimeUnit.SECONDS)) return null
        val bmp = bitmap ?: return null
        try {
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
        } finally {
            bmp.recycle()
        }
    }

    private fun recordTransitionsUntil(timeoutMs: Long, stopWhen: (List<UUID>) -> Boolean): List<UUID> {
        val observed = mutableListOf<UUID>()
        var last: UUID? = null
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val current = StreamController.selectedSceneId.value
            if (current != null && current != last) {
                observed += current
                last = current
                if (stopWhen(observed)) {
                    return observed
                }
            }
            Thread.sleep(50)
        }
        return observed
    }

    @Test
    fun runProbe() {
        assumeTrue("Pass -e autoSceneProof 1 to run auto scene switcher emulator proof", args.getString("autoSceneProof") == "1")
        grantPermissions()

        val port = args.getString("port")?.toInt() ?: 19350
        val key = args.getString("streamKey") ?: "proof-key-auto-scenes"
        val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")
        val scene1Id = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val scene2Id = UUID.fromString("22222222-2222-4222-8222-222222222222")
        val scene3Id = UUID.fromString("33333333-3333-4333-8333-333333333333")
        val widgetId = UUID.fromString("44444444-4444-4444-8444-444444444444")
        val switcherId = UUID.fromString("55555555-5555-4555-8555-555555555555")
        val names = mapOf(scene1Id to "Back", scene2Id to "RTMP", scene3Id to "BackWidget")

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val store = StreamController.settings(activity)
                val rtmpStream = SettingsRtmpServerStream(id = streamId, name = "ActionCam", streamKey = key, latency = 400)
                val textWidget = SettingsWidget(
                    id = widgetId,
                    name = "Badge",
                    type = WidgetType.TEXT,
                    text = SettingsWidgetText(
                        formatString = "SCENE 3",
                        backgroundColor = RgbColor(255, 214, 10, 1.0),
                        foregroundColor = RgbColor(0, 0, 0, 1.0),
                        fontSize = 48,
                    ),
                )
                val scene1 = SettingsScene(id = scene1Id, name = "Back", cameraPosition = "Back")
                val scene2 = SettingsScene(id = scene2Id, name = "ActionCam", cameraPosition = "RTMP", rtmpCameraId = streamId)
                val scene3 = SettingsScene(
                    id = scene3Id,
                    name = "BackWidget",
                    cameraPosition = "Back",
                    widgets = listOf(SettingsSceneWidget(widgetId = widgetId, x = 5.0, y = 5.0)),
                )
                val switcher = SettingsAutoSceneSwitcher(
                    id = switcherId,
                    name = "ProofLoop",
                    shuffle = false,
                    scenes = listOf(
                        SettingsAutoSceneSwitcherScene(sceneId = scene1Id, time = 3),
                        SettingsAutoSceneSwitcherScene(sceneId = scene2Id, time = 6),
                        SettingsAutoSceneSwitcherScene(sceneId = scene3Id, time = 3),
                    ),
                )
                store.update { db ->
                    db.copy(
                        rtmpServer = SettingsRtmpServer(enabled = true, port = port, streams = listOf(rtmpStream), enabledChecked = true),
                        widgets = listOf(textWidget),
                        scenes = listOf(scene1, scene2, scene3),
                        autoSceneSwitchers = SettingsAutoSceneSwitchers(switcherId = null, switchers = listOf(switcher)),
                    )
                }
                StreamController.selectScene(activity, scene3Id)
                AutoSceneSwitcherController.setSwitcher(activity, switcherId)
            }

            assertTrue("RTMP server did not start", waitUntil(10_000) { IngestController.state.value.running })
            assertEquals("ProofLoop", AutoSceneSwitcherController.activeSwitcherName.value)

            // 1. With no RTMP publisher: switcher cycles Back -> BackWidget -> Back, skipping RTMP.
            val skippedOrder = recordTransitionsUntil(15_000) { seq ->
                val start = seq.indexOf(scene1Id)
                start >= 0 && seq.size >= start + 3
            }
            val skipStart = skippedOrder.indexOf(scene1Id)
            val skippedSlice = skippedOrder.subList(skipStart, skipStart + 3)
            assertEquals(listOf(scene1Id, scene3Id, scene1Id), skippedSlice)
            assertFalse("RTMP scene must be skipped while offline", scene2Id in skippedOrder)
            emit("AUTO_PROOF_SKIP_OK order=${skippedSlice.joinToString("->") { names[it] ?: "?" }}")

            // 2. Audio-only RTMP publisher connects: connected=true, videoAvailable=false, scene never shown.
            emit("AUTO_PROOF_START_AUDIO_ONLY port=$port")
            assertTrue("Audio-only publisher did not connect", waitUntil(20_000) { IngestController.isStreamConnected(streamId) })
            assertFalse("Audio-only stream must not report video available", IngestController.isStreamVideoAvailable(streamId))
            val audioOnlyOrder = recordTransitionsUntil(12_000) { seq ->
                val start = seq.indexOf(scene1Id)
                start >= 0 && seq.size >= start + 3
            }
            val audioStart = audioOnlyOrder.indexOf(scene1Id)
            val audioSlice = audioOnlyOrder.subList(audioStart, audioStart + 3)
            assertEquals(listOf(scene1Id, scene3Id, scene1Id), audioSlice)
            assertFalse("Audio-only RTMP scene must never be selected", scene2Id in audioOnlyOrder)
            assertTrue("Audio-only publisher unexpectedly dropped", IngestController.isStreamConnected(streamId))
            assertFalse("Audio-only stream reported video available", IngestController.isStreamVideoAvailable(streamId))
            emit("AUTO_PROOF_AUDIO_ONLY_SKIP_OK order=${audioSlice.joinToString("->") { names[it] ?: "?" }}")
            emit("AUTO_PROOF_STOP_AUDIO_ONLY")
            assertTrue("Audio-only publisher did not stop", waitUntil(10_000) { !IngestController.isStreamConnected(streamId) })

            // 3. Start video+audio RTMP publisher: all three scenes go round in order (Back -> RTMP -> BackWidget -> Back).
            emit("AUTO_PROOF_START_RTMP port=$port")
            assertTrue("RTMP video did not become available", waitUntil(25_000) { IngestController.isStreamVideoAvailable(streamId) })

            var sawRtmpBars = false
            val fullOrder = mutableListOf<UUID>()
            var lastScene: UUID? = null
            val expectedCycle = listOf(scene1Id, scene2Id, scene3Id, scene1Id)
            val cycleDeadline = SystemClock.elapsedRealtime() + 25_000L
            while (SystemClock.elapsedRealtime() < cycleDeadline) {
                val cur = StreamController.selectedSceneId.value
                if (cur != null && cur != lastScene) {
                    fullOrder += cur
                    lastScene = cur
                }
                if (cur == scene2Id && !sawRtmpBars && IngestController.isStreamReady(streamId)) {
                    sawRtmpBars = sampleCurrentFrame()?.isRgbBars == true
                }
                val idx = fullOrder.indexOf(scene1Id)
                if (idx >= 0 && fullOrder.size >= idx + 4 && fullOrder.subList(idx, idx + 4) == expectedCycle) {
                    break
                }
                Thread.sleep(50)
            }
            val cycleStart = fullOrder.indexOf(scene1Id)
            val hasFullCycle = cycleStart >= 0 && fullOrder.size >= cycleStart + 4
            assertTrue("Did not observe full 3-scene cycle: ${fullOrder.map { names[it] }}", hasFullCycle)
            val cycleSlice = fullOrder.subList(cycleStart, cycleStart + 4)
            assertEquals(expectedCycle, cycleSlice)
            assertTrue("RTMP scene did not show RGB bars while on air", sawRtmpBars)
            emit("AUTO_PROOF_CYCLE_OK order=${cycleSlice.joinToString("->") { names[it] ?: "?" }} rtmpBars=$sawRtmpBars")

            // 4. Stop RTMP camera after fresh RGB bars appear in that same turn -> leaves at once;
            //    verify disconnect seen and measure both scene-change and fallback-picture latencies.
            scenario.onActivity { activity ->
                StreamController.settings(activity).update { db ->
                    val updated = db.autoSceneSwitchers.switchers.map { sw ->
                        if (sw.id == switcherId) {
                            sw.copy(
                                scenes = sw.scenes.map { entry ->
                                    if (entry.sceneId == scene2Id) entry.copy(time = 20) else entry
                                },
                            )
                        } else {
                            sw
                        }
                    }
                    db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = updated))
                }
            }
            if (StreamController.selectedSceneId.value == scene2Id) {
                val leftFirst = waitUntil(12_000) { StreamController.selectedSceneId.value != scene2Id }
                assertTrue("Did not leave RTMP before fresh turn", leftFirst)
            }
            val turnSource = checkNotNull(IngestController.activeSource(streamId)) { "RTMP source missing before turn 2" }
            val renderedBeforeTurn = turnSource.renderedFrameCount
            val reachedRtmp = waitUntil(15_000) { StreamController.selectedSceneId.value == scene2Id }
            assertTrue("Did not reach RTMP scene for disconnect test", reachedRtmp)
            var freshBarsSample: FrameSample? = null
            val freshBarsReady = waitUntil(8_000, stepMs = 40L) {
                if (StreamController.selectedSceneId.value != scene2Id) return@waitUntil false
                if (turnSource.renderedFrameCount <= renderedBeforeTurn) return@waitUntil false
                val sample = sampleCurrentFrame()
                if (sample?.isRgbBars == true) {
                    freshBarsSample = sample
                    true
                } else {
                    false
                }
            }
            assertTrue("Fresh RGB bars did not appear in turn 2 before stopping sender", freshBarsReady)
            val freshFramesInTurn = turnSource.renderedFrameCount - renderedBeforeTurn
            emit("AUTO_PROOF_FRESH_BARS_OK freshFrames=$freshFramesInTurn ${freshBarsSample!!.describe()}")

            val stopSignalAt = SystemClock.elapsedRealtime()
            emit("AUTO_PROOF_STOP_RTMP_ON_AIR")
            var disconnectObservedAt = -1L
            var sceneChangedAt = -1L
            val leaveDeadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < leaveDeadline) {
                val now = SystemClock.elapsedRealtime()
                if (disconnectObservedAt < 0 && !IngestController.isStreamConnected(streamId)) {
                    disconnectObservedAt = now
                }
                if (sceneChangedAt < 0 && StreamController.selectedSceneId.value != scene2Id) {
                    sceneChangedAt = now
                }
                if (disconnectObservedAt >= 0 && sceneChangedAt >= 0) {
                    break
                }
                Thread.sleep(10)
            }
            assertTrue("RTMP disconnect was not observed", disconnectObservedAt >= 0)
            assertTrue("Did not leave RTMP scene after publisher stopped", sceneChangedAt >= 0)
            val afterLeaveScene = StreamController.selectedSceneId.value
            assertNotNull(afterLeaveScene)
            assertEquals("Expected next scene in order after RTMP dropped", scene3Id, afterLeaveScene)

            var fallbackSample: FrameSample? = null
            var fallbackPictureAt = -1L
            val fallbackDeadline = SystemClock.elapsedRealtime() + 8_000L
            while (SystemClock.elapsedRealtime() < fallbackDeadline) {
                val sample = sampleCurrentFrame()
                if (sample != null && !sample.isRgbBars && sample.luminance > 0.1) {
                    fallbackSample = sample
                    fallbackPictureAt = SystemClock.elapsedRealtime()
                    break
                }
                Thread.sleep(20)
            }
            assertTrue("Next scene fallback picture did not appear", fallbackPictureAt >= 0)
            val signalToSceneChangeMs = sceneChangedAt - stopSignalAt
            val disconnectToSceneChangeMs = (sceneChangedAt - disconnectObservedAt).coerceAtLeast(0L)
            val signalToFallbackPictureMs = fallbackPictureAt - stopSignalAt
            val disconnectToFallbackPictureMs = (fallbackPictureAt - disconnectObservedAt).coerceAtLeast(0L)
            assertTrue("Left RTMP scene too slowly (${signalToSceneChangeMs}ms)", signalToSceneChangeMs < 5_000L)
            assertTrue("Fallback picture arrived too slowly (${signalToFallbackPictureMs}ms)", signalToFallbackPictureMs < 5_000L)
            emit(
                String.format(
                    Locale.US,
                    "AUTO_PROOF_LEAVE_ON_AIR_OK signalToSceneMs=%d disconnectToSceneMs=%d " +
                        "signalToPictureMs=%d disconnectToPictureMs=%d nextScene=%s fallback=%s",
                    signalToSceneChangeMs,
                    disconnectToSceneChangeMs,
                    signalToFallbackPictureMs,
                    disconnectToFallbackPictureMs,
                    names[afterLeaveScene] ?: "?",
                    fallbackSample!!.describe(),
                ),
            )

            // 5. Restart RTMP, then stop it while Back (scene1, 8s hold) is on air -> changes nothing!
            scenario.onActivity { activity ->
                StreamController.settings(activity).update { db ->
                    val updated = db.autoSceneSwitchers.switchers.map { sw ->
                        if (sw.id == switcherId) {
                            sw.copy(
                                scenes = sw.scenes.map { entry ->
                                    when (entry.sceneId) {
                                        scene1Id -> entry.copy(time = 8)
                                        scene2Id -> entry.copy(time = 3)
                                        else -> entry.copy(time = 3)
                                    }
                                },
                            )
                        } else {
                            sw
                        }
                    }
                    db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = updated))
                }
            }
            emit("AUTO_PROOF_RESTART_RTMP port=$port")
            assertTrue(
                "RTMP publisher 2 video did not become available",
                waitUntil(25_000) {
                    IngestController.isStreamVideoAvailable(streamId)
                },
            )
            if (StreamController.selectedSceneId.value == scene1Id) {
                val leftScene1 = waitUntil(12_000) { StreamController.selectedSceneId.value != scene1Id }
                assertTrue("Did not leave scene1 before fresh entry", leftScene1)
            }
            assertTrue("Did not enter scene1", waitUntil(15_000) { StreamController.selectedSceneId.value == scene1Id })
            val enteredScene1At = SystemClock.elapsedRealtime()
            emit("AUTO_PROOF_STOP_RTMP_OFF_AIR")
            assertTrue("RTMP publisher 2 did not stop", waitUntil(10_000) { !IngestController.isStreamConnected(streamId) })
            val checkUntil = maxOf(enteredScene1At + 4_000L, SystemClock.elapsedRealtime() + 2_000L)
            while (SystemClock.elapsedRealtime() < checkUntil) {
                assertEquals("Stopping off-air RTMP camera must not change scene", scene1Id, StreamController.selectedSceneId.value)
                Thread.sleep(50)
            }
            emit("AUTO_PROOF_OFF_AIR_STABLE_OK scene=${names[StreamController.selectedSceneId.value]}")

            // 6. Background while capturing keeps switching scenes automatically.
            scenario.onActivity { activity ->
                StreamController.settings(activity).update { db ->
                    val updated = db.autoSceneSwitchers.switchers.map { sw ->
                        if (sw.id == switcherId) {
                            sw.copy(scenes = sw.scenes.map { entry -> entry.copy(time = 2) })
                        } else {
                            sw
                        }
                    }
                    db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switchers = updated))
                }
                StreamController.startRecording(activity)
            }
            assertTrue("Recording did not start", waitUntil(5_000) { StreamController.recording.value != null })
            emit("AUTO_PROOF_BG_HOME")
            assertTrue("Activity did not enter background", waitUntil(15_000) { !StreamController.isUiVisibleForTest })
            val bgTransitions = mutableListOf<UUID>()
            var bgLast = StreamController.selectedSceneId.value
            val bgDeadline = SystemClock.elapsedRealtime() + 12_000L
            while (SystemClock.elapsedRealtime() < bgDeadline && bgTransitions.size < 2) {
                assertFalse("Activity unexpectedly returned to foreground early", StreamController.isUiVisibleForTest)
                val cur = StreamController.selectedSceneId.value
                if (cur != null && cur != bgLast) {
                    bgTransitions += cur
                    bgLast = cur
                }
                Thread.sleep(50)
            }
            assertTrue("Expected at least 2 switches in background: $bgTransitions", bgTransitions.size >= 2)
            emit("AUTO_PROOF_BG_OK transitions=${bgTransitions.joinToString("->") { names[it] ?: "?" }}")
            assertTrue("Activity did not return to foreground", waitUntil(15_000) { StreamController.isUiVisibleForTest })
            val recStopped = CountDownLatch(1)
            scenario.onActivity { activity ->
                StreamController.stopRecording(activity) { recStopped.countDown() }
            }
            assertTrue("Recording did not finish", recStopped.await(15, TimeUnit.SECONDS))

            // 7. Turn switcher off -> no switch happens afterwards.
            scenario.onActivity { activity ->
                AutoSceneSwitcherController.setSwitcher(activity, null)
            }
            assertNull(AutoSceneSwitcherController.activeSwitcherName.value)
            val sceneAtOff = StreamController.selectedSceneId.value
            val offCheckDeadline = SystemClock.elapsedRealtime() + 8_000L
            while (SystemClock.elapsedRealtime() < offCheckDeadline) {
                assertEquals("Scene switched after auto scene switcher was turned off", sceneAtOff, StreamController.selectedSceneId.value)
                Thread.sleep(100)
            }
            emit("AUTO_PROOF_OFF_NO_SWITCH_OK scene=${names[sceneAtOff]}")

            // Clean teardown.
            scenario.onActivity { activity ->
                StreamController.settings(activity).update { db ->
                    db.copy(rtmpServer = db.rtmpServer.copy(enabled = false))
                }
            }
            assertTrue("Server did not stop", waitUntil(10_000) { !IngestController.state.value.running })
            assertTrue("Decoders leaked", waitUntil(5_000) { IngestSource.decodingSourceCount == 0 })
            emit("AUTO_PROOF_DONE")
        } finally {
            runCatching { scenario.close() }
        }
    }

    private companion object {
        const val TAG = "AutoSceneProof"
    }
}
