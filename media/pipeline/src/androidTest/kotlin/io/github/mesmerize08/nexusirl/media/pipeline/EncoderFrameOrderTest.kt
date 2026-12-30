package io.github.mesmerize08.nexusirl.media.pipeline

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestVideoCodec
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.TestEncoder
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A recording is cut at every keyframe. With H.264 the new part starts at the time of that keyframe,
 * so no picture that comes after it may be shown before it. With H.265 such pictures are allowed and
 * Android's software encoder makes them. A recording expects them directly after the keyframe.
 */
@RunWith(AndroidJUnit4::class)
class EncoderFrameOrderTest {
    private data class Picture(val timeUs: Long, val isKeyFrame: Boolean)

    private class Pictures : MediaSink {
        val all = CopyOnWriteArrayList<Picture>()

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        override fun setVideoConfig(config: MpegTsVideoConfig) = Unit

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            all.add(Picture(presentationTimeStamp.value, isSync))
        }
    }

    @Test
    fun h264ShowsNothingBeforeAnEarlierKeyFrame() = check(IngestVideoCodec.H264)

    @Test
    fun hevcShowsEarlierPicturesOnlyDirectlyAfterTheKeyFrame() = check(IngestVideoCodec.H265)

    private fun check(codec: IngestVideoCodec) {
        assumeTrue(TestEncoder.has(codec))
        // As recordings are encoded, with more keyframes.
        val settings = VideoEncoderSettings(
            width = 640,
            height = 360,
            fps = 30,
            bitrate = 1_000_000,
            hevc = codec == IngestVideoCodec.H265,
            keyFrameIntervalSeconds = 1,
            bFrames = true,
        )
        val sink = Pictures()
        val pipeline = VideoPipeline(InstrumentationRegistry.getInstrumentation().targetContext, settings)
        pipeline.showCamera = false
        pipeline.start()
        try {
            val encoder = pipeline.startEncoder(settings, sink)
            assertNotNull("no encoder", encoder)
            val end = System.nanoTime() + 20_000_000_000L
            while (sink.all.count { it.isKeyFrame } < 5 && System.nanoTime() < end) {
                Thread.sleep(50)
            }
            assertTrue(pipeline.stopEncoder(encoder!!))
        } finally {
            pipeline.stop()
        }

        val pictures = sink.all.toList()
        val reordered = pictures.zipWithNext().count { (previous, next) -> next.timeUs < previous.timeUs }
        val keyFrames = pictures.count { it.isKeyFrame }
        Log.i("EncoderFrameOrder", "$codec: ${pictures.size} pictures, $keyFrames keyframes, $reordered B-frames")
        assertTrue("only $keyFrames keyframes in ${pictures.size} pictures", keyFrames >= 5)
        var keyFrameUs = Long.MIN_VALUE
        var earlierAllowed = false
        for (picture in pictures) {
            if (picture.isKeyFrame) {
                keyFrameUs = picture.timeUs
                earlierAllowed = codec == IngestVideoCodec.H265
            } else if (picture.timeUs >= keyFrameUs) {
                earlierAllowed = false
            } else {
                assertTrue("$codec: $picture is shown before the keyframe at $keyFrameUs", earlierAllowed)
            }
        }
    }
}
