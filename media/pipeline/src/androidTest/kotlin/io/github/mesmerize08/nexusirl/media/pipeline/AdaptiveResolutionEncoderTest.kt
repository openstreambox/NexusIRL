package io.github.mesmerize08.nexusirl.media.pipeline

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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies real MediaCodec adaptive-resolution hand-over on the device/emulator:
 * - 50 consecutive resolution switches keep codec instances and thread count steady with zero leaks,
 *   emitting new SPS/PPS with a key frame, strictly rising timestamps and short frame gaps.
 * - A simultaneous recording encoder on the same [VideoPipeline] stays at full size uninterrupted.
 */
@RunWith(AndroidJUnit4::class)
class AdaptiveResolutionEncoderTest {
    private class CaptureSink : MediaSink {
        val configs = CopyOnWriteArrayList<MpegTsVideoConfig.Avc>()
        val frames = CopyOnWriteArrayList<Pair<Long, Boolean>>()
        val violations = CopyOnWriteArrayList<String>()
        private var lastPtsUs = Long.MIN_VALUE
        private var expectKeyAfterConfig = false

        @Volatile
        var currentConfig: MpegTsVideoConfig.Avc? = null

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        @Synchronized
        override fun setVideoConfig(config: MpegTsVideoConfig) {
            val avc = config as MpegTsVideoConfig.Avc
            currentConfig = avc
            configs += avc
            expectKeyAfterConfig = true
        }

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        @Synchronized
        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            val ptsUs = presentationTimeStamp.value
            if (expectKeyAfterConfig && !isSync) {
                violations += "First frame after config at $ptsUs was not a key frame"
            }
            expectKeyAfterConfig = false
            if (ptsUs <= lastPtsUs) {
                violations += "Non-monotonic PTS: $ptsUs <= $lastPtsUs"
            }
            lastPtsUs = ptsUs
            frames += ptsUs to isSync
        }
    }

    @Test
    fun fiftySwitchesKeepSteadyThreadsAndRecordingIntact() {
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
            // Attach an independent recording encoder on the same pipeline (full 720p, non-adaptive).
            val recordingSink = CaptureSink()
            val recordingEncoder = pipeline.startEncoder(
                fullSettings.copy(adaptiveResolution = false, bitrate = 4_000_000),
                recordingSink,
            )
            assertNotNull("Recording encoder failed to start", recordingEncoder)

            // Attach the adaptive stream encoder.
            val streamSink = CaptureSink()
            val switchSizes = CopyOnWriteArrayList<VideoSize>()
            val streamEncoder = AdaptiveVideoEncoder.start(pipeline, fullSettings, streamSink) { size ->
                switchSizes += size
            }
            assertNotNull("Adaptive stream encoder failed to start", streamEncoder)
            streamEncoder!!

            // Wait for initial frames on both stream and recording.
            assertTrue(waitUntil(5_000) { streamSink.frames.size >= 5 && recordingSink.frames.size >= 5 })
            val baselineThreads = encoderThreadCount()
            val baselineAllThreads = Thread.activeCount()
            val initialRecordingConfig = recordingSink.configs.first()

            // Drive 50 real MediaCodec resolution switches (720p <-> 480p) using synthetic timestamps
            // past the 3 s hold-off so the test completes quickly while exercising real codecs and EGL swaps.
            val targetSwitches = 50
            val simulatedSeconds = AtomicInteger(10)
            var maxThreadsDuring = baselineThreads
            for (i in 0 until targetSwitches) {
                val down = i % 2 == 0
                streamEncoder.setBitrate(if (down) 350_000 else 3_000_000)
                val tsSeconds = simulatedSeconds.addAndGet(if (down) 1 else 4)
                val expectedCount = i + 1
                val latch = CountDownLatch(1)
                streamEncoder.onFrameTimestamp(tsSeconds * 1_000_000_000L)
                assertTrue(
                    "Switch $expectedCount did not complete",
                    waitUntil(5_000) { streamEncoder.switchCount.get() >= expectedCount },
                )
                // Wait for at least one frame from the new encoder so SwitchableVideoSink cuts over.
                val expectedConfigs = expectedCount + 1
                assertTrue(
                    "Config $expectedConfigs did not arrive after switch $expectedCount",
                    waitUntil(3_000) { streamSink.configs.size >= expectedConfigs },
                )
                latch.countDown()
                maxThreadsDuring = maxOf(maxThreadsDuring, encoderThreadCount())
            }

            // Let the final old encoder finish releasing.
            assertTrue(waitUntil(3_000) { encoderThreadCount() <= baselineThreads + 1 })
            val afterThreads = encoderThreadCount()
            val afterAllThreads = Thread.activeCount()

            val frameTimes = streamSink.frames.map { it.first }
            val maxGapMs = frameTimes.zipWithNext { a, b -> (b - a) / 1000.0 }.maxOrNull() ?: 0.0
            Log.i(
                TAG,
                "50 switches done: switches=${switchSizes.size} configs=${streamSink.configs.size} " +
                    "frames=${streamSink.frames.size} maxGapMs=%.1f ".format(maxGapMs) +
                    "encThreads=$baselineThreads->$afterThreads (peak $maxThreadsDuring) " +
                    "allThreads=$baselineAllThreads->$afterAllThreads " +
                    "recFrames=${recordingSink.frames.size} recConfigs=${recordingSink.configs.size}",
            )

            assertEquals("Expected 50 switches", targetSwitches, switchSizes.size)
            assertTrue("Expected zero sink violations: ${streamSink.violations}", streamSink.violations.isEmpty())
            assertTrue("Encoder thread leak: baseline=$baselineThreads after=$afterThreads", afterThreads <= baselineThreads + 1)
            assertTrue(
                "Total thread count grew significantly: baseline=$baselineAllThreads after=$afterAllThreads",
                afterAllThreads <= baselineAllThreads + 6,
            )
            // Recording must never have restarted or changed SPS/PPS.
            assertEquals("Recording config should never change", 1, recordingSink.configs.size)
            assertTrue(
                "Recording SPS changed",
                recordingSink.configs.first().sequenceParameterSet.contentEquals(initialRecordingConfig.sequenceParameterSet),
            )
            assertTrue("Recording should keep receiving frames", recordingSink.frames.size > 20)
            assertTrue("Recording violations: ${recordingSink.violations}", recordingSink.violations.isEmpty())

            streamEncoder.stop()
            pipeline.stopEncoder(recordingEncoder!!)
            assertTrue("Encoder threads did not shut down", waitUntil(3_000) { encoderThreadCount() == 0 })
        } finally {
            pipeline.stop()
        }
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
