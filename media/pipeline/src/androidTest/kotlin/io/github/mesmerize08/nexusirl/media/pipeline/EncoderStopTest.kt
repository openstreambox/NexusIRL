package io.github.mesmerize08.nexusirl.media.pipeline

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real encoders on a real pipeline whose GL thread or codec hangs: ending a stream or a recording
 * goes on after a limited time and says that the encoder is still there, no other encoder starts
 * until it is gone, and it is released in the end.
 */
@RunWith(AndroidJUnit4::class)
class EncoderStopTest {
    private class CountingSink : MediaSink {
        val frames = AtomicInteger()

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        override fun setVideoConfig(config: MpegTsVideoConfig) = Unit

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            frames.incrementAndGet()
        }
    }

    private class CountingMuxer : Mp4Muxer {
        val samples = AtomicInteger()
        val lateCalls = AtomicInteger()

        @Volatile
        var closed = false

        override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 0

        override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 1

        override fun start() = Unit

        override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
            samples.incrementAndGet()
            if (closed) {
                lateCalls.incrementAndGet()
            }
        }

        override fun stop() = Unit

        override fun release() {
            closed = true
        }
    }

    private val settings = VideoEncoderSettings(width = 640, height = 360, fps = 30, bitrate = 1_000_000)
    private val cleanup = EncoderCleanup()
    private val hang = CountDownLatch(1)
    private lateinit var pipeline: VideoPipeline
    private var codecsBefore = 0

    @Before
    fun startPipeline() {
        codecsBefore = VideoEncoder.ActiveResources.liveCodecs.get()
        pipeline = VideoPipeline(InstrumentationRegistry.getInstrumentation().targetContext, settings)
        // Not the shared one: a failure here must not keep the other tests from starting encoders.
        pipeline.encoderCleanup = cleanup
        pipeline.showCamera = false
        pipeline.start()
    }

    @After
    fun stopPipeline() {
        hang.countDown()
        pipeline.stop()
    }

    @Test
    fun aHangingGlThreadHoldsUpNeitherTheCallerNorTheNextStart() {
        val encoder = startedEncoder()
        val hanging = CountDownLatch(1)
        encoder.onFrameTimestamp = {
            hanging.countDown()
            hang.await()
        }
        assertTrue(hanging.await(5, TimeUnit.SECONDS))

        val (stopped, stopMillis) = timed { pipeline.stopEncoder(encoder) }
        assertFalse("reported as stopped while the GL thread still hangs", stopped)
        assertTrue("waited $stopMillis ms", stopMillis < MAX_WAIT_MILLIS)
        assertTrue(cleanup.pending)

        val (second, startMillis) = timed { pipeline.startEncoder(settings, CountingSink()) }
        assertNull("a second encoder next to one that is still being released", second)
        assertTrue("waited $startMillis ms", startMillis < MAX_WAIT_MILLIS)
        assertEquals(codecsBefore + 1, VideoEncoder.ActiveResources.liveCodecs.get())

        hang.countDown()
        assertReleasedAndUsableAgain()
    }

    @Test
    fun theUiThreadNeverWaitsForAnEncoder() {
        val encoder = startedEncoder()
        val hanging = CountDownLatch(1)
        encoder.onFrameTimestamp = {
            hanging.countDown()
            hang.await()
        }
        assertTrue(hanging.await(5, TimeUnit.SECONDS))

        var stopped = true
        var millis = Long.MAX_VALUE
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val result = timed { pipeline.stopEncoder(encoder) }
            stopped = result.first
            millis = result.second
        }
        assertFalse(stopped)
        assertTrue("held up the UI for $millis ms", millis < 1_000)

        hang.countDown()
        assertReleasedAndUsableAgain()
    }

    @Test
    fun aCodecThatHangsWhileBeingCreatedIsReleasedOnceItIsThere() {
        val real = pipeline.encoderFactory
        val created = AtomicInteger()
        pipeline.encoderFactory = { encoderSettings, sink ->
            created.incrementAndGet()
            hang.await()
            real(encoderSettings, sink)
        }
        val (first, millis) = timed { pipeline.startEncoder(settings, CountingSink()) }
        assertNull(first)
        assertTrue("waited $millis ms", millis < MAX_WAIT_MILLIS)
        assertNull(pipeline.startEncoder(settings, CountingSink()))
        assertEquals("asked for another codec while one hangs", 1, created.get())

        hang.countDown()
        assertReleasedAndUsableAgain()
    }

    /** The recording is closed, and may be published, while its encoder still hangs: nothing may reach the file then. */
    @Test
    fun aRecordingIsClosedForGoodWhileItsEncoderStillHangs() {
        val file = CountingMuxer()
        val recorder = Mp4Recorder(file, settings.width, settings.height)
        recorder.setNoAudio()
        val encoder = pipeline.startEncoder(settings, recorder)
        assertNotNull("no encoder", encoder)
        assertTrue("nothing recorded", waitUntil(5_000) { file.samples.get() > 0 })
        val hanging = CountDownLatch(1)
        encoder!!.onFrameTimestamp = {
            hanging.countDown()
            hang.await()
        }
        assertTrue(hanging.await(5, TimeUnit.SECONDS))

        assertFalse(pipeline.stopEncoder(encoder))
        assertTrue("not saved", recorder.stop())
        val closed = CountDownLatch(1)
        recorder.whenClosed { closed.countDown() }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertTrue(file.closed)
        val samples = file.samples.get()

        hang.countDown()
        assertReleasedAndUsableAgain()
        assertEquals("written after the end", samples, file.samples.get())
        assertEquals(0, file.lateCalls.get())
    }

    private fun startedEncoder(): VideoEncoder {
        val sink = CountingSink()
        val encoder = pipeline.startEncoder(settings, sink)
        assertNotNull("no encoder", encoder)
        assertTrue("no picture", waitUntil(5_000) { sink.frames.get() > 0 })
        return encoder!!
    }

    private fun assertReleasedAndUsableAgain() {
        assertTrue("never released", cleanup.awaitNone(TimeUnit.SECONDS.toNanos(10)))
        assertEquals(codecsBefore, VideoEncoder.ActiveResources.liveCodecs.get())
        assertEquals(0, pipeline.liveEncoderSurfaceCount)
        assertTrue(pipeline.stopEncoder(startedEncoder()))
        assertEquals(codecsBefore, VideoEncoder.ActiveResources.liveCodecs.get())
    }

    private fun <T> timed(action: () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        val result = action()
        return result to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    private fun waitUntil(timeoutMillis: Long, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (!condition()) {
            if (System.nanoTime() > end) {
                return false
            }
            Thread.sleep(20)
        }
        return true
    }

    private companion object {
        const val MAX_WAIT_MILLIS = 8_000L
    }
}
