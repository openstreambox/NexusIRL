package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.nal.lengthPrefixedToAnnexB
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.AacTestEncoder
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestVideoCodec
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.TestEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verifies fragmented MP4 recordings written through [Mp4Recorder] play and seek cleanly with
 * Android's own [MediaExtractor] and [MediaPlayer] after a normal stop and after a simulated crash.
 */
@RunWith(AndroidJUnit4::class)
class FragmentedMp4PlaybackTest {
    private val cacheDir: File
        get() = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    private fun recordToFile(file: File, codec: IngestVideoCodec, seconds: Int, callStop: Boolean): Int {
        val frames = seconds * 30
        val video = TestEncoder.encode(codec, width = 640, height = 360, frames = frames, startMicros = 1_000_000L)
        val audio = AacTestEncoder.encode(sampleRate = 48_000, channels = 2, seconds = seconds.toDouble(), startNanos = 1_000_000_000L)
        val videoConfig = when (codec) {
            IngestVideoCodec.H264 -> MpegTsVideoConfig.Avc.fromAvcC(video.config)
            IngestVideoCodec.H265 -> MpegTsVideoConfig.Hevc.fromHvcC(video.config)
        }
        val audioConfig = checkNotNull(MpegTsAudioConfig.decode(audio.audioSpecificConfig)) { "Invalid AudioSpecificConfig" }

        val pfd = ParcelFileDescriptor.open(
            file,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE,
        )
        try {
            val recorder = Mp4Recorder(pfd.fileDescriptor, width = 640, height = 360)
            recorder.setVideoConfig(videoConfig)
            recorder.setAudioConfig(audioConfig, 48_000)

            var vi = 0
            var ai = 0
            while (vi < video.units.size || ai < audio.frames.size) {
                val vUs = if (vi < video.units.size) video.units[vi].ptsNanos / 1000L else Long.MAX_VALUE
                val aUs = if (ai < audio.frames.size) audio.frames[ai].second / 1000L else Long.MAX_VALUE
                if (ai < audio.frames.size && aUs <= vUs) {
                    val (frame, ptsNs) = audio.frames[ai++]
                    recorder.writeAudio(frame, MediaTime(ptsNs / 1000L, 1_000_000))
                } else {
                    val unit = video.units[vi++]
                    val annexB = checkNotNull(lengthPrefixedToAnnexB(unit.data))
                    recorder.writeVideo(annexB, MediaTime(unit.ptsNanos / 1000L, 1_000_000), null, unit.isKeyFrame)
                }
            }
            if (callStop) {
                assertTrue("Normal stop should report playable", recorder.stop())
            }
            return recorder.videoFrames.toInt()
        } finally {
            pfd.close()
        }
    }

    @Test
    fun normalStopPlaysAndSeeksWithMediaExtractorAndMediaPlayer() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264) && AacTestEncoder.has())
        val file = File(cacheDir, "fmp4_normal_avc.mp4")
        try {
            val recordedVideoFrames = recordToFile(file, IngestVideoCodec.H264, seconds = 6, callStop = true)
            assertTrue("Expected >=170 video frames, got $recordedVideoFrames", recordedVideoFrames >= 170)

            // 1. Verify MediaExtractor tracks, duration, full sample read, and seeking.
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                assertEquals(2, extractor.trackCount)
                var videoTrack = -1
                var audioTrack = -1
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                        videoTrack = i
                        assertEquals(640, format.getInteger(MediaFormat.KEY_WIDTH))
                        assertEquals(360, format.getInteger(MediaFormat.KEY_HEIGHT))
                        val durUs = format.getLong(MediaFormat.KEY_DURATION)
                        assertTrue("Expected video duration ~6s, got $durUs us", durUs in 5_500_000L..6_500_000L)
                    } else if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                        audioTrack = i
                        assertEquals(48_000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE))
                        assertEquals(2, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    }
                }
                assertTrue("Video track missing", videoTrack >= 0)
                assertTrue("Audio track missing", audioTrack >= 0)

                extractor.selectTrack(videoTrack)
                val buf = ByteBuffer.allocate(256 * 1024)
                var extractedVideo = 0
                while (extractor.readSampleData(buf, 0) >= 0) {
                    extractedVideo++
                    extractor.advance()
                }
                assertEquals(recordedVideoFrames, extractedVideo)

                // Seek forward and backward across fragment boundaries (2s fragments).
                for (targetUs in listOf(4_000_000L, 2_000_000L, 3_500_000L, 0L)) {
                    extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val landedUs = extractor.sampleTime
                    assertTrue(
                        "Seek to $targetUs us landed at invalid timestamp $landedUs us",
                        landedUs in 0L..(targetUs + 500_000L),
                    )
                    if (targetUs >= 2_000_000L) {
                        assertTrue(
                            "Seek to $targetUs us stayed too far back at $landedUs us",
                            landedUs >= targetUs - 2_200_000L,
                        )
                    }
                    assertTrue("Expected readable sample after seek to $targetUs us", extractor.readSampleData(buf, 0) > 0)
                }
            } finally {
                extractor.release()
            }

            // 2. Verify Android MediaPlayer prepares, reports duration/dimensions, plays, and seeks.
            val player = MediaPlayer()
            val errorOccurred = AtomicBoolean(false)
            try {
                player.setOnErrorListener { _, _, _ ->
                    errorOccurred.set(true)
                    true
                }
                player.setDataSource(file.path)
                player.prepare()
                assertEquals(640, player.videoWidth)
                assertEquals(360, player.videoHeight)
                assertTrue("Expected MediaPlayer duration ~6000 ms, got ${player.duration}", player.duration in 5500..6500)

                fun seekAndWait(ms: Int) {
                    val latch = CountDownLatch(1)
                    player.setOnSeekCompleteListener { latch.countDown() }
                    player.seekTo(ms.toLong(), MediaPlayer.SEEK_PREVIOUS_SYNC)
                    assertTrue("MediaPlayer seek to $ms ms timed out", latch.await(5, TimeUnit.SECONDS))
                }

                seekAndWait(4000)
                assertTrue("Expected position >= 2000 ms after seek(4000), got ${player.currentPosition}", player.currentPosition >= 2000)
                seekAndWait(2000)
                assertTrue(
                    "Expected position in 1000..3000 ms after seek(2000), got ${player.currentPosition}",
                    player.currentPosition in 1000..3000,
                )
                player.start()
                Thread.sleep(300)
                assertFalse("MediaPlayer reported playback error", errorOccurred.get())
                player.stop()
            } finally {
                player.release()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun crashWithoutStopStillPlaysInMediaExtractor() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264) && AacTestEncoder.has())
        val file = File(cacheDir, "fmp4_crash_avc.mp4")
        try {
            recordToFile(file, IngestVideoCodec.H264, seconds = 6, callStop = false)
            assertTrue("Expected flushed fragments on disk before stop", file.length() > 10_000L)

            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                assertEquals(2, extractor.trackCount)
                var videoTrack = -1
                for (i in 0 until extractor.trackCount) {
                    if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC) {
                        videoTrack = i
                    }
                }
                assertTrue(videoTrack >= 0)
                extractor.selectTrack(videoTrack)
                val buf = ByteBuffer.allocate(256 * 1024)
                var count = 0
                var lastUs = 0L
                while (extractor.readSampleData(buf, 0) >= 0) {
                    lastUs = extractor.sampleTime
                    count++
                    extractor.advance()
                }
                // Over 6 s with ~2 s fragments, at least 4 s (~120 frames) must already be on disk.
                assertTrue("Expected >=110 recovered video frames without stop, got $count", count >= 110)
                assertTrue("Expected >=3.5s recovered duration without stop, got $lastUs us", lastUs >= 3_500_000L)
            } finally {
                extractor.release()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun hevcNormalStopPlaysWithMediaExtractor() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H265) && AacTestEncoder.has())
        val file = File(cacheDir, "fmp4_normal_hevc.mp4")
        try {
            val recorded = recordToFile(file, IngestVideoCodec.H265, seconds = 4, callStop = true)
            assertTrue(recorded >= 110)
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                assertEquals(2, extractor.trackCount)
                var videoTrack = -1
                for (i in 0 until extractor.trackCount) {
                    if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                        videoTrack = i
                    }
                }
                assertTrue("HEVC track missing", videoTrack >= 0)
                extractor.selectTrack(videoTrack)
                val buf = ByteBuffer.allocate(256 * 1024)
                var count = 0
                while (extractor.readSampleData(buf, 0) >= 0) {
                    count++
                    extractor.advance()
                }
                assertEquals(recorded, count)
            } finally {
                extractor.release()
            }
        } finally {
            file.delete()
        }
    }
}
