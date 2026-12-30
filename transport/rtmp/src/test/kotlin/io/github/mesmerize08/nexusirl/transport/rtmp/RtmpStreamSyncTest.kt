package io.github.mesmerize08.nexusirl.transport.rtmp

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServer
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerSettings
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

class RtmpStreamSyncTest {
    /**
     * When audio begins after the first video frame (e.g. a camera lag or a black frame before
     * audio starts), the first FLV audio tag must carry its real offset from `baseTimeStamp`
     * instead of 0 ms, or audio stays permanently shifted early relative to video.
     */
    @Test
    fun firstAudioFramePreservesOffsetFromFirstVideoFrame() {
        val stream = RtmpServerStream(UUID.randomUUID(), "Cam", "test-sync-key", latencyMs = 0)
        val received = CopyOnWriteArrayList<RtmpIngestMedia>()
        val server = RtmpServer(
            settings = RtmpServerSettings(0, listOf(stream)),
            listener = object : RtmpServerListener {
                override fun onPublishStart(streamId: UUID) = Unit

                override fun onPublishStop(streamId: UUID, reason: String) = Unit

                override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                    received += media
                }
            },
            acceptPeer = { _, _ -> true },
        )
        server.start()
        val executor = SerialExecutor.create("test-rtmp-sync")
        val connected = CountDownLatch(1)
        val client = RtmpStream(
            "rtmp://127.0.0.1:${server.port}/live/${stream.streamKey}",
            executor,
            HostClock.system,
            object : RtmpStream.Listener {
                override fun onStatus(code: String) = Unit

                override fun onConnected() = connected.countDown()
            },
        )
        try {
            val sps = byteArrayOf(0x67, 0x42, 0, 0x1F)
            val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
            val aac = byteArrayOf(0x21, 0x10, 0x05, 0x40, 0x01)
            client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
            client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
            client.connect()
            assertTrue(connected.await(5, TimeUnit.SECONDS), "publishing")

            val nal0 = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
            val nal1 = byteArrayOf(0, 0, 0, 1, 0x41, 4, 5, 6)
            client.writeVideo(nal0, MediaTime.fromSeconds(10.0), null, true)
            // First audio frame arrives 250 ms after the first video frame.
            client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.25))
            client.writeVideo(nal1, MediaTime.fromSeconds(10.25), null, false)

            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline) {
                val hasTwoVideo = received.count { it is RtmpIngestMedia.VideoFrame } >= 2
                val hasAudio = received.any { it is RtmpIngestMedia.AudioFrame }
                if (hasTwoVideo && hasAudio) break
                Thread.sleep(20)
            }
            val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
            val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
            assertTrue(videos.size >= 2 && audios.isNotEmpty(), "received=${received.size}")
            val audioOffsetMs = audios.first().ptsMs - videos.first().dtsMs
            assertTrue(
                audioOffsetMs in 240L..260L,
                "expected first audio frame ~250 ms after first video frame, got $audioOffsetMs ms",
            )
        } finally {
            client.disconnect()
            executor.shutdown()
            server.stop()
        }
    }
}
