package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import kotlin.test.Test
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

        override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1

        override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0

        override fun start() {
            started = true
        }

        override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
            writes++
            if (writes >= failFromWrite) {
                throw IllegalStateException("writer stopped")
            }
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
        // The writer stops at the first failure; frames after it are not attempted.
        assertEquals(4, muxer.writes)
        assertEquals(3, recorder.videoFrames)
        // Finalising still worked, so the first three frames play; the failure is reported.
        assertTrue(recorder.stop())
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
        var notifications = 0
        val muxer = object : Mp4Muxer {
            var writes = 0
            override val hasPlayableOutput: Boolean get() = writes >= 2
            override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) = 1
            override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) = 0
            override fun start() = Unit
            override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
                writes++
                if (writes >= 3) throw java.io.IOException("No space left on device")
            }
            override fun stop() = throw java.io.IOException("No space left on device")
            override fun release() = Unit
        }
        val recorder = Mp4Recorder(muxer, 1280, 720, onWriteFailure = { notifications++ }).apply {
            setAudioConfig(MpegTsAudioConfig.aacLc(48000, 2), 48000)
            setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        }
        recorder.video(0 until 10)
        assertEquals(1, notifications)
        assertTrue(recorder.failed)
        // Even though stop() also failed with ENOSPC, earlier flushed fragments remain playable.
        assertTrue(recorder.stop())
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
