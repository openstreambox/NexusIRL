package io.github.mesmerize08.nexusirl.media.pipeline

import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Verifies real MediaCodec adaptive-resolution hand-over on the device/emulator:
 * - 50 consecutive resolution switches keep live codecs, input surfaces, EGL surfaces, and threads
 *   steady with zero leaks, while a simultaneous recording encoder stays at full size untouched.
 * - Hand-over frame timestamps traced from pipeline to sink stay within 200 ms + 1 frame interval
 *   on a size the emulator encodes at >= 20 fps (both down and up).
 */
@RunWith(AndroidJUnit4::class)
class AdaptiveResolutionEncoderTest {
    private data class CapturedFrame(val configIndex: Int, val ptsUs: Long, val isSync: Boolean, val wallNanos: Long)

    private class CaptureSink : MediaSink {
        val configs = CopyOnWriteArrayList<MpegTsVideoConfig>()
        val frames = CopyOnWriteArrayList<CapturedFrame>()
        val violations = CopyOnWriteArrayList<String>()
        private var lastPtsUs = Long.MIN_VALUE
        private var expectKeyAfterConfig = false
        private var currentConfigIndex = -1

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        @Synchronized
        override fun setVideoConfig(config: MpegTsVideoConfig) {
            configs += config
            currentConfigIndex = configs.size - 1
            expectKeyAfterConfig = true
        }

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        @Synchronized
        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            val ptsUs = presentationTimeStamp.value
            if (expectKeyAfterConfig && !isSync) {
                violations += "First frame after config #$currentConfigIndex at $ptsUs was not a key frame"
            }
            expectKeyAfterConfig = false
            if (ptsUs <= lastPtsUs) {
                violations += "Non-monotonic PTS: $ptsUs <= $lastPtsUs"
            }
            lastPtsUs = ptsUs
            frames += CapturedFrame(currentConfigIndex, ptsUs, isSync, System.nanoTime())
        }
    }

    @Test
    fun fiftySwitchesKeepSteadyCodecsSurfacesThreadsAndRecordingIntact() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fullSettings = VideoEncoderSettings(
            width = 1280,
            height = 720,
            fps = 30,
            bitrate = 3_000_000,
            hevc = false,
            adaptiveResolution = true,
        )
        val pipeline = VideoPipeline(context, fullSettings)
        pipeline.showCamera = false
        pipeline.start()
        try {
            // Independent recording encoder on the same pipeline (full 720p, non-adaptive).
            val recordingSink = CaptureSink()
            val recordingEncoder = pipeline.startEncoder(
                fullSettings.copy(adaptiveResolution = false, bitrate = 4_000_000),
                recordingSink,
            )
            assertNotNull("Recording encoder failed to start", recordingEncoder)

            // Adaptive stream encoder.
            val streamSink = CaptureSink()
            val switchSizes = CopyOnWriteArrayList<VideoSize>()
            val streamEncoder = AdaptiveVideoEncoder.start(pipeline, fullSettings, streamSink) { size ->
                switchSizes += size
            }
            assertNotNull("Adaptive stream encoder failed to start", streamEncoder)
            streamEncoder!!

            assertTrue(waitUntil(5_000) { streamSink.frames.size >= 5 && recordingSink.frames.size >= 5 })
            val baselineCodecs = VideoEncoder.ActiveResources.liveCodecs.get()
            val baselineInputSurfaces = VideoEncoder.ActiveResources.liveInputSurfaces.get()
            val baselineEglSurfaces = pipeline.liveEncoderSurfaceCount
            val baselineThreads = encoderThreadCount()
            val baselineAllThreads = Thread.activeCount()
            val initialRecordingConfig = recordingSink.configs.first() as MpegTsVideoConfig.Avc

            val targetSwitches = 50
            val simulatedSeconds = AtomicLong(System.nanoTime() / 1_000_000_000L + 1_000L)
            var peakCodecs = baselineCodecs
            var peakInputSurfaces = baselineInputSurfaces
            var peakEglSurfaces = baselineEglSurfaces
            var peakThreads = baselineThreads
            for (i in 0 until targetSwitches) {
                val down = i % 2 == 0
                streamEncoder.setBitrate(if (down) 350_000 else 3_000_000)
                val tsSeconds = simulatedSeconds.addAndGet(if (down) 1 else 4)
                val expectedCount = i + 1
                streamEncoder.onFrameTimestamp(tsSeconds * 1_000_000_000L)
                assertTrue(
                    "Switch $expectedCount did not complete",
                    waitUntil(5_000) {
                        peakCodecs = maxOf(peakCodecs, VideoEncoder.ActiveResources.liveCodecs.get())
                        peakInputSurfaces = maxOf(peakInputSurfaces, VideoEncoder.ActiveResources.liveInputSurfaces.get())
                        peakEglSurfaces = maxOf(peakEglSurfaces, pipeline.liveEncoderSurfaceCount)
                        peakThreads = maxOf(peakThreads, encoderThreadCount())
                        streamEncoder.switchCount.get() >= expectedCount
                    },
                )
            }

            // Wait for the final old codec & surfaces to release.
            assertTrue(
                waitUntil(3_000) {
                    VideoEncoder.ActiveResources.liveCodecs.get() == baselineCodecs &&
                        VideoEncoder.ActiveResources.liveInputSurfaces.get() == baselineInputSurfaces &&
                        pipeline.liveEncoderSurfaceCount == baselineEglSurfaces &&
                        encoderThreadCount() <= baselineThreads + 1
                },
            )
            val afterCodecs = VideoEncoder.ActiveResources.liveCodecs.get()
            val afterInputSurfaces = VideoEncoder.ActiveResources.liveInputSurfaces.get()
            val afterEglSurfaces = pipeline.liveEncoderSurfaceCount
            val afterThreads = encoderThreadCount()
            val afterAllThreads = Thread.activeCount()

            val summary = "50 switches done: switches=${switchSizes.size} configs=${streamSink.configs.size} " +
                "frames=${streamSink.frames.size} " +
                "codecs=$baselineCodecs->$afterCodecs(peak $peakCodecs) " +
                "inSurfaces=$baselineInputSurfaces->$afterInputSurfaces(peak $peakInputSurfaces) " +
                "eglSurfaces=$baselineEglSurfaces->$afterEglSurfaces(peak $peakEglSurfaces) " +
                "encThreads=$baselineThreads->$afterThreads(peak $peakThreads) " +
                "allThreads=$baselineAllThreads->$afterAllThreads " +
                "recFrames=${recordingSink.frames.size} recConfigs=${recordingSink.configs.size}"
            reportMetric(summary)

            assertEquals("Expected 50 switches", targetSwitches, switchSizes.size)
            assertEquals("Expected 51 configs (initial + 50 switches)", targetSwitches + 1, streamSink.configs.size)
            assertTrue("Expected zero sink violations: ${streamSink.violations}", streamSink.violations.isEmpty())
            assertEquals("Live codec leak", baselineCodecs, afterCodecs)
            assertEquals("Input surface leak", baselineInputSurfaces, afterInputSurfaces)
            assertEquals("EGL surface leak", baselineEglSurfaces, afterEglSurfaces)
            assertTrue("Never >2 live stream codecs: peak=$peakCodecs baseline=$baselineCodecs", peakCodecs <= baselineCodecs + 1)
            assertTrue(
                "Never >2 live stream input surfaces: peak=$peakInputSurfaces baseline=$baselineInputSurfaces",
                peakInputSurfaces <= baselineInputSurfaces + 1,
            )
            assertTrue(
                "Never >2 live stream EGL surfaces: peak=$peakEglSurfaces baseline=$baselineEglSurfaces",
                peakEglSurfaces <= baselineEglSurfaces + 1,
            )
            assertTrue("Encoder thread leak: baseline=$baselineThreads after=$afterThreads", afterThreads <= baselineThreads + 1)
            assertTrue(
                "Total thread count grew significantly: baseline=$baselineAllThreads after=$afterAllThreads",
                afterAllThreads <= baselineAllThreads + 6,
            )
            // Recording must never have restarted or changed SPS/PPS.
            assertEquals("Recording config should never change", 1, recordingSink.configs.size)
            assertTrue(
                "Recording SPS changed",
                (recordingSink.configs.first() as MpegTsVideoConfig.Avc).sequenceParameterSet
                    .contentEquals(initialRecordingConfig.sequenceParameterSet),
            )
            assertTrue("Recording should keep receiving frames", recordingSink.frames.size > 20)
            assertTrue("Recording violations: ${recordingSink.violations}", recordingSink.violations.isEmpty())

            streamEncoder.stop()
            pipeline.stopEncoder(recordingEncoder!!)
            assertTrue(
                "Resources did not drop to zero after stop",
                waitUntil(3_000) {
                    VideoEncoder.ActiveResources.liveCodecs.get() == 0 &&
                        VideoEncoder.ActiveResources.liveInputSurfaces.get() == 0 &&
                        pipeline.liveEncoderSurfaceCount == 0 &&
                        encoderThreadCount() == 0
                },
            )
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun handOverGapStaysWithin200MsPlusOneFrameDownAndUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fps = 30
        val frameIntervalMs = 1000.0 / fps
        val settings = VideoEncoderSettings(
            width = 640,
            height = 360,
            fps = fps,
            bitrate = 2_000_000,
            hevc = false,
            adaptiveResolution = true,
        )
        val pipeline = VideoPipeline(context, settings)
        pipeline.showCamera = false
        pipeline.start()
        try {
            val sink = CaptureSink()
            val streamEncoder = AdaptiveVideoEncoder.start(pipeline, settings, sink)
            assertNotNull("H.264 stream encoder failed to start", streamEncoder)
            streamEncoder!!

            // Warm up and verify the emulator actually encodes this size at >= 20 fps before switching.
            assertTrue(waitUntil(5_000) { sink.frames.size >= 10 })
            val measureStartIdx = sink.frames.size
            val measureStartNs = System.nanoTime()
            Thread.sleep(1_000)
            val elapsedSec = (System.nanoTime() - measureStartNs) / 1e9
            val preSwitchFrames = sink.frames.size - measureStartIdx
            val preSwitchFps = preSwitchFrames / elapsedSec
            Log.i(TAG, "H.264 pre-switch rate at 640x360: %.1f fps ($preSwitchFrames frames in %.2fs)".format(preSwitchFps, elapsedSec))
            assertTrue("Expected >= 20 fps before switch, got %.1f fps".format(preSwitchFps), preSwitchFps >= 20.0)
            val normalFrameIntervalMs = maxOf(frameIntervalMs, 1000.0 / preSwitchFps)
            val maxAllowedGapMs = 200.0 + normalFrameIntervalMs + 0.01

            // Trigger down-switch (360p -> 160p) by dropping bitrate below 100 kbps.
            streamEncoder.setBitrate(50_000)
            assertTrue("Down-switch did not complete", waitUntil(4_000) { streamEncoder.switchCount.get() >= 1 })
            Thread.sleep(500)

            // Trigger up-switch (160p -> 360p) by raising bitrate and letting the real 3 s hold-off pass.
            streamEncoder.setBitrate(2_000_000)
            assertTrue("Up-switch did not complete", waitUntil(6_000) { streamEncoder.switchCount.get() >= 2 })
            Thread.sleep(300)

            val allFrames = sink.frames.toList()
            val downBoundary = allFrames.indexOfFirst { it.configIndex == 1 }
            val upBoundary = allFrames.indexOfFirst { it.configIndex == 2 }
            assertTrue("Missing down-switch cutover frame", downBoundary > 0)
            assertTrue("Missing up-switch cutover frame", upBoundary > downBoundary)

            val downGapMs = (allFrames[downBoundary].ptsUs - allFrames[downBoundary - 1].ptsUs) / 1000.0
            val upGapMs = (allFrames[upBoundary].ptsUs - allFrames[upBoundary - 1].ptsUs) / 1000.0
            val downWallMs = (allFrames[downBoundary].wallNanos - allFrames[downBoundary - 1].wallNanos) / 1e6
            val upWallMs = (allFrames[upBoundary].wallNanos - allFrames[upBoundary - 1].wallNanos) / 1e6

            val downTrace = formatBoundaryTrace(allFrames, downBoundary)
            val upTrace = formatBoundaryTrace(allFrames, upBoundary)
            reportMetric(
                "H.264 hand-over trace: preFps=%.1f downPtsGap=%.1fms (wall=%.1fms) upPtsGap=%.1fms (wall=%.1fms) limit=%.1fms"
                    .format(preSwitchFps, downGapMs, downWallMs, upGapMs, upWallMs, maxAllowedGapMs),
            )
            reportMetric("H.264 down boundary frames: $downTrace")
            reportMetric("H.264 up boundary frames: $upTrace")

            assertTrue("Sink violations: ${sink.violations}", sink.violations.isEmpty())
            assertTrue(
                "Down-switch PTS gap %.1f ms exceeded %.1f ms".format(downGapMs, maxAllowedGapMs),
                downGapMs <= maxAllowedGapMs,
            )
            assertTrue(
                "Up-switch PTS gap %.1f ms exceeded %.1f ms".format(upGapMs, maxAllowedGapMs),
                upGapMs <= maxAllowedGapMs,
            )

            streamEncoder.stop()
        } finally {
            pipeline.stop()
        }
    }

    @Test
    fun hevcHandOverMeasuredOnEmulator() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fps = 30
        val settings = VideoEncoderSettings(
            width = 640,
            height = 360,
            fps = fps,
            bitrate = 2_000_000,
            hevc = true,
            adaptiveResolution = true,
        )
        val pipeline = VideoPipeline(context, settings)
        pipeline.showCamera = false
        pipeline.start()
        var running: AdaptiveVideoEncoder? = null
        try {
            val sink = CaptureSink()
            val streamEncoder = AdaptiveVideoEncoder.start(pipeline, settings, sink) ?: run {
                Log.i(TAG, "HEVC encoder unavailable on this device; skipping HEVC gap measurement")
                return
            }
            running = streamEncoder
            assertTrue(waitUntil(5_000) { sink.frames.size >= 5 })
            val measureStartIdx = sink.frames.size
            val measureStartNs = System.nanoTime()
            Thread.sleep(1_000)
            val elapsedSec = (System.nanoTime() - measureStartNs) / 1e9
            val preSwitchFps = (sink.frames.size - measureStartIdx) / elapsedSec

            streamEncoder.setBitrate(50_000)
            val downCompleted = waitUntil(5_000) { streamEncoder.switchCount.get() >= 1 }
            Thread.sleep(500)
            streamEncoder.setBitrate(2_000_000)
            // Up is wanted after 3 s. On a busy computer the software encoder may be too late for that
            // attempt; the next one is 10 s later.
            val upStartNs = System.nanoTime()
            val upCompleted = downCompleted && waitUntil(20_000) { streamEncoder.switchCount.get() >= 2 }
            val upSeconds = (System.nanoTime() - upStartNs) / 1e9
            Thread.sleep(300)

            val allFrames = sink.frames.toList()
            val downBoundary = allFrames.indexOfFirst { it.configIndex == 1 }
            val upBoundary = allFrames.indexOfFirst { it.configIndex == 2 }
            val normalFrameIntervalMs = maxOf(1000.0 / fps, if (preSwitchFps > 0.0) 1000.0 / preSwitchFps else 1000.0 / fps)
            val maxAllowedGapMs = 200.0 + normalFrameIntervalMs + 0.01
            val downGapMs = if (downBoundary > 0) (allFrames[downBoundary].ptsUs - allFrames[downBoundary - 1].ptsUs) / 1000.0 else null
            val upGapMs = if (upBoundary > downBoundary && downBoundary > 0) {
                (allFrames[upBoundary].ptsUs - allFrames[upBoundary - 1].ptsUs) / 1000.0
            } else {
                null
            }

            reportMetric(
                "HEVC hand-over trace: preFps=%.1f downCompleted=%b downPtsGap=%s upCompleted=%b upAfter=%.1fs upPtsGap=%s limit=%.1fms status=%s"
                    .format(
                        preSwitchFps,
                        downCompleted,
                        downGapMs?.let { "%.1fms".format(it) } ?: "n/a",
                        upCompleted,
                        upSeconds,
                        upGapMs?.let { "%.1fms".format(it) } ?: "n/a",
                        maxAllowedGapMs,
                        if (preSwitchFps >= 20.0) "verified" else "unproven_sw_below_20fps",
                    ),
            )
            if (downBoundary > 0) {
                reportMetric("HEVC down boundary frames: ${formatBoundaryTrace(allFrames, downBoundary)}")
            }
            if (upBoundary > downBoundary && downBoundary > 0) {
                reportMetric("HEVC up boundary frames: ${formatBoundaryTrace(allFrames, upBoundary)}")
            }
            assertTrue("HEVC sink violations: ${sink.violations}", sink.violations.isEmpty())
            if (preSwitchFps >= 20.0) {
                assertTrue("HEVC down-switch did not complete", downCompleted && downGapMs != null)
                assertTrue("HEVC up-switch did not complete", upCompleted && upGapMs != null)
                assertTrue(
                    "HEVC down-switch gap %.1f ms exceeded %.1f ms".format(downGapMs!!, maxAllowedGapMs),
                    downGapMs <= maxAllowedGapMs,
                )
                assertTrue(
                    "HEVC up-switch gap %.1f ms exceeded %.1f ms".format(upGapMs!!, maxAllowedGapMs),
                    upGapMs <= maxAllowedGapMs,
                )
            }
        } finally {
            // Also after a failed check, or its codec is still there in the next test.
            running?.stop()
            pipeline.stop()
        }
    }

    private fun formatBoundaryTrace(frames: List<CapturedFrame>, boundary: Int): String {
        val from = maxOf(0, boundary - 3)
        val to = minOf(frames.size, boundary + 3)
        return (from until to).joinToString(" -> ") { i ->
            val f = frames[i]
            val kind = if (f.isSync) "I" else "P"
            "c${f.configIndex}:$kind@${f.ptsUs}us"
        }
    }

    private fun reportMetric(message: String) {
        Log.i(TAG, message)
        val status = Bundle().apply { putString("metric", message) }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, status)
    }

    private fun encoderThreadCount(): Int = Thread.getAllStackTraces().keys.count { thread ->
        thread.isAlive && thread.name.startsWith("video-encoder")
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(10)
        }
        return condition()
    }

    private companion object {
        const val TAG = "AdaptiveResolutionTest"
    }
}
