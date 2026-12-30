package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Mp4RecorderTest {
    /** Records calls; writes fail from [failFromWrite] (counting from 1) on, like MPEG4Writer on a full disk. */
    private class FakeMuxer(val failFromWrite: Int = Int.MAX_VALUE, val failStop: Boolean = false) : Mp4Muxer {
        var writes = 0
        var started = false
        var stopped = false
        var released = false
        var videoTrackAdded = false
        var audioTrackAdded = false
        val writtenSamples = ArrayList<Triple<Int, Long, Boolean>>()

        override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray): Int {
            audioTrackAdded = true
            return 1
        }

        override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>): Int {
            videoTrackAdded = true
            return 0
        }

        override fun start() {
            started = true
        }

        override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
            writes++
            if (writes >= failFromWrite) {
                throw IllegalStateException("writer stopped")
            }
            writtenSamples.add(Triple(track, presentationUs, isKeyFrame))
        }

        override fun stop() {
            stopped = true
            if (failStop) {
                throw IllegalStateException("stop failed")
            }
        }

        override fun release() {
            released = true
        }
    }

    private val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())

    private fun started(muxer: FakeMuxer) = Mp4Recorder(muxer, 1280, 720).apply {
        setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
    }

    private fun Mp4Recorder.video(frames: IntRange) {
        for (frame in frames) {
            writeVideo(ByteArray(10), MediaTime(frame.toLong(), 30), null, frame == 0)
        }
    }

    @Test
    fun normalRecordingIsPlayable() {
        val muxer = FakeMuxer()
        val recorder = started(muxer)
        recorder.video(0 until 5)
        assertTrue(recorder.stop())
        assertEquals(5, recorder.videoFrames)
        assertTrue(muxer.stopped)
        assertTrue(muxer.released)
    }

    @Test
    fun failedFirstWriteIsNotPlayable() {
        val muxer = FakeMuxer(failFromWrite = 1)
        val recorder = started(muxer)
        recorder.video(0 until 5)
        assertFalse(recorder.stop())
        assertEquals(0, recorder.videoFrames)
        assertTrue(muxer.released)
    }

    @Test
    fun failureAfterGoodFramesKeepsTheVideoUpToIt() {
        val muxer = FakeMuxer(failFromWrite = 4)
        val recorder = started(muxer)
        recorder.video(0 until 10)
        // Finalising still worked, so the first three frames play; the failure is reported.
        assertTrue(recorder.stop())
        // The writer stops at the first failure; frames after it are not attempted.
        assertEquals(4, muxer.writes)
        assertEquals(3, recorder.videoFrames)
        assertTrue(recorder.failed)
        assertTrue(muxer.released)
    }

    @Test
    fun failedStopIsNotPlayable() {
        val muxer = FakeMuxer(failStop = true)
        val recorder = started(muxer)
        recorder.video(0 until 5)
        assertFalse(recorder.stop())
        assertTrue(muxer.released)
    }

    @Test
    fun nothingRecordedIsNotPlayable() {
        val muxer = FakeMuxer()
        val recorder = started(muxer)
        assertFalse(recorder.stop())
        assertTrue(muxer.released)
    }

    @Test
    fun writeFailureNotifiesCallbackOnceAndKeepsPlayableFragments() {
        val notifications = AtomicInteger(0)
        val failureLatch = CountDownLatch(1)
        val muxer = object : Mp4Muxer {
            var writes = 0
            override val hasPlayableOutput: Boolean get() = writes >= 2
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                writes++
                if (writes >= 3) throw IOException("No space left on device")
            }
            override fun stop() = throw IOException("No space left on device")
            override fun release() = Unit
        }
        val recorder = Mp4Recorder(
            muxer,
            1280,
            720,
            onWriteFailure = {
                notifications.incrementAndGet()
                failureLatch.countDown()
            },
        ).apply {
            setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        recorder.video(0 until 10)
        assertTrue(failureLatch.await(3, TimeUnit.SECONDS))
        assertTrue(recorder.stop())
        assertEquals(1, notifications.get())
        assertTrue(recorder.failed)
    }

    @Test
    fun opusAudioConfigFallsBackToVideoOnly() {
        val muxer = FakeMuxer()
        val recorder = Mp4Recorder(muxer, 1280, 720).apply {
            setAudioConfig(MpegTsAudioConfig.opus(48000, 2), 48000)
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        recorder.video(0 until 5)
        assertTrue(recorder.stop())
        assertEquals(5, recorder.videoFrames)
        assertFalse(muxer.audioTrackAdded)
    }

    @Test
    fun videoOnlyWithNoAudioAndAudioOnlyWithNoVideoBothWorkThroughStop() {
        // Video-only (e.g. SharedAudio.add returned null)
        val videoMuxer = FakeMuxer()
        val videoOnly = Mp4Recorder(videoMuxer, 1280, 720).apply {
            setNoAudio()
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        videoOnly.video(0 until 15) // short 0.5s recording
        assertTrue(videoOnly.stop())
        assertEquals(15, videoOnly.videoFrames)
        assertEquals(0, videoOnly.audioFrames)
        assertTrue(videoMuxer.videoTrackAdded)
        assertFalse(videoMuxer.audioTrackAdded)

        // Audio-only (no video track)
        val audioMuxer = FakeMuxer()
        val audioOnly = Mp4Recorder(audioMuxer, 1280, 720).apply {
            setNoVideo()
            setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        }
        for (i in 0 until 20) {
            audioOnly.writeAudio(ByteArray(128), MediaTime(i * 21_333L, 1_000_000))
        }
        assertTrue(audioOnly.stop())
        assertEquals(0, audioOnly.videoFrames)
        assertEquals(20, audioOnly.audioFrames)
        assertFalse(audioMuxer.videoTrackAdded)
        assertTrue(audioMuxer.audioTrackAdded)
    }

    @Test
    fun slowStorage5sInWriteAndSyncNeverBlocksAudioFanOutOrVideoCallbacks() {
        val writeBlock = CountDownLatch(1)
        val syncBlock = CountDownLatch(1)
        val enteredWrite = CountDownLatch(1)
        val enteredStop = CountDownLatch(1)

        val blockingMuxer = object : Mp4Muxer {
            override var hasPlayableOutput: Boolean = false
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                enteredWrite.countDown()
                // Simulate 5-second storage write stall (released early once callback latency is proved).
                writeBlock.await(5, TimeUnit.SECONDS)
                hasPlayableOutput = true
            }
            override fun stop() {
                enteredStop.countDown()
                // Simulate 5-second storage fsync stall.
                syncBlock.await(5, TimeUnit.SECONDS)
            }
            override fun release() = Unit
        }

        val recorder = Mp4Recorder(blockingMuxer, 1280, 720, stopTimeoutMs = 10_000L)
        val streamAudioCount = AtomicInteger(0)
        val maxStreamAudioGapMs = AtomicLong(0L)
        val streamSink = object : MediaSink {
            override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit
            override fun setVideoConfig(config: MpegTsVideoConfig) = Unit
            override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) =
                Unit
            override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) {
                streamAudioCount.incrementAndGet()
            }
        }
        val fanOut = FanOutSink()
        fanOut.add(streamSink)
        fanOut.add(recorder)

        fanOut.setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        recorder.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))

        // Send IDR #0 to trigger writer entering the 5-second blocked writeSample().
        recorder.writeVideo(ByteArray(1024), MediaTime(0L, 1_000_000), null, true)
        assertTrue(enteredWrite.await(2, TimeUnit.SECONDS), "Writer should enter blocked writeSample")

        // While storage is blocked for 5 s, deliver 30 video frames and 40 shared audio frames:
        // every single callback MUST complete in < 50 ms and streamSink MUST receive every frame!
        var maxVideoCallbackMs = 0L
        var maxAudioCallbackMs = 0L
        for (i in 1..30) {
            val vStart = System.nanoTime()
            recorder.writeVideo(ByteArray(1024), MediaTime(i * 33_333L, 1_000_000), null, false)
            val vMs = (System.nanoTime() - vStart) / 1_000_000L
            if (vMs > maxVideoCallbackMs) maxVideoCallbackMs = vMs

            val aStart = System.nanoTime()
            fanOut.writeAudio(ByteArray(256), MediaTime(i * 21_333L, 1_000_000))
            val aMs = (System.nanoTime() - aStart) / 1_000_000L
            if (aMs > maxAudioCallbackMs) maxAudioCallbackMs = aMs
            if (aMs > maxStreamAudioGapMs.get()) maxStreamAudioGapMs.set(aMs)
        }
        assertTrue(maxVideoCallbackMs < 50L, "Video callback blocked for $maxVideoCallbackMs ms (>= 50 ms)")
        assertTrue(maxAudioCallbackMs < 50L, "Shared audio fan-out blocked for $maxAudioCallbackMs ms (>= 50 ms)")
        assertEquals(30, streamAudioCount.get(), "Stream sink missed audio frames during storage stall")

        // Release write stall so writer enters stop() sync stall; ensure audio fan-out still stays < 50 ms.
        writeBlock.countDown()
        val stopThread = Thread { recorder.stop() }.apply { start() }
        assertTrue(enteredStop.await(2, TimeUnit.SECONDS))
        val aDuringSyncStart = System.nanoTime()
        fanOut.writeAudio(ByteArray(256), MediaTime(1_000_000L, 1_000_000))
        val aDuringSyncMs = (System.nanoTime() - aDuringSyncStart) / 1_000_000L
        assertTrue(aDuringSyncMs < 50L, "Audio fan-out blocked during fsync ($aDuringSyncMs ms)")
        assertEquals(31, streamAudioCount.get())

        syncBlock.countDown()
        stopThread.join(2000)
        assertFalse(stopThread.isAlive)
    }

    @Test
    fun storageThatNeverReturnsAllowsBoundedStopAndClosesLaterWithoutTouchingBuffers() {
        val unblockForever = CountDownLatch(1)
        val enteredWrite = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val written = AtomicReference<ByteArray>()

        val hungMuxer = object : Mp4Muxer {
            override val hasPlayableOutput: Boolean = false
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                enteredWrite.countDown()
                unblockForever.await()
                written.set(data)
            }
            override fun stop() = Unit
            override fun release() {
                released.set(true)
            }
        }
        val recorder = Mp4Recorder(
            muxer = hungMuxer,
            width = 1280,
            height = 720,
            onClose = { closed.countDown() },
            stopTimeoutMs = 150L,
        ).apply {
            setNoAudio()
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }

        val callerBuf = byteArrayOf(1, 2, 3, 4)
        recorder.writeVideo(callerBuf, MediaTime(0L, 1_000_000), null, true)
        assertTrue(enteredWrite.await(2, TimeUnit.SECONDS))
        // Mutating caller's buffer after writeVideo must never affect the copied packet.
        callerBuf.fill(0)

        val stopStart = System.nanoTime()
        val playable = recorder.stop()
        val stopElapsedMs = (System.nanoTime() - stopStart) / 1_000_000L
        assertFalse(playable)
        assertTrue(recorder.stopTimedOut, "stop() must record timeout")
        assertFalse(recorder.failed, "Everything may still reach the file")
        assertTrue(stopElapsedMs in 100L..1500L, "stop() took $stopElapsedMs ms (expected ~150 ms bounded wait)")
        // Descriptor must NOT be closed underneath the still-blocked writer thread.
        assertEquals(1L, closed.count)
        assertFalse(released.get())

        // If storage eventually unblocks later, writer thread finishes and closes cleanly on its own.
        unblockForever.countDown()
        assertTrue(closed.await(2, TimeUnit.SECONDS), "Writer must close descriptor after unblocking")
        assertTrue(released.get())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), written.get(), "The queue must hold a copy of the packet")
    }

    /** Blocks every write from [blockFrom] (counting from 1) on until [unblock]; keeps the bytes it gets. */
    private class HangingMuxer(private val blockFrom: Int = 1) : Mp4Muxer {
        val hung = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val written = Collections.synchronizedList(ArrayList<ByteArray>())

        @Volatile
        override var hasPlayableOutput = false

        override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
        override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
        override fun start() = Unit
        override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
            if (written.size + 1 >= blockFrom) {
                hung.countDown()
                unblock.await()
            }
            written.add(data)
            hasPlayableOutput = true
        }
        override fun stop() = Unit
        override fun release() = Unit
    }

    private fun recorderOn(muxer: Mp4Muxer, onWriteFailure: () -> Unit = {}, maxQueueDurationUs: Long = 8_000_000L) = Mp4Recorder(
        muxer,
        1280,
        720,
        onWriteFailure = onWriteFailure,
        maxQueueDurationUs = maxQueueDurationUs,
        stopTimeoutMs = 150L,
    ).apply {
        setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
    }

    @Test
    fun packetsWaitingInTheQueueAreCopies() {
        val muxer = HangingMuxer()
        val recorder = recorderOn(muxer)
        // Encoders and the microphone reuse their buffer for the next packet.
        val buffer = ByteArray(4)
        for (i in 0 until 6) {
            buffer.fill((i + 1).toByte())
            if (i % 2 == 0) {
                recorder.writeVideo(buffer, MediaTime(i * 20_000L, 1_000_000), null, i == 0)
            } else {
                recorder.writeAudio(buffer, MediaTime(i * 20_000L, 1_000_000))
            }
        }
        buffer.fill(99)
        assertTrue(muxer.hung.await(2, TimeUnit.SECONDS))
        muxer.unblock.countDown()
        assertTrue(recorder.stop())
        assertEquals((1..6).toList(), muxer.written.map { it.distinct().single().toInt() })
    }

    @Test
    fun soundHeldForTheFirstPictureIsACopy() {
        val muxer = HangingMuxer(blockFrom = Int.MAX_VALUE)
        val recorder = recorderOn(muxer)
        val buffer = ByteArray(4)
        for (i in 1..3) {
            buffer.fill(i.toByte())
            recorder.writeAudio(buffer, MediaTime(i * 20_000L, 1_000_000))
        }
        buffer.fill(99)
        // The first picture comes out of its encoder late, with an earlier time than the sound.
        recorder.writeVideo(buffer, MediaTime(10_000, 1_000_000), null, true)
        assertTrue(recorder.stop())
        assertEquals(setOf(1, 2, 3, 99), muxer.written.map { it.distinct().single().toInt() }.toSet())
    }

    @Test
    fun storageHangingAfterFootageIsWrittenIsNotFinishedUntilTheWriterClosesTheFile() {
        val muxer = HangingMuxer(blockFrom = 4)
        val recorder = recorderOn(muxer)
        recorder.video(0 until 10)
        assertTrue(muxer.hung.await(2, TimeUnit.SECONDS))
        assertTrue(recorder.hasPlayableOutput)

        assertFalse(recorder.stop(), "The writer still owns the file")
        assertTrue(recorder.stopTimedOut)
        assertFalse(recorder.closedPlayable)
        val closed = CountDownLatch(1)
        recorder.whenClosed { closed.countDown() }
        assertFalse(closed.await(200, TimeUnit.MILLISECONDS))

        muxer.unblock.countDown()
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertTrue(recorder.closedPlayable)
        assertFalse(recorder.failed)
        assertEquals(10, muxer.written.size)
        // Asking after the file is closed answers at once.
        var late = false
        recorder.whenClosed { late = true }
        assertTrue(late)
    }

    @Test
    fun queueOverflowOnDurationAloneStopsOnlyRecordingAndNotifiesOnce() {
        val notifications = AtomicInteger(0)
        val muxer = HangingMuxer(blockFrom = 2)
        val recorder = recorderOn(muxer, onWriteFailure = { notifications.incrementAndGet() }, maxQueueDurationUs = 1_000_000L)
        recorder.video(0..1)
        assertTrue(muxer.hung.await(2, TimeUnit.SECONDS))
        // A few bytes a second never reach the limit in bytes.
        recorder.video(2..32)
        assertEquals(0, notifications.get())
        recorder.video(33..40)
        assertEquals(1, notifications.get())
        assertTrue(recorder.failed)
        muxer.unblock.countDown()
        assertTrue(recorder.stop(), "What was written before stays playable")
    }

    private fun Mp4Recorder.sound(frames: IntRange, bytes: Int = 853) {
        for (frame in frames) {
            writeAudio(ByteArray(bytes), MediaTime(frame * 1024L, 48000))
        }
    }

    /** Video that never becomes a picture: no configuration at all, or no keyframe after it. */
    private fun soundOnlyAfterEightSeconds(configured: Boolean) {
        val muxer = FakeMuxer()
        val missing = AtomicInteger(0)
        val failures = AtomicInteger(0)
        val recorder = Mp4Recorder(
            muxer,
            1280,
            720,
            onVideoMissing = { missing.incrementAndGet() },
            onWriteFailure = { failures.incrementAndGet() },
        )
        recorder.setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        if (configured) {
            recorder.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
            recorder.writeVideo(ByteArray(10), MediaTime(0L, 30), null, false)
        }
        // 853 bytes a frame are 320 kbit/s, the highest bitrate the settings allow.
        recorder.sound(0 until 375)
        assertEquals(0, missing.get(), "Not before 8 s")
        recorder.sound(375 until 470)
        assertEquals(1, missing.get())

        // Late video: the file has no track for it.
        recorder.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        recorder.writeVideo(ByteArray(10), MediaTime(301L, 30), null, true)
        recorder.sound(470 until 500)

        assertTrue(recorder.stop())
        assertEquals(0, failures.get(), "The held seconds are no sign of slow storage")
        assertEquals(500, recorder.audioFrames)
        assertEquals(0, recorder.videoFrames)
        assertFalse(muxer.videoTrackAdded)
        assertEquals((0 until 500).map { MediaTime(it * 1024L, 48000).seconds }, muxer.writtenSamples.map { it.second / 1e6 }, 1e-6)
        assertEquals(1, missing.get())
    }

    private fun assertEquals(expected: List<Double>, actual: List<Double>, tolerance: Double) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, tolerance) }
    }

    @Test
    fun recordingGoesOnWithSoundOnlyWithoutAVideoConfiguration() = soundOnlyAfterEightSeconds(configured = false)

    @Test
    fun recordingGoesOnWithSoundOnlyWithoutAKeyFrame() = soundOnlyAfterEightSeconds(configured = true)

    @Test
    fun queueOverflowOnBytesStopsOnlyRecordingAndNotifiesOnce() {
        val unblock = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val notifications = AtomicInteger(0)
        val muxer = object : Mp4Muxer {
            override var hasPlayableOutput: Boolean = false
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                hasPlayableOutput = true
                entered.countDown()
                unblock.await(3, TimeUnit.SECONDS)
            }
            override fun stop() = Unit
            override fun release() = Unit
        }
        val recorder = Mp4Recorder(
            muxer = muxer,
            width = 1280,
            height = 720,
            onWriteFailure = { notifications.incrementAndGet() },
            maxQueueBytes = 4096L,
            maxQueueDurationUs = 1_000_000L,
        ).apply {
            setNoAudio()
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        recorder.writeVideo(ByteArray(1024), MediaTime(0L, 1_000_000), null, true)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        // Exceed the 4096-byte queue limit while writer is busy.
        for (i in 1..10) {
            recorder.writeVideo(ByteArray(1024), MediaTime(i * 33_333L, 1_000_000), null, false)
        }
        assertEquals(1, notifications.get(), "Overflow must notify onWriteFailure exactly once")
        assertTrue(recorder.failed)
        unblock.countDown()
        assertTrue(recorder.stop(), "Earlier flushed output must remain playable after queue overflow")
    }

    @Test
    fun preRollAudioBufferEliminatesSilentLeadDuringVideoEncoderStartupDelay() {
        val muxer = FakeMuxer()
        val recorder = Mp4Recorder(muxer, 1280, 720, reorderedVideo = true)
        // Audio starts immediately at t=0.0 s while video encoder hasn't even sent setVideoConfig yet (2 s B-frame latency).
        recorder.setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
        for (i in 0 until 100) {
            val ptsUs = i * 21_333L // 0.000 s .. 2.112 s
            recorder.writeAudio(ByteArray(64), MediaTime(ptsUs, 1_000_000))
        }
        // Now at wall time ~2.1 s, video encoder emits CSD and IDR #0 whose PTS is 0.300 s!
        recorder.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        recorder.writeVideo(ByteArray(100), MediaTime(300_000L, 1_000_000), null, true)
        recorder.writeVideo(ByteArray(100), MediaTime(333_333L, 1_000_000), null, false)
        // Followed by live audio at 2.133 s.
        recorder.writeAudio(ByteArray(64), MediaTime(2_133_300L, 1_000_000))

        assertTrue(recorder.stop())
        val audioPts = muxer.writtenSamples.filter { it.first == 1 }.map { it.second }
        assertTrue(audioPts.isNotEmpty(), "Expected drained pre-roll audio")
        val firstAudioUs = audioPts.first()
        // First audio frame must be right at/after IDR #0 (300_000 us), within 1 AAC frame (21_333 us), not 2.1 s late.
        assertTrue(
            firstAudioUs in 300_000L..325_000L,
            "Expected audio to start immediately with video IDR at 300ms, got ${firstAudioUs / 1000.0} ms",
        )
        // Verify strictly monotonic audio timestamps from 0.3 s through 2.13 s with no gap.
        for (i in 1 until audioPts.size) {
            assertTrue(audioPts[i] > audioPts[i - 1], "Audio PTS must stay strictly monotonic")
        }
        assertTrue(audioPts.size >= 85, "Expected all pre-roll frames >= 0.3 s preserved, got ${audioPts.size}")
    }

    @Test
    fun largeUptimeTimestampsDoNotOverflowMicroseconds() {
        val seenPts = ArrayList<Long>()
        val muxer = object : Mp4Muxer {
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                seenPts.add(presentationUs)
            }
            override fun stop() = Unit
            override fun release() = Unit
        }
        val recorder = Mp4Recorder(muxer, 1280, 720).apply {
            setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        val baseUs = 11_000_000_000_000L // > 127 days uptime
        recorder.writeVideo(ByteArray(10), MediaTime(baseUs, 1_000_000), null, true)
        recorder.writeVideo(ByteArray(10), MediaTime(baseUs + 33_333L, 1_000_000), null, false)
        assertTrue(recorder.stop())
        assertEquals(listOf(baseUs, baseUs + 33_333L), seenPts)
    }

    @Test
    fun requestsKeyFrameWhenGopExceedsTwoSeconds() {
        var requests = 0
        val muxer = FakeMuxer()
        val recorder = Mp4Recorder(muxer, 1280, 720, onRequestKeyFrame = { requests++ }).apply {
            setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        // Keyframe at t=0, then low-fps non-sync frames up to 2.2s.
        recorder.writeVideo(ByteArray(10), MediaTime(0L, 1_000_000), null, true)
        recorder.writeVideo(ByteArray(10), MediaTime(1_000_000L, 1_000_000), null, false)
        recorder.writeVideo(ByteArray(10), MediaTime(2_000_000L, 1_000_000), null, false)
        assertEquals(0, requests)
        recorder.writeVideo(ByteArray(10), MediaTime(2_100_000L, 1_000_000), null, false)
        assertEquals(1, requests)
        // Throttled within 500ms cooldown.
        recorder.writeVideo(ByteArray(10), MediaTime(2_200_000L, 1_000_000), null, false)
        assertEquals(1, requests)
        assertTrue(recorder.stop())
    }
}
