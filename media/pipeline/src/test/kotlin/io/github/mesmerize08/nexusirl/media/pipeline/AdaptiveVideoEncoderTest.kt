package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdaptiveVideoEncoderTest {
    private class FakeEncoder(
        override val width: Int,
        override val height: Int,
        bitrate: Long,
        val sink: MediaSink,
        private val liveCodecs: AtomicInteger,
        private val maxLiveCodecs: AtomicInteger,
    ) : AdaptiveVideoEncoder.ManagedEncoder {
        override val info: VideoEncoderInfo? = null
        override var currentBitrate: Long = bitrate
        override var appliedBitrate: Long = bitrate
        override var stillPicture: Boolean = false
        override var encodedFrames: Long = 0
        override var limitedFrames: Long = 0
        override var onFrameTimestamp: ((Long) -> Unit)? = null
        var released = false

        init {
            val live = liveCodecs.incrementAndGet()
            maxLiveCodecs.accumulateAndGet(live, ::maxOf)
            // Encode width into SPS[0] so tests can verify config matches frame origin.
            sink.setVideoConfig(MpegTsVideoConfig.Avc(byteArrayOf((width / 10).toByte()), byteArrayOf(0x68)))
        }

        fun emitFrame(ptsUs: Long, isSync: Boolean) {
            encodedFrames++
            sink.writeVideo(byteArrayOf((width / 10).toByte()), MediaTime(ptsUs, 1_000_000), null, isSync)
        }

        override fun setBitrate(bitrate: Long) {
            currentBitrate = bitrate
            appliedBitrate = bitrate
        }

        override fun requestKeyFrame() = Unit

        override fun release() {
            if (!released) {
                released = true
                liveCodecs.decrementAndGet()
            }
        }
    }

    private class FakeHost(private val failSizes: Set<VideoSize> = emptySet()) : AdaptiveVideoEncoder.Host {
        val liveCodecs = AtomicInteger(0)
        val maxLiveCodecs = AtomicInteger(0)
        val created = AtomicInteger(0)

        @Volatile
        var active: FakeEncoder? = null

        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): AdaptiveVideoEncoder.ManagedEncoder {
            created.incrementAndGet()
            return FakeEncoder(settings.width, settings.height, settings.bitrate, sink, liveCodecs, maxLiveCodecs).also {
                active = it
            }
        }

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): AdaptiveVideoEncoder.ManagedEncoder {
            val size = VideoSize(settings.width, settings.height)
            if (size in failSizes) {
                throw IllegalArgumentException("Unsupported size $size")
            }
            created.incrementAndGet()
            return FakeEncoder(settings.width, settings.height, settings.bitrate, sink, liveCodecs, maxLiveCodecs)
        }

        override fun swap(old: AdaptiveVideoEncoder.ManagedEncoder, new: AdaptiveVideoEncoder.ManagedEncoder): Boolean {
            if (active !== old) {
                return false
            }
            active = new as FakeEncoder
            return true
        }

        override fun stop(encoder: AdaptiveVideoEncoder.ManagedEncoder) {
            if (active === encoder) {
                active = null
            }
            encoder.release()
        }
    }

    private class VerifyingSink : MediaSink {
        var currentSpsTag: Byte? = null
        var lastPtsUs: Long = Long.MIN_VALUE
        var framesReceived = 0
        var violations = CopyOnWriteArrayList<String>()

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        @Synchronized
        override fun setVideoConfig(config: MpegTsVideoConfig) {
            currentSpsTag = (config as MpegTsVideoConfig.Avc).sequenceParameterSet!![0]
        }

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        @Synchronized
        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            val tag = accessUnit[0]
            if (tag != currentSpsTag) {
                violations.add("Frame tag $tag did not match active header $currentSpsTag")
            }
            val ptsUs = presentationTimeStamp.value
            if (ptsUs <= lastPtsUs) {
                violations.add("Non-monotonic PTS: $ptsUs <= $lastPtsUs")
            }
            lastPtsUs = ptsUs
            framesReceived++
        }
    }

    @Test
    fun fiftySwitchesKeepSteadyCodecsAndZeroOldFramesAfterHeader() {
        val host = FakeHost()
        val sink = VerifyingSink()
        val switches = CopyOnWriteArrayList<VideoSize>()
        val settings = VideoEncoderSettings(
            width = 1920,
            height = 1080,
            fps = 30,
            bitrate = 5_000_000,
            adaptiveResolution = true,
        )
        val controller = AdaptiveVideoEncoder.startForTest(settings, host, null, sink) { switches += it }!!
        var timeSeconds = 1.0
        var current = host.active!!
        current.emitFrame((timeSeconds * 1e6).toLong(), true)

        val targetSwitches = 50
        for (i in 0 until targetSwitches) {
            val down = i % 2 == 0
            // Alternate between 480p (300 kbps) and 1080p (5 Mbps); advance past 3 s hold-off when going up.
            controller.setBitrate(if (down) 300_000 else 5_000_000)
            timeSeconds += if (down) 0.1 else 3.1
            val expectedCount = i + 1
            controller.onFrameTimestamp((timeSeconds * 1e9).toLong())
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (controller.switchCount.get() < expectedCount && System.nanoTime() < deadline) {
                Thread.sleep(1)
            }
            assertEquals(expectedCount, controller.switchCount.get(), "Switch $expectedCount did not finish")
            val old = current
            current = host.active!!
            // Simulate a frame on the new encoder, plus a late draining frame from the old encoder.
            current.emitFrame((timeSeconds * 1e6).toLong(), true)
            old.emitFrame(((timeSeconds + 0.01) * 1e6).toLong(), false)
        }

        // Wait briefly for the last old.release() on switchExecutor to complete.
        val releaseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (host.liveCodecs.get() > 1 && System.nanoTime() < releaseDeadline) {
            Thread.sleep(1)
        }
        assertEquals(1, host.liveCodecs.get(), "Exactly one live codec at steady state")
        assertTrue(host.maxLiveCodecs.get() <= 2, "At most 2 live codecs during overlap, saw ${host.maxLiveCodecs.get()}")
        assertEquals(targetSwitches, switches.size)
        assertTrue(sink.violations.isEmpty(), "Hand-over violations: ${sink.violations}")
        assertEquals(targetSwitches + 1, sink.framesReceived)
        assertEquals(51L, controller.encodedFrames)

        controller.stop()
        assertEquals(0, host.liveCodecs.get(), "All codecs released after stop")
    }

    @Test
    fun runtimeConfigureFailureFallsBackToNextWorkingRung() {
        // Suppose 160p (284x160) fails to configure at runtime -> must fall back to 360p (640x360).
        val host = FakeHost(failSizes = setOf(VideoSize(284, 160)))
        val sink = VerifyingSink()
        val switched = CountDownLatch(1)
        val settings = VideoEncoderSettings(
            width = 1920,
            height = 1080,
            fps = 30,
            bitrate = 5_000_000,
            adaptiveResolution = true,
        )
        val controller = AdaptiveVideoEncoder.startForTest(settings, host, null, sink) { switched.countDown() }!!
        controller.setBitrate(50_000) // Below 160p threshold.
        controller.onFrameTimestamp(1_000_000_000L)
        assertTrue(switched.await(5, TimeUnit.SECONDS))
        assertEquals(VideoSize(640, 360), controller.currentSize)
        controller.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun disabledAdaptiveResolutionNeverSwitches() {
        val host = FakeHost()
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(
            width = 1920,
            height = 1080,
            fps = 30,
            bitrate = 5_000_000,
            adaptiveResolution = false,
        )
        val controller = AdaptiveVideoEncoder.startForTest(settings, host, null, sink)!!
        controller.setBitrate(50_000)
        controller.onFrameTimestamp(1_000_000_000L)
        controller.onFrameTimestamp(5_000_000_000L)
        assertEquals(0, controller.switchCount.get())
        assertEquals(1, host.created.get())
        assertEquals(VideoSize(1920, 1080), controller.currentSize)
        controller.stop()
        assertEquals(0, host.liveCodecs.get())
    }
}
