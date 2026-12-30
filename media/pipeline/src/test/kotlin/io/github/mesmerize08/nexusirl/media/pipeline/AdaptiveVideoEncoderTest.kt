package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AdaptiveVideoEncoderTest {
    private class FakeManagedEncoder(
        val id: Int,
        override val width: Int,
        override val height: Int,
        bitrate: Long,
        val sink: MediaSink,
        private val onReleased: (FakeManagedEncoder) -> Unit,
        var emitOutput: Boolean = true,
    ) : AdaptiveVideoEncoder.ManagedEncoder {
        override val info: VideoEncoderInfo? = null

        @Volatile
        override var currentBitrate: Long = bitrate

        @Volatile
        override var appliedBitrate: Long = bitrate

        @Volatile
        override var stillPicture: Boolean = false

        @Volatile
        override var encodedFrames: Long = 0

        @Volatile
        override var limitedFrames: Long = 0

        @Volatile
        override var onFrameTimestamp: ((Long) -> Unit)? = null

        @Volatile
        var released = false
            private set

        @Volatile
        var configEmitted = false

        @Volatile
        var keyFrameEmitted = false

        val keyFrameRequests = AtomicInteger(0)
        val bitrateHistory = CopyOnWriteArrayList<Long>()

        override fun setBitrate(bitrate: Long) {
            currentBitrate = bitrate
            appliedBitrate = bitrate
            bitrateHistory += bitrate
        }

        override fun requestKeyFrame() {
            keyFrameRequests.incrementAndGet()
        }

        fun emitConfigAndKeyFrame(ptsUs: Long) {
            if (released || !emitOutput) {
                return
            }
            if (!configEmitted) {
                configEmitted = true
                sink.setVideoConfig(MpegTsVideoConfig.Avc(byteArrayOf(width.toByte(), height.toByte()), byteArrayOf(0x68)))
            }
            keyFrameEmitted = true
            encodedFrames++
            sink.writeVideo(byteArrayOf(width.toByte(), height.toByte()), MediaTime(ptsUs, 1_000_000), null, true)
        }

        fun emitFrame(ptsUs: Long, isSync: Boolean = false) {
            if (released || !emitOutput) {
                return
            }
            if (!configEmitted) {
                emitConfigAndKeyFrame(ptsUs)
                return
            }
            encodedFrames++
            sink.writeVideo(byteArrayOf(width.toByte(), height.toByte()), MediaTime(ptsUs, 1_000_000), null, isSync)
        }

        fun release() {
            if (!released) {
                released = true
                onReleased(this)
            }
        }
    }

    private class FakeHost(
        private val failSizes: Set<VideoSize> = emptySet(),
        private val shouldFailCreate: (VideoSize) -> Boolean = { false },
        private val isShortOfCodecs: () -> Boolean = { false },
        private val silentSizes: Set<VideoSize> = emptySet(),
        private val onCreate: ((VideoSize, FakeManagedEncoder) -> Unit)? = null,
        private val onAttach: ((FakeManagedEncoder) -> Boolean)? = null,
        private val autoEmitOnAttach: Boolean = true,
    ) : AdaptiveVideoEncoder.Host {
        override val cleanup = EncoderCleanup()
        private val nextId = AtomicInteger(1)
        val liveCodecs = AtomicInteger(0)
        val peakLiveCodecs = AtomicInteger(0)
        val attached = CopyOnWriteArrayList<FakeManagedEncoder>()
        val peakAttached = AtomicInteger(0)
        val createdSizes = CopyOnWriteArrayList<VideoSize>()
        val createdEncoders = CopyOnWriteArrayList<FakeManagedEncoder>()
        val attachAttempts = AtomicInteger(0)

        @Volatile
        var nextPtsUs = 1_000_000L

        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink): AdaptiveVideoEncoder.ManagedEncoder {
            val encoder = createEncoder(settings, sink)
            attached += encoder
            recordPeakAttached()
            encoder.emitConfigAndKeyFrame(nextPtsUs)
            nextPtsUs += 33_333
            return encoder
        }

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink): AdaptiveVideoEncoder.ManagedEncoder {
            val size = VideoSize(settings.width, settings.height)
            createdSizes += size
            if (isShortOfCodecs()) {
                throw IOException("Simulated codec shortage")
            }
            if (size in failSizes || shouldFailCreate(size)) {
                throw IllegalStateException("Simulated MediaCodec configure failure for $size")
            }
            return createEncoder(settings, sink)
        }

        override fun attach(encoder: AdaptiveVideoEncoder.ManagedEncoder): Boolean {
            val fake = encoder as FakeManagedEncoder
            attachAttempts.incrementAndGet()
            val ok = onAttach?.invoke(fake) ?: true
            if (!ok) {
                return false
            }
            attached += fake
            recordPeakAttached()
            if (autoEmitOnAttach && fake.emitOutput) {
                fake.emitConfigAndKeyFrame(nextPtsUs)
                nextPtsUs += 33_333
            }
            return true
        }

        override fun stop(encoder: AdaptiveVideoEncoder.ManagedEncoder): Boolean {
            val fake = encoder as FakeManagedEncoder
            attached.remove(fake)
            fake.release()
            return true
        }

        /** Simulates one GL pipeline frame delivered to all attached encoders. */
        fun pumpFrame(presentationNanos: Long) {
            val ptsUs = presentationNanos / 1_000L
            for (enc in attached.toList()) {
                enc.onFrameTimestamp?.invoke(presentationNanos)
            }
            for (enc in attached.toList()) {
                val sync = !enc.keyFrameEmitted || enc.keyFrameRequests.getAndSet(0) > 0
                enc.emitFrame(ptsUs, isSync = sync)
            }
        }

        private fun createEncoder(settings: VideoEncoderSettings, sink: MediaSink): FakeManagedEncoder {
            val size = VideoSize(settings.width, settings.height)
            val live = liveCodecs.incrementAndGet()
            peakLiveCodecs.accumulateAndGet(live, ::maxOf)
            val encoder = FakeManagedEncoder(
                id = nextId.getAndIncrement(),
                width = settings.width,
                height = settings.height,
                bitrate = settings.bitrate,
                sink = sink,
                onReleased = { liveCodecs.decrementAndGet() },
                emitOutput = size !in silentSizes,
            )
            createdEncoders += encoder
            onCreate?.invoke(size, encoder)
            return encoder
        }

        private fun recordPeakAttached() {
            peakAttached.accumulateAndGet(attached.size, ::maxOf)
        }
    }

    private class VerifyingSink : MediaSink {
        val configs = CopyOnWriteArrayList<Pair<Byte, Byte>>()
        val frames = CopyOnWriteArrayList<Triple<Byte, Byte, Long>>()
        val violations = CopyOnWriteArrayList<String>()
        private var currentHeader: Pair<Byte, Byte>? = null
        private var lastPtsUs = Long.MIN_VALUE

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        @Synchronized
        override fun setVideoConfig(config: MpegTsVideoConfig) {
            val avc = config as MpegTsVideoConfig.Avc
            val sps = avc.sequenceParameterSet!!
            currentHeader = sps[0] to sps[1]
            configs += currentHeader!!
        }

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        @Synchronized
        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            val sizeTag = accessUnit[0] to accessUnit[1]
            val ptsUs = presentationTimeStamp.value
            if (currentHeader != null && sizeTag != currentHeader) {
                violations += "Old-size frame $sizeTag arrived after header $currentHeader at $ptsUs"
            }
            if (ptsUs <= lastPtsUs) {
                violations += "Non-monotonic PTS $ptsUs <= $lastPtsUs"
            }
            lastPtsUs = ptsUs
            frames += Triple(sizeTag.first, sizeTag.second, ptsUs)
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return true
            }
            Thread.sleep(5)
        }
        return condition()
    }

    @Test
    fun fiftySwitchesKeepSteadyCodecsAndZeroOldFramesAfterHeader() {
        val host = FakeHost()
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1920, height = 1080, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val changes = CopyOnWriteArrayList<VideoSize>()
        val encoder = AdaptiveVideoEncoder.startForTest(settings, host, null, sink, onResolutionChanged = { changes += it })
        assertNotNull(encoder)

        var t = 10.0
        for (i in 0 until 50) {
            val down = i % 2 == 0
            encoder.setBitrate(if (down) 400_000 else 3_000_000)
            t += if (down) 1.0 else 4.0
            val expectedSwitches = i + 1
            encoder.onFrameTimestamp((t * 1e9).toLong())
            assertTrue(waitUntil { encoder.switchCount.get() >= expectedSwitches }, "Switch $expectedSwitches timed out")
        }

        assertEquals(50, encoder.switchCount.get())
        assertEquals(50, changes.size)
        assertTrue(host.peakLiveCodecs.get() <= 2, "Peak live codecs exceeded 2: ${host.peakLiveCodecs.get()}")
        assertTrue(host.peakAttached.get() <= 2, "Peak attached encoders exceeded 2: ${host.peakAttached.get()}")
        assertTrue(waitUntil { host.liveCodecs.get() == 1 && host.attached.size == 1 })
        assertTrue(sink.violations.isEmpty(), "Sink violations: ${sink.violations}")

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
        assertEquals(0, host.attached.size)
    }

    @Test
    fun replacementWithoutKeyFrameRollsBackAfterTimeoutAndKeepsOldFlowing() {
        val silentSize = VideoSize(284, 160)
        // Silent at 160p; 360p succeeds after rollback.
        val host = FakeHost(silentSizes = setOf(silentSize), autoEmitOnAttach = false)
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val changes = CopyOnWriteArrayList<VideoSize>()
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = sink,
            onResolutionChanged = { changes += it },
            cutoverTimeoutMs = 100,
        )
        assertNotNull(encoder)

        // Drop below 160p threshold -> tries 160p (silent: never emits headers/keyframe).
        encoder.setBitrate(50_000)
        // Pump frames while 160p is waiting for timeout; old 720p encoder must keep delivering!
        val framesBefore = sink.frames.size
        host.pumpFrame(10_000_000_000L)
        assertTrue(waitUntil { host.createdSizes.contains(silentSize) })
        // While 160p is attached and silent, old 720p encoder still produces output without a gap.
        host.pumpFrame(10_033_333_000L)
        host.pumpFrame(10_066_666_000L)
        assertTrue(waitUntil { sink.frames.size >= framesBefore + 3 }, "Old encoder must keep flowing during switch")

        // After the 100 ms timeout, 160p is rolled back, marked failed, and fallback 360p attaches.
        assertTrue(waitUntil(2_000) { host.createdSizes.contains(VideoSize(640, 360)) })
        assertTrue(waitUntil(2_000) { host.attached.any { it.width == 640 } })
        host.pumpFrame(10_200_000_000L)
        host.pumpFrame(10_233_333_000L)
        assertTrue(waitUntil(2_000) { encoder.currentSize == VideoSize(640, 360) })

        // Verify the silent 160p encoder was detached & released, and 160p is never retried.
        val silentEnc = host.createdEncoders.first { it.width == 284 }
        assertTrue(silentEnc.released, "Timed-out replacement must be released")
        assertFalse(host.attached.contains(silentEnc), "Timed-out replacement must be detached")
        assertEquals(listOf(VideoSize(640, 360)), changes)
        assertTrue(sink.violations.isEmpty(), "Sink violations: ${sink.violations}")

        // Pumping more frames at 50 kbps must not retry 160p again in this stream.
        val triesBefore = host.createdSizes.count { it == silentSize }
        host.pumpFrame(11_000_000_000L)
        Thread.sleep(60)
        assertEquals(triesBefore, host.createdSizes.count { it == silentSize })

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
        assertEquals(0, host.attached.size)
    }

    @Test
    fun aCodecShortagePassesAndOtherFailuresStay() {
        assertEquals("encoder", nullIfShort { "encoder" })
        assertEquals(null, nullIfShort<String> { throw IOException("no component") })
        assertFailsWith<IllegalArgumentException> { nullIfShort<String> { throw IllegalArgumentException("size") } }
    }

    /** As when a camera's decoder holds the last codec for a while. */
    @Test
    fun aCodecShortageDoesNotRuleOutTheSize() {
        val clock = FakeHostClock()
        val wanted = VideoSize(640, 360)
        var short = true
        val host = FakeHost(isShortOfCodecs = { short })
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = VerifyingSink(),
            clock = clock,
            initialRetryBackoffNanos = 10_000_000_000L,
        )
        assertNotNull(encoder)

        encoder.setBitrate(200_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(waitUntil { wanted in host.createdSizes })
        Thread.sleep(50)
        assertEquals(VideoSize(1280, 720), encoder.currentSize)

        short = false
        clock.advanceMillis(10_000)
        encoder.onFrameTimestamp(20_000_000_000L)
        assertTrue(waitUntil { encoder.currentSize == wanted }, "size ${encoder.currentSize}, tried: ${host.createdSizes}")
        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    /** As when a camera that is slow to open leaves every encoder without frames for the whole hand-over. */
    @Test
    fun handoverWithoutAnyFramesDoesNotRuleOutTheSize() {
        val wanted = VideoSize(284, 160)
        val host = FakeHost(autoEmitOnAttach = false)
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = sink,
            cutoverTimeoutMs = 1_100,
            initialRetryBackoffNanos = 200_000_000,
        )
        assertNotNull(encoder)

        encoder.setBitrate(50_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(waitUntil { host.attached.any { it.width == wanted.width } })
        assertTrue(waitUntil { host.createdEncoders.first { it.width == wanted.width }.released })

        // Frames again: the wanted size is tried once more and taken.
        var time = 13_000_000_000L
        assertTrue(
            waitUntil(6_000) {
                time += 33_333_333
                host.pumpFrame(time)
                encoder.currentSize == wanted
            },
            "sizes tried: ${host.createdSizes}",
        )
        assertTrue(sink.violations.isEmpty(), "Sink violations: ${sink.violations}")
        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun lateKeyFrameAfterRollbackNeverCutsOver() {
        val silent160 = VideoSize(284, 160)
        val silent360 = VideoSize(640, 360)
        val silent480 = VideoSize(854, 480)
        // All smaller sizes fail to produce keyframes -> stays on working 720p encoder.
        val host = FakeHost(
            silentSizes = setOf(silent160, silent360, silent480),
            autoEmitOnAttach = false,
        )
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = sink,
            cutoverTimeoutMs = 50,
        )
        assertNotNull(encoder)

        encoder.setBitrate(50_000)
        host.pumpFrame(10_000_000_000L)
        assertTrue(waitUntil(2_000) { host.createdEncoders.count { it.released } >= 3 })
        assertEquals(VideoSize(1280, 720), encoder.currentSize)
        assertEquals(1, host.attached.size)

        // Now deliver a late config + keyframe directly on the rolled-back 160p encoder's sink.
        val abandoned160 = host.createdEncoders.first { it.width == 284 }
        abandoned160.sink.setVideoConfig(MpegTsVideoConfig.Avc(byteArrayOf(284.toByte(), 160.toByte()), byteArrayOf(0x68)))
        abandoned160.sink.writeVideo(byteArrayOf(284.toByte(), 160.toByte()), MediaTime(11_000_000, 1_000_000), null, true)

        // Active working 720p encoder keeps producing frames under the original 720p header.
        host.pumpFrame(11_033_333_000L)
        assertEquals(1, sink.configs.size, "Late abandoned keyframe must never emit a new header")
        assertTrue(sink.violations.isEmpty(), "Sink violations: ${sink.violations}")

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun stopDuringSlowAttachWaitsAndLeavesNothingAttachedOrAlive() {
        val attachEntered = CountDownLatch(1)
        val releaseAttach = CountDownLatch(1)
        val host = FakeHost(
            onAttach = {
                attachEntered.countDown()
                releaseAttach.await(5, TimeUnit.SECONDS)
                true
            },
        )
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(settings, host, null, sink)
        assertNotNull(encoder)

        encoder.setBitrate(300_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(attachEntered.await(2, TimeUnit.SECONDS), "Switch did not enter attach()")

        val stopReturned = CountDownLatch(1)
        val stopper = Thread {
            encoder.stop()
            stopReturned.countDown()
        }.apply { start() }

        // While attach() is still blocked (even past 1 s), stop() must NOT return early leaving it attached.
        Thread.sleep(1_200)
        assertEquals(1L, stopReturned.count, "stop() must wait for slow attach to finish")

        releaseAttach.countDown()
        assertTrue(stopReturned.await(3, TimeUnit.SECONDS), "stop() did not finish after attach unblocked")
        stopper.join(1_000)

        assertEquals(0, host.attached.size, "Nothing may remain attached after stop()")
        assertEquals(0, host.liveCodecs.get(), "Nothing may remain alive after stop()")
    }

    @Test
    fun bitrateChangeDuringSwitchWinsOverStaleStartBitrate() {
        val created = CountDownLatch(1)
        val allowAttach = CountDownLatch(1)
        val host = FakeHost(
            onCreate = { size, _ ->
                if (size.height == 360) {
                    created.countDown()
                }
            },
            onAttach = { enc ->
                if (enc.height == 360) {
                    allowAttach.await(3, TimeUnit.SECONDS)
                }
                true
            },
        )
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(settings, host, null, sink)
        assertNotNull(encoder)

        // Start switch at 200 kbps -> triggers 360p replacement created with 200 kbps.
        encoder.setBitrate(200_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(created.await(2, TimeUnit.SECONDS))

        // While the replacement is mid-switch, live bitrate updates to 420 kbps.
        encoder.setBitrate(420_000)
        allowAttach.countDown()

        assertTrue(waitUntil { encoder.switchCount.get() == 1 })
        assertEquals(420_000L, encoder.currentBitrate, "Newest bitrate must win over stale start bitrate")
        val replacement = host.createdEncoders.last { it.height == 360 }
        assertEquals(420_000L, replacement.currentBitrate)

        encoder.stop()
    }

    @Test
    fun persistentEglAttachFailureBacksOffAndStaysOnWorkingEncoder() {
        val clock = FakeHostClock()
        var allowAttach = false
        val host = FakeHost(onAttach = { allowAttach })
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = sink,
            clock = clock,
            initialRetryBackoffNanos = 10_000_000_000L,
        )
        assertNotNull(encoder)

        encoder.setBitrate(200_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(waitUntil { host.attachAttempts.get() == 1 })

        // Subsequent frames before 10 s must NOT spin-retry EGL.
        Thread.sleep(50)
        encoder.onFrameTimestamp(11_000_000_000L)
        clock.advanceMillis(9_000)
        encoder.onFrameTimestamp(19_000_000_000L)
        Thread.sleep(50)
        assertEquals(1, host.attachAttempts.get(), "Persistent EGL failure must not spin-retry before 10 s backoff")
        assertEquals(VideoSize(1280, 720), encoder.currentSize)
        assertEquals(1, host.liveCodecs.get())

        // At +10 s, one retry occurs; still failing doubles backoff to 20 s.
        clock.advanceMillis(1_000)
        encoder.onFrameTimestamp(20_000_000_000L)
        assertTrue(waitUntil { host.attachAttempts.get() == 2 })
        clock.advanceMillis(19_000)
        encoder.onFrameTimestamp(39_000_000_000L)
        Thread.sleep(50)
        assertEquals(2, host.attachAttempts.get(), "Second EGL backoff must wait 20 s")

        // At +20 s, EGL recovers and switch succeeds.
        allowAttach = true
        clock.advanceMillis(1_000)
        encoder.onFrameTimestamp(40_000_000_000L)
        assertTrue(waitUntil { encoder.currentSize == VideoSize(640, 360) })

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun configuredSizeFailureBacksOffTenSecondsThenDoubles() {
        val clock = FakeHostClock()
        val fullSize = VideoSize(1280, 720)
        var failFull = true
        val host = FakeHost(shouldFailCreate = { size -> size == fullSize && failFull })
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(
            settings = settings,
            host = host,
            sizeLimits = null,
            sink = sink,
            clock = clock,
            initialRetryBackoffNanos = 10_000_000_000L,
        )
        assertNotNull(encoder)

        // Drop down to 360p cleanly.
        encoder.setBitrate(200_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        assertTrue(waitUntil { encoder.currentSize == VideoSize(640, 360) })

        // Signal returns -> tries 720p (fails). Must NOT spin-retry immediately!
        encoder.setBitrate(3_000_000)
        encoder.onFrameTimestamp(14_000_000_000L)
        assertTrue(waitUntil { host.createdSizes.count { it == fullSize } == 1 })
        Thread.sleep(50)
        clock.advanceMillis(9_000)
        encoder.onFrameTimestamp(23_000_000_000L)
        Thread.sleep(50)
        assertEquals(1, host.createdSizes.count { it == fullSize }, "Full size retry must wait 10 s")
        assertEquals(VideoSize(640, 360), encoder.currentSize)

        // At +10 s -> retries once (fails again -> backoff doubles to 20 s).
        clock.advanceMillis(1_000)
        encoder.onFrameTimestamp(24_000_000_000L)
        assertTrue(waitUntil { host.createdSizes.count { it == fullSize } == 2 })
        clock.advanceMillis(19_000)
        encoder.onFrameTimestamp(43_000_000_000L)
        Thread.sleep(50)
        assertEquals(2, host.createdSizes.count { it == fullSize }, "Second full size retry must wait 20 s")

        // At +20 s -> full size recovers cleanly.
        failFull = false
        clock.advanceMillis(1_000)
        encoder.onFrameTimestamp(44_000_000_000L)
        assertTrue(waitUntil { encoder.currentSize == fullSize })

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun runtimeConfigureFailureFallsBackToNextWorkingLadderSize() {
        val host = FakeHost(failSizes = setOf(VideoSize(284, 160)))
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1920, height = 1080, fps = 30, bitrate = 3_000_000, adaptiveResolution = true)
        val encoder = AdaptiveVideoEncoder.startForTest(settings, host, null, sink)
        assertNotNull(encoder)

        encoder.setBitrate(50_000)
        encoder.onFrameTimestamp(10_000_000_000L)

        assertTrue(waitUntil { encoder.currentSize == VideoSize(640, 360) })
        assertEquals(listOf(VideoSize(284, 160), VideoSize(640, 360)), host.createdSizes)
        assertTrue(sink.violations.isEmpty())

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun disabledAdaptiveResolutionNeverSwitches() {
        val host = FakeHost()
        val sink = VerifyingSink()
        val settings = VideoEncoderSettings(width = 1920, height = 1080, fps = 30, bitrate = 3_000_000, adaptiveResolution = false)
        val encoder = AdaptiveVideoEncoder.startForTest(settings, host, null, sink)
        assertNotNull(encoder)

        encoder.setBitrate(50_000)
        encoder.onFrameTimestamp(10_000_000_000L)
        Thread.sleep(50)
        assertEquals(0, encoder.switchCount.get())
        assertEquals(VideoSize(1920, 1080), encoder.currentSize)
        assertTrue(host.createdSizes.isEmpty())

        encoder.stop()
        assertEquals(0, host.liveCodecs.get())
    }

    @Test
    fun videoEncoderStartFailureReleasesInputSurfaceAndCodec() {
        var surfaceReleased = false
        var codecReleased = false
        var executorShutdown = false
        assertFailsWith<IllegalStateException> {
            VideoEncoder.configureAndStartCodec(
                configure = {},
                createSurface = { "fake-surface" },
                start = { throw IllegalStateException("MediaCodec.start failed") },
                releaseSurface = { surfaceReleased = true },
                releaseCodec = { codecReleased = true },
                shutdownExecutor = { executorShutdown = true },
            )
        }
        assertTrue(surfaceReleased, "Input surface must be released when codec.start() throws")
        assertTrue(codecReleased, "MediaCodec must be released when codec.start() throws")
        assertTrue(executorShutdown, "Parameter executor must shut down when codec.start() throws")
    }
}
