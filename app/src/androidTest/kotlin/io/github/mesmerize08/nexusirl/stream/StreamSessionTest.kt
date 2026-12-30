package io.github.mesmerize08.nexusirl.stream

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.MediaSink
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoder
import io.github.mesmerize08.nexusirl.media.pipeline.VideoEncoderSettings
import io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline
import io.github.mesmerize08.nexusirl.settings.SettingsStream
import io.github.mesmerize08.nexusirl.settings.SettingsStreamRtmp
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServer
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerSettings
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A real [StreamSession] with real encoders, streaming over RTMP to servers on the same device:
 * what the streamer sets and sees, and what the servers get.
 */
@RunWith(AndroidJUnit4::class)
class StreamSessionTest {
    private class Receiver(port: Int) {
        val configs = CopyOnWriteArrayList<ByteArray>()

        @Volatile
        var publishedAtNanos = 0L

        @Volatile
        var keyFrames = 0
        private val server = RtmpServer(
            RtmpServerSettings(port, listOf(RtmpServerStream(UUID.randomUUID(), "Test", KEY, 2_000))),
            object : RtmpServerListener {
                override fun onPublishStart(streamId: UUID) {
                    publishedAtNanos = System.nanoTime()
                }

                override fun onPublishStop(streamId: UUID, reason: String) = Unit

                override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                    if (media is RtmpIngestMedia.VideoConfig) {
                        configs += media.config
                    } else if (media is RtmpIngestMedia.VideoFrame && media.isKeyFrame) {
                        keyFrames += 1
                    }
                }
            },
            { _, _ -> true },
        ).also { it.start() }

        /** The parameter sets of each connection and each change within one. */
        fun sequenceParameterSets() = configs.map { MpegTsVideoConfig.Avc.fromAvcC(it).sequenceParameterSet!!.toList() }

        fun stop() = server.stop()
    }

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val statuses = CopyOnWriteArrayList<StreamStatus>()
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun cleanUp() = cleanups.asReversed().forEach { it() }

    @Test
    fun aPresetPickedWhileLiveChangesSizeAndLabel() {
        val receiver = receiver()
        val session = live(config(receiver.first, adaptiveResolution = true))
        waitFor("a picture") { receiver.second.keyFrames > 0 }
        assertEquals("720p", statuses.last().videoResolution)

        session.setBitrate(400_000)
        waitFor("a smaller size in the label") { statuses.last().videoResolution == "480p" }
        waitFor("the smaller size at the server") { receiver.second.configs.size == 2 }

        session.setBitrate(BITRATE)
        waitFor("the full size in the label", 20_000) { statuses.last().videoResolution == "720p" }
        waitFor("the full size at the server") { receiver.second.configs.size >= 3 }
        val sets = receiver.second.sequenceParameterSets()
        assertEquals("did not return to the first size", sets.first(), sets.last())
        assertTrue("the size never changed", sets[1] != sets.first())
    }

    @Test
    fun withoutAdaptiveResolutionAPresetKeepsTheSizeAndShowsNoLabel() {
        val receiver = receiver()
        val session = live(config(receiver.first, adaptiveResolution = false))
        waitFor("a picture") { receiver.second.keyFrames > 0 }
        session.setBitrate(400_000)
        waitFor("the preset") { statuses.last().videoBitrateKbps == 400L }
        Thread.sleep(3_000)
        assertEquals(1, receiver.second.configs.size)
        assertEquals(setOf(""), statuses.map { it.videoResolution }.toSet())
    }

    /** Adaptive bitrate starts every connection at 1 Mbit/s and climbs; without it nothing may lower the bitrate. */
    @Test
    fun rtmpAdaptiveBitrateSwitchedOffStaysOffAcrossAReconnect() {
        val lowest = lowestBitrateAcrossAReconnect(adaptiveBitrate = false)
        assertEquals(listOf(BITRATE / 1000, BITRATE / 1000), lowest)
    }

    @Test
    fun rtmpAdaptiveBitrateRunsOnEveryConnectionByDefault() {
        val lowest = lowestBitrateAcrossAReconnect(adaptiveBitrate = SettingsStream().rtmp.adaptiveBitrateEnabled)
        assertTrue("not adapted: $lowest", lowest.all { it < BITRATE / 1000 })
    }

    /**
     * The encoder passes over key frame requests for a moment after the extra destination connects,
     * as seen on Qualcomm, and makes no periodic key frame. Only asking again gives it a picture.
     */
    @Test
    fun anExtraDestinationAsksAgainForItsKeyFrame() {
        val main = receiver()
        val extraPort = freePort()
        var extra: Receiver? = null
        val video = pipeline(adaptiveResolution = false)
        passOverKeyFrames(video) {
            val published = extra?.publishedAtNanos ?: return@passOverKeyFrames false
            published == 0L || System.nanoTime() - published < 700_000_000
        }
        val config = config(main.first, adaptiveResolution = false)
        live(
            config.copy(
                video = config.video.copy(keyFrameIntervalSeconds = 60),
                rtmpDestinations = listOf(RtmpDestination("Extra", url(extraPort))),
            ),
            video,
        )
        waitFor("a picture at the main destination") { main.second.keyFrames > 0 }

        // Its first attempt failed; the next one, 5 seconds later, finds the server.
        val receiver = Receiver(extraPort)
        extra = receiver
        cleanups += { receiver.stop() }
        waitFor("the extra destination", 15_000) { receiver.publishedAtNanos != 0L }
        waitFor("a picture at the extra destination", 6_000) { receiver.keyFrames > 0 }
    }

    /** The lowest bitrate in kbit/s shown while live on the first and on the second connection. */
    private fun lowestBitrateAcrossAReconnect(adaptiveBitrate: Boolean): List<Long> {
        val port = freePort()
        val first = Receiver(port)
        cleanups += { first.stop() }
        // As stored by the switch in the stream's settings.
        val stream = SettingsStream(rtmp = SettingsStreamRtmp(adaptiveBitrateEnabled = adaptiveBitrate))
        val enabled = StreamConfig.from(stream, url(port)).rtmpAdaptiveBitrateEnabled
        live(config(port, adaptiveResolution = false).copy(rtmpAdaptiveBitrateEnabled = enabled))
        waitFor("a picture") { first.keyFrames > 0 }
        Thread.sleep(2_500)
        first.stop()
        waitFor("the disconnect") { statuses.last().state == StreamState.RECONNECTING }
        val second = Receiver(port)
        cleanups += { second.stop() }
        waitFor("the reconnect", 15_000) { second.keyFrames > 0 }
        Thread.sleep(2_500)
        return listOf(0, 1).map { reconnects ->
            statuses.filter { it.live && it.reconnects == reconnects && it.videoBitrateKbps > 0 }.minOf { it.videoBitrateKbps }
        }
    }

    private fun receiver(): Pair<Int, Receiver> {
        val port = freePort()
        val receiver = Receiver(port)
        cleanups += { receiver.stop() }
        return port to receiver
    }

    private fun config(port: Int, adaptiveResolution: Boolean) = StreamConfig(
        url = url(port),
        video = settings(adaptiveResolution),
        // Only the presets change the bitrate then.
        rtmpAdaptiveBitrateEnabled = false,
    )

    private fun settings(adaptiveResolution: Boolean) =
        VideoEncoderSettings(width = 1280, height = 720, fps = 30, bitrate = BITRATE, adaptiveResolution = adaptiveResolution)

    private fun pipeline(adaptiveResolution: Boolean): VideoPipeline {
        val video = VideoPipeline(context, settings(adaptiveResolution))
        video.showCamera = false
        video.start()
        cleanups += { video.stop() }
        return video
    }

    private fun live(config: StreamConfig, video: VideoPipeline = pipeline(config.video.adaptiveResolution)): StreamSession {
        lateinit var audio: SharedAudio
        InstrumentationRegistry.getInstrumentation().runOnMainSync { audio = SharedAudio(context) { it() } }
        val session = StreamSession(context, config, video, audio, { statuses += it })
        cleanups += {
            session.stop()
            assertFalse("still active after the end", statuses.last().active)
        }
        session.start()
        waitFor("going live") { statuses.lastOrNull()?.live == true }
        return session
    }

    /** Makes [video]'s encoders deliver key frames as ordinary ones while [passOver] holds. */
    private fun passOverKeyFrames(video: VideoPipeline, passOver: () -> Boolean) {
        val field = VideoPipeline::class.java.getDeclaredField("encoderFactory").apply { isAccessible = true }
        val factory: (VideoEncoderSettings, MediaSink) -> VideoEncoder = { settings, sink ->
            VideoEncoder(
                settings,
                object : MediaSink by sink {
                    override fun writeVideo(
                        accessUnit: ByteArray,
                        presentationTimeStamp: MediaTime,
                        decodeTimeStamp: MediaTime?,
                        isSync: Boolean,
                    ) = sink.writeVideo(accessUnit, presentationTimeStamp, decodeTimeStamp, isSync && !passOver())
                },
            )
        }
        field.set(video, factory)
    }

    private fun waitFor(what: String, timeoutMillis: Long = 10_000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMillis * 1_000_000
        while (!condition()) {
            assertTrue("no sign of $what; last status ${statuses.lastOrNull()}", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    private companion object {
        const val KEY = "key"
        const val BITRATE = 3_000_000L

        fun url(port: Int) = "rtmp://127.0.0.1:$port/live/$KEY"

        fun freePort() = ServerSocket(0).use { it.localPort }
    }
}
