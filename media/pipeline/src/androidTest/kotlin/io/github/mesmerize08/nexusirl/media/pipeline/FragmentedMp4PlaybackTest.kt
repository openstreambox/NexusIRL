package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentedMp4TailRepair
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Verifies fragmented MP4 recordings written through [Mp4Recorder] play and seek cleanly with
 * Android's own [MediaExtractor] and [MediaPlayer] after a normal stop and after a simulated crash.
 */
@RunWith(AndroidJUnit4::class)
class FragmentedMp4PlaybackTest {
    private val cacheDir: File
        get() = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    private fun recordToFile(file: File, codec: IngestVideoCodec, seconds: Int, callStop: Boolean, keyFrameSeconds: Int = 1): Int {
        val frames = seconds * 30
        val video = TestEncoder.encode(
            codec,
            width = 640,
            height = 360,
            frames = frames,
            startMicros = 1_000_000L,
            keyFrameSeconds = keyFrameSeconds,
        )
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
            } else {
                // Wait for the async writer thread to finish flushing queued fragments before simulating hard kill.
                val deadline = System.nanoTime() + 10_000_000_000L
                while (recorder.videoFrames < video.units.size && System.nanoTime() < deadline) {
                    Thread.sleep(20)
                }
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

                // Seek forward and backward across fragment boundaries.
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
                // Over 6 s with ~1 s fragments, at least 4 s (~120 frames) must already be on disk.
                assertTrue("Expected >=110 recovered video frames without stop, got $count", count >= 110)
                assertTrue("Expected >=3.5s recovered duration without stop, got $lastUs us", lastUs >= 3_500_000L)
            } finally {
                extractor.release()
            }
        } finally {
            file.delete()
        }
    }

    /**
     * Times of the pictures [MediaExtractor] gives from its current position to the end, each with
     * whether it is a keyframe. That is read from the picture itself: the extractor's sync flag is
     * set on the first picture of every fragment, whatever the file says.
     */
    private fun MediaExtractor.remainingPictures(): List<Pair<Long, Boolean>> {
        val buffer = ByteBuffer.allocate(256 * 1024)
        val pictures = ArrayList<Pair<Long, Boolean>>()
        while (readSampleData(buffer, 0) >= 0) {
            val isIdr = (3 until buffer.limit()).any {
                buffer[it - 3] == 0.toByte() &&
                    buffer[it - 2] == 0.toByte() &&
                    buffer[it - 1] == 1.toByte() &&
                    buffer[it].toInt() and 0x1F == 5
            }
            pictures += sampleTime to isIdr
            advance()
        }
        return pictures
    }

    /** Reads the whole video track; with [seek], also from keyframes all over the file. */
    private fun assertAllPicturesFound(file: File, label: String, expected: Int?, seek: Boolean) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            assertEquals("$label: tracks", 2, extractor.trackCount)
            val video = (0 until 2).single {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
            }
            extractor.selectTrack(video)
            val all = extractor.remainingPictures()
            if (expected != null) assertEquals("$label: pictures", expected, all.size)
            if (!seek) return
            val keyFrames = all.filter { it.second }.map { it.first }
            assertTrue(
                "$label: keyframes must be further apart than fragments: $keyFrames",
                keyFrames.size > 1 && keyFrames.zipWithNext().all { (a, b) -> b - a > 2_000_000L },
            )
            val lengthUs = all.last().first - all.first().first
            assertTrue("$label: length $lengthUs", lengthUs > 7_000_000L)
            for (targetUs in listOf(lengthUs, 1_500_000L, 6_100_000L, 4_900_000L, 3_100_000L, 0L, 7_000_000L)) {
                val targetInFile = all.first().first + targetUs
                extractor.seekTo(targetInFile, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val keyFrame = keyFrames.last { it <= targetInFile }
                val wanted = all.filter { it.first >= keyFrame }
                assertEquals("$label: pictures after seeking to $targetUs", wanted, extractor.remainingPictures())
            }
        } finally {
            extractor.release()
        }
    }

    private fun repair(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
            for (patch in FragmentedMp4TailRepair.computeDurationPatches(channel)) {
                channel.position(patch.offset)
                val bytes = ByteBuffer.wrap(patch.bytes)
                while (bytes.hasRemaining()) channel.write(bytes)
            }
        }
    }

    @Test
    fun fragmentsBetweenDistantKeyFramesSeekInMediaExtractorAfterStopAndRepair() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264) && AacTestEncoder.has())
        val file = File(cacheDir, "fmp4_long_gop.mp4")
        try {
            val recorded = recordToFile(file, IngestVideoCodec.H264, seconds = 9, callStop = true, keyFrameSeconds = 3)
            assertAllPicturesFound(file, "stopped", recorded, seek = true)

            recordToFile(file, IngestVideoCodec.H264, seconds = 9, callStop = false, keyFrameSeconds = 3)
            assertAllPicturesFound(file, "killed", expected = null, seek = false)
            repair(file)
            assertAllPicturesFound(file, "repaired", expected = null, seek = true)
        } finally {
            file.delete()
        }
    }

    @Test
    fun indexSwitchCutAtAnyByteHidesNothingFromMediaExtractor() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264) && AacTestEncoder.has())
        val file = File(cacheDir, "fmp4_index_switch.mp4")
        try {
            val recorded = recordToFile(file, IngestVideoCodec.H264, seconds = 9, callStop = true, keyFrameSeconds = 3)
            val stopped = file.readBytes()
            val typeAt = String(stopped, Charsets.ISO_8859_1).indexOf("sidx")
            assertTrue("Expected an index", typeAt > 0)
            for (written in 0..4) {
                val cut = stopped.copyOf()
                ("sidx".take(written) + "free".drop(written)).toByteArray().copyInto(cut, typeAt)
                file.writeBytes(cut)
                assertAllPicturesFound(file, "$written bytes switched", recorded, seek = written == 4)
                repair(file)
                assertAllPicturesFound(file, "$written bytes switched, repaired", recorded, seek = true)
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

    @Test
    fun videoOnlyWithoutAudioPlaysInMediaExtractor() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264))
        val file = File(cacheDir, "fmp4_video_only.mp4")
        try {
            val video = TestEncoder.encode(IngestVideoCodec.H264, width = 640, height = 360, frames = 20, startMicros = 1_000_000L)
            val videoConfig = MpegTsVideoConfig.Avc.fromAvcC(video.config)
            val pfd = ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE,
            )
            try {
                val recorder = Mp4Recorder(pfd.fileDescriptor, width = 640, height = 360)
                recorder.setNoAudio()
                recorder.setVideoConfig(videoConfig)
                for (unit in video.units) {
                    val annexB = checkNotNull(lengthPrefixedToAnnexB(unit.data))
                    recorder.writeVideo(annexB, MediaTime(unit.ptsNanos / 1000L, 1_000_000), null, unit.isKeyFrame)
                }
                assertTrue("Short video-only stop must be playable", recorder.stop())
                assertEquals(video.units.size.toLong(), recorder.videoFrames)
            } finally {
                pfd.close()
            }

            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                assertEquals(1, extractor.trackCount)
                assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
                extractor.selectTrack(0)
                val buf = ByteBuffer.allocate(256 * 1024)
                var count = 0
                while (extractor.readSampleData(buf, 0) >= 0) {
                    count++
                    extractor.advance()
                }
                assertEquals(video.units.size, count)
            } finally {
                extractor.release()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun avLipSyncMarkersAlignOnAndroidForNormalAndRecovered() {
        assumeTrue(TestEncoder.has(IngestVideoCodec.H264) && AacTestEncoder.has())
        val seconds = 6
        val fps = 30
        val totalVideoFrames = seconds * fps
        val startUs = 1_000_000L

        // Flash + 1 kHz beep at exact same timestamps: t=0.50 s..0.60 s (start) and t=5.00 s..5.10 s (end).
        fun isMarkerSec(sec: Double): Boolean = (sec in 0.50..0.60) || (sec in 5.00..5.10)

        // 1. Encode real H.264 video with white flashes using device MediaCodec.
        val encInfo = checkNotNull(EncoderCapabilities.best(MediaFormat.MIMETYPE_VIDEO_AVC))
        val vEnc = MediaCodec.createByCodecName(encInfo.name)
        val vUnits = ArrayList<Triple<ByteArray, Long, Boolean>>()
        var vCsd: ByteArray? = null
        try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 320, 180).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            vEnc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            vEnc.start()
            val info = MediaCodec.BufferInfo()
            var q = 0
            var done = false
            val deadline = System.nanoTime() + 60_000_000_000L
            while (!done) {
                check(System.nanoTime() < deadline) { "Video marker encoder timed out" }
                if (q <= totalVideoFrames) {
                    val idx = vEnc.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val pts = startUs + q * 1_000_000L / fps
                        if (q == totalVideoFrames) {
                            vEnc.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            val sec = q.toDouble() / fps
                            val lumaVal = (if (isMarkerSec(sec)) 240 else 16).toByte()
                            val img = vEnc.getInputImage(idx)!!
                            for ((pIdx, plane) in img.planes.withIndex()) {
                                val sub = if (pIdx == 0) 1 else 2
                                val w = img.width / sub
                                val h = img.height / sub
                                val fillByte = if (pIdx == 0) lumaVal else 128.toByte()
                                val row = ByteArray(w) { fillByte }
                                val b = plane.buffer
                                for (y in 0 until h) {
                                    if (plane.pixelStride == 1) {
                                        b.position(y * plane.rowStride)
                                        b.put(row)
                                    } else {
                                        for (x in 0 until w) b.put(y * plane.rowStride + x * plane.pixelStride, fillByte)
                                    }
                                }
                            }
                            vEnc.queueInputBuffer(idx, 0, 320 * 180 * 3 / 2, pts, 0)
                        }
                        q++
                    }
                }
                val outIdx = vEnc.dequeueOutputBuffer(info, 5_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val baos = ByteArrayOutputStream()
                    for (k in listOf("csd-0", "csd-1")) {
                        val b = vEnc.outputFormat.getByteBuffer(k) ?: continue
                        baos.write(ByteArray(b.remaining()).also { b.get(it) })
                    }
                    vCsd = baos.toByteArray()
                } else if (outIdx >= 0) {
                    val b = vEnc.getOutputBuffer(outIdx)!!
                    b.position(info.offset)
                    val bytes = ByteArray(info.size).also { b.get(it) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        vCsd = vCsd ?: bytes
                    } else if (bytes.isNotEmpty()) {
                        vUnits.add(Triple(bytes, info.presentationTimeUs, (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0))
                    }
                    vEnc.releaseOutputBuffer(outIdx, false)
                    done = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                }
            }
        } finally {
            vEnc.stop()
            vEnc.release()
        }
        val csdBytes = checkNotNull(vCsd)
        val nals = io.github.mesmerize08.nexusirl.media.mux.nal.getNalUnits(csdBytes)
            .map { csdBytes.copyOfRange(it.dataOffset(), it.dataOffset() + it.dataLength) }
        val videoConfig = MpegTsVideoConfig.Avc(
            nals.first { it[0].toInt() and 0x1F == 7 },
            nals.first { it[0].toInt() and 0x1F == 8 },
        )

        // 2. Encode real AAC audio with 1 kHz tone bursts at exact same timestamps using device MediaCodec.
        val sampleRate = 48_000
        val channels = 2
        val aEnc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val aUnits = ArrayList<Pair<ByteArray, Long>>()
        var asc: ByteArray? = null
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * channels * 2 * 4)
            }
            aEnc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEnc.start()
            val totalSamples = seconds * sampleRate
            var written = 0
            var inputDone = false
            var done = false
            val info = MediaCodec.BufferInfo()
            val deadline = System.nanoTime() + 30_000_000_000L
            while (!done) {
                check(System.nanoTime() < deadline) { "Audio marker encoder timed out" }
                if (!inputDone) {
                    val idx = aEnc.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val pts = written * 1_000_000L / sampleRate
                        val count = minOf(1024, totalSamples - written)
                        if (count <= 0) {
                            aEnc.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val buf = aEnc.getInputBuffer(idx)!!.order(ByteOrder.nativeOrder())
                            buf.clear()
                            for (i in 0 until count) {
                                val sec = (written + i).toDouble() / sampleRate
                                val sample = if (isMarkerSec(sec)) {
                                    (sin(2.0 * PI * 1000.0 * sec) * 20_000.0).toInt().toShort()
                                } else {
                                    0.toShort()
                                }
                                repeat(channels) { buf.putShort(sample) }
                            }
                            aEnc.queueInputBuffer(idx, 0, count * channels * 2, pts, 0)
                            written += count
                        }
                    }
                }
                val outIdx = aEnc.dequeueOutputBuffer(info, 5_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val csd = aEnc.outputFormat.getByteBuffer("csd-0")
                    if (asc == null && csd != null) asc = ByteArray(csd.remaining()).also { csd.get(it) }
                } else if (outIdx >= 0) {
                    val b = aEnc.getOutputBuffer(outIdx)!!
                    b.position(info.offset)
                    val bytes = ByteArray(info.size).also { b.get(it) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        asc = asc ?: bytes
                    } else if (bytes.isNotEmpty()) {
                        aUnits.add(bytes to (startUs + info.presentationTimeUs))
                    }
                    aEnc.releaseOutputBuffer(outIdx, false)
                    done = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                }
            }
        } finally {
            aEnc.stop()
            aEnc.release()
        }
        val audioConfig = checkNotNull(MpegTsAudioConfig.decode(checkNotNull(asc)))

        fun recordMarkerFile(target: File, callStop: Boolean) {
            val pfd = ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE,
            )
            try {
                val recorder = Mp4Recorder(pfd.fileDescriptor, width = 320, height = 180)
                recorder.setVideoConfig(videoConfig)
                recorder.setAudioConfig(audioConfig, sampleRate)
                var vi = 0
                var ai = 0
                while (vi < vUnits.size || ai < aUnits.size) {
                    val vUs = if (vi < vUnits.size) vUnits[vi].second else Long.MAX_VALUE
                    val aUs = if (ai < aUnits.size) aUnits[ai].second else Long.MAX_VALUE
                    if (ai < aUnits.size && aUs <= vUs) {
                        val (frame, ptsUs) = aUnits[ai++]
                        recorder.writeAudio(frame, MediaTime(ptsUs, 1_000_000))
                    } else {
                        val (au, ptsUs, isKey) = vUnits[vi++]
                        recorder.writeVideo(au, MediaTime(ptsUs, 1_000_000), null, isKey)
                    }
                }
                if (callStop) {
                    assertTrue(recorder.stop())
                } else {
                    // Push one keyframe at t=6s so fragment covering 4..6s flushes, then leave without stop().
                    recorder.writeVideo(vUnits[0].first, MediaTime(startUs + 6_000_000L, 1_000_000), null, true)
                    recorder.writeVideo(vUnits[1].first, MediaTime(startUs + 6_033_333L, 1_000_000), null, false)
                    val deadline = System.nanoTime() + 10_000_000_000L
                    while (recorder.videoFrames < vUnits.size + 2 && System.nanoTime() < deadline) {
                        Thread.sleep(20)
                    }
                }
            } finally {
                pfd.close()
            }
        }

        fun measureAndroidMarkers(mp4: File): Pair<List<Long>, List<Long>> {
            val flashStartsUs = ArrayList<Long>()
            val beepStartsUs = ArrayList<Long>()
            // Decode video frames via MediaExtractor + MediaCodec and detect bright flash start PTS.
            val vExt = MediaExtractor()
            try {
                vExt.setDataSource(mp4.path)
                val vTrack = (0 until vExt.trackCount).first {
                    vExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC
                }
                val vFmt = vExt.getTrackFormat(vTrack)
                vExt.selectTrack(vTrack)
                val vDec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                try {
                    vDec.configure(vFmt, null, null, 0)
                    vDec.start()
                    val info = MediaCodec.BufferInfo()
                    var eos = false
                    var inFlash = false
                    var done = false
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (!done) {
                        check(System.nanoTime() < deadline) { "Video decode timed out" }
                        if (!eos) {
                            val idx = vDec.dequeueInputBuffer(5_000)
                            if (idx >= 0) {
                                val size = vExt.readSampleData(vDec.getInputBuffer(idx)!!, 0)
                                if (size < 0) {
                                    vDec.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    eos = true
                                } else {
                                    vDec.queueInputBuffer(idx, 0, size, vExt.sampleTime, 0)
                                    vExt.advance()
                                }
                            }
                        }
                        val outIdx = vDec.dequeueOutputBuffer(info, 5_000)
                        if (outIdx >= 0) {
                            val img = vDec.getOutputImage(outIdx)
                            if (img != null && info.size > 0) {
                                val yPlane = img.planes[0]
                                val yBuf = yPlane.buffer
                                val centerY = yBuf.get((img.height / 2) * yPlane.rowStride + (img.width / 2)).toInt() and 0xFF
                                if (centerY > 150 && !inFlash) {
                                    flashStartsUs.add(info.presentationTimeUs)
                                    inFlash = true
                                } else if (centerY < 60) {
                                    inFlash = false
                                }
                                img.close()
                            }
                            vDec.releaseOutputBuffer(outIdx, false)
                            done = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        }
                    }
                } finally {
                    vDec.stop()
                    vDec.release()
                }
            } finally {
                vExt.release()
            }

            // Decode audio via MediaExtractor + MediaCodec and detect 1 kHz beep start PTS.
            val aExt = MediaExtractor()
            try {
                aExt.setDataSource(mp4.path)
                val aTrack = (0 until aExt.trackCount).first {
                    aExt.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
                }
                val aFmt = aExt.getTrackFormat(aTrack)
                aExt.selectTrack(aTrack)
                val aDec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                try {
                    aDec.configure(aFmt, null, null, 0)
                    aDec.start()
                    val info = MediaCodec.BufferInfo()
                    var eos = false
                    var inBeep = false
                    var done = false
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (!done) {
                        check(System.nanoTime() < deadline) { "Audio decode timed out" }
                        if (!eos) {
                            val idx = aDec.dequeueInputBuffer(5_000)
                            if (idx >= 0) {
                                val size = aExt.readSampleData(aDec.getInputBuffer(idx)!!, 0)
                                if (size < 0) {
                                    aDec.queueInputBuffer(idx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    eos = true
                                } else {
                                    aDec.queueInputBuffer(idx, 0, size, aExt.sampleTime, 0)
                                    aExt.advance()
                                }
                            }
                        }
                        val outIdx = aDec.dequeueOutputBuffer(info, 5_000)
                        if (outIdx >= 0) {
                            if (info.size > 0) {
                                val b = aDec.getOutputBuffer(outIdx)!!.order(ByteOrder.nativeOrder())
                                b.position(info.offset)
                                val shorts = info.size / 2
                                var sumSq = 0.0
                                for (i in 0 until shorts) {
                                    val s = b.short.toDouble()
                                    sumSq += s * s
                                }
                                val rms = sqrt(sumSq / shorts.coerceAtLeast(1))
                                if (rms > 4000.0 && !inBeep) {
                                    beepStartsUs.add(info.presentationTimeUs)
                                    inBeep = true
                                } else if (rms < 800.0) {
                                    inBeep = false
                                }
                            }
                            aDec.releaseOutputBuffer(outIdx, false)
                            done = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        }
                    }
                } finally {
                    aDec.stop()
                    aDec.release()
                }
            } finally {
                aExt.release()
            }
            return flashStartsUs to beepStartsUs
        }

        val normalFile = File(cacheDir, "fmp4_sync_normal.mp4")
        val recoveredFile = File(cacheDir, "fmp4_sync_recovered.mp4")
        try {
            recordMarkerFile(normalFile, callStop = true)
            val (nVideo, nAudio) = measureAndroidMarkers(normalFile)
            assertEquals("Normal video markers: $nVideo", 2, nVideo.size)
            assertEquals("Normal audio markers: $nAudio", 2, nAudio.size)
            for (i in 0 until 2) {
                val deltaMs = abs(nAudio[i] - nVideo[i]) / 1000.0
                assertTrue("Normal marker #$i A/V offset too large: $deltaMs ms (v=${nVideo[i]}, a=${nAudio[i]})", deltaMs < 45.0)
            }

            recordMarkerFile(recoveredFile, callStop = false)
            FileChannel.open(recoveredFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
                FragmentedMp4TailRepair.trimTrailingIncompleteFragment(ch)
                for (patch in FragmentedMp4TailRepair.computeDurationPatches(ch)) {
                    ch.position(patch.offset)
                    val buf = ByteBuffer.wrap(patch.bytes)
                    while (buf.hasRemaining()) ch.write(buf)
                }
            }
            val (rVideo, rAudio) = measureAndroidMarkers(recoveredFile)
            assertEquals("Recovered video markers: $rVideo", 2, rVideo.size)
            assertEquals("Recovered audio markers: $rAudio", 2, rAudio.size)
            for (i in 0 until 2) {
                val deltaMs = abs(rAudio[i] - rVideo[i]) / 1000.0
                assertTrue("Recovered marker #$i A/V offset too large: $deltaMs ms (v=${rVideo[i]}, a=${rAudio[i]})", deltaMs < 45.0)
            }
            android.util.Log.i(
                "FragmentedMp4PlaybackTest",
                "A/V lip-sync markers: normal start=${(nAudio[0] - nVideo[0]) / 1000.0}ms end=${(nAudio[1] - nVideo[1]) / 1000.0}ms; " +
                    "recovered start=${(rAudio[0] - rVideo[0]) / 1000.0}ms end=${(rAudio[1] - rVideo[1]) / 1000.0}ms",
            )
        } finally {
            normalFile.delete()
            recoveredFile.delete()
        }
    }
}
