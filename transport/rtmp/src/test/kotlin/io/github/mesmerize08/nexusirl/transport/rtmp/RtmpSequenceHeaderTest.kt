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
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies RTMP sequence header handling for adaptive resolution:
 * - Identical video configs do not emit duplicate sequence headers (which causes MediaMTX to abort
 *   Enhanced RTMP HEVC streams with "video track 0 already setupped").
 * - A changed video config mid-stream emits a new sequence header before the next key frame.
 */
class RtmpSequenceHeaderTest {
    @Test
    fun deduplicatesIdenticalConfigAndEmitsChangedConfigMidStream() {
        val clientExecutor = SerialExecutor.create("rtmp-seq-client")
        val videoConfigs = CopyOnWriteArrayList<RtmpIngestMedia.VideoConfig>()
        val gotSecondConfig = CountDownLatch(1)
        val server = RtmpServer(
            RtmpServerSettings(0, listOf(RtmpServerStream(UUID.randomUUID(), "Test", "key", 2_000))),
            object : RtmpServerListener {
                override fun onPublishStart(streamId: UUID) = Unit

                override fun onPublishStop(streamId: UUID, reason: String) = Unit

                override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                    if (media is RtmpIngestMedia.VideoConfig) {
                        videoConfigs += media
                        if (videoConfigs.size >= 2) {
                            gotSecondConfig.countDown()
                        }
                    }
                }
            },
            { _, _ -> true },
        )
        server.start()
        val connected = CountDownLatch(1)
        val stream = RtmpStream(
            "rtmp://127.0.0.1:${server.port}/live/key",
            clientExecutor,
            HostClock.system,
            object : RtmpStream.Listener {
                override fun onStatus(code: String) = Unit

                override fun onConnected() = connected.countDown()
            },
        )
        try {
            val sps1 = byteArrayOf(0x67, 0x42, 0x00, 0x1F, 0xAA.toByte())
            val pps1 = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
            val sps2 = byteArrayOf(0x67, 0x42, 0x00, 0x1E, 0xBB.toByte())
            val pps2 = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x81.toByte())

            stream.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
            stream.setVideoConfig(MpegTsVideoConfig.Avc(sps1.copyOf(), pps1.copyOf()))
            stream.connect()
            assertTrue(connected.await(10, TimeUnit.SECONDS), "RTMP client did not connect")

            // Duplicate config with fresh ByteArray copies must be suppressed.
            stream.setVideoConfig(MpegTsVideoConfig.Avc(sps1.copyOf(), pps1.copyOf()))
            val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
            stream.writeVideo(idr, MediaTime.fromSeconds(1.0), null, true)
            Thread.sleep(200)
            assertEquals(1, videoConfigs.size, "Duplicate video sequence header was emitted")

            // Mid-stream resolution change emits a second sequence header with updated SPS/PPS.
            stream.setVideoConfig(MpegTsVideoConfig.Avc(sps2, pps2))
            stream.writeVideo(idr, MediaTime.fromSeconds(1.033), null, true)
            assertTrue(gotSecondConfig.await(5, TimeUnit.SECONDS), "Updated video sequence header did not arrive")
            assertEquals(2, videoConfigs.size)
            val second = MpegTsVideoConfig.Avc.fromAvcC(videoConfigs[1].config)
            assertTrue(sps2.contentEquals(second.sequenceParameterSet))
            assertTrue(pps2.contentEquals(second.pictureParameterSet))
        } finally {
            stream.disconnect()
            server.stop()
            clientExecutor.shutdown()
        }
    }
}
