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
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RtmpStreamSyncTest {
    private val sps = byteArrayOf(0x67, 0x42, 0, 0x1F)
    private val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    private val aac = byteArrayOf(0x21, 0x10, 0x05, 0x40, 0x01)
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 3)
    private val slice = byteArrayOf(0, 0, 0, 1, 0x41, 4, 5, 6)

    private fun withPair(
        clock: HostClock = HostClock.system,
        block: (client: RtmpStream, received: CopyOnWriteArrayList<RtmpIngestMedia>, awaitConnect: () -> Unit) -> Unit,
    ) {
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
            // Zero host clock makes RtmpServer emit the raw FLV tag timestamps starting from 0 ms.
            clock = HostClock { 0L },
        )
        server.start()
        val executor = SerialExecutor.create("test-rtmp-sync")
        var connected = CountDownLatch(1)
        val client = RtmpStream(
            "rtmp://127.0.0.1:${server.port}/live/${stream.streamKey}",
            executor,
            clock,
            object : RtmpStream.Listener {
                override fun onStatus(code: String) = Unit

                override fun onConnected() = connected.countDown()
            },
        )
        try {
            block(client, received) {
                assertTrue(connected.await(5, TimeUnit.SECONDS), "publishing")
                connected = CountDownLatch(1)
            }
        } finally {
            client.disconnect()
            executor.shutdown()
            server.stop()
        }
    }

    private fun awaitMedia(received: CopyOnWriteArrayList<RtmpIngestMedia>, minVideo: Int, minAudio: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (received.count { it is RtmpIngestMedia.VideoFrame } >= minVideo &&
                received.count { it is RtmpIngestMedia.AudioFrame } >= minAudio
            ) {
                return
            }
            Thread.sleep(20)
        }
    }

    private fun assertNonNegativeAndMonotonic(videos: List<RtmpIngestMedia.VideoFrame>, audios: List<RtmpIngestMedia.AudioFrame>) {
        for (v in videos) {
            assertTrue(v.dtsMs >= 0L, "negative video dts: ${v.dtsMs}")
            assertTrue(v.ptsMs >= 0L, "negative video pts: ${v.ptsMs}")
        }
        for (i in 1 until videos.size) {
            assertTrue(videos[i].dtsMs >= videos[i - 1].dtsMs, "video dts stepped back: ${videos[i - 1].dtsMs} -> ${videos[i].dtsMs}")
        }
        for (a in audios) {
            assertTrue(a.ptsMs >= 0L, "negative audio pts: ${a.ptsMs}")
        }
        for (i in 1 until audios.size) {
            assertTrue(audios[i].ptsMs >= audios[i - 1].ptsMs, "audio pts stepped back: ${audios[i - 1].ptsMs} -> ${audios[i].ptsMs}")
        }
    }

    /** Picture first, audio 250 ms later: first audio tag carries its real offset from baseTimeStamp. */
    @Test
    fun pictureFirstPreservesOffsetForLaterAudio() = withPair { client, received, awaitConnect ->
        client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
        client.connect()
        awaitConnect()

        client.writeVideo(idr, MediaTime.fromSeconds(10.0), null, true)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.25))
        client.writeVideo(slice, MediaTime.fromSeconds(10.25), null, false)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.271333))

        awaitMedia(received, minVideo = 2, minAudio = 2)
        val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
        val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
        assertTrue(videos.size >= 2 && audios.size >= 2, "received=${received.size}")
        assertNonNegativeAndMonotonic(videos, audios)
        assertEquals(0L, videos[0].dtsMs)
        assertTrue(audios[0].ptsMs in 245L..255L, "expected first audio ~250 ms, got ${audios[0].ptsMs}")
        assertTrue(audios[1].ptsMs - audios[0].ptsMs in 20L..23L, "expected ~21 ms audio step, got ${audios[1].ptsMs - audios[0].ptsMs}")
    }

    /** Sound first (no video config yet, past grace period) sets base; later video starts at its offset. */
    @Test
    fun soundFirstSetsBaseAndPreservesOffsetForLaterVideo() {
        val nowNanos = AtomicLong(1_000_000_000L)
        withPair(clock = HostClock { nowNanos.get() }) { client, received, awaitConnect ->
            client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
            client.connect()
            awaitConnect()

            // Advance past the 2 s video-start grace window so audio sets baseTimeStamp.
            nowNanos.addAndGet(3_000_000_000L)
            client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(20.0))
            client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(20.1))
            // Video arrives 300 ms after audio started.
            client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
            client.writeVideo(idr, MediaTime.fromSeconds(20.3), null, true)
            client.writeVideo(slice, MediaTime.fromSeconds(20.35), null, false)

            awaitMedia(received, minVideo = 2, minAudio = 2)
            val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
            val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
            assertTrue(videos.size >= 2 && audios.size >= 2, "received=${received.size}")
            assertNonNegativeAndMonotonic(videos, audios)
            assertEquals(0L, audios[0].ptsMs)
            assertTrue(videos[0].dtsMs in 295L..305L, "expected first video ~300 ms after audio, got ${videos[0].dtsMs}")
            assertTrue(videos[1].dtsMs - videos[0].dtsMs in 45L..55L, "expected ~50 ms step, got ${videos[1].dtsMs - videos[0].dtsMs}")
        }
    }

    /** Audio arriving before the first video frame while videoConfig is set is dropped without negative times. */
    @Test
    fun bothTogetherAndPreBaseAudioProducesZeroAlignedMonotonicTimeline() = withPair { client, received, awaitConnect ->
        client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
        client.connect()
        awaitConnect()

        // Early audio before first video frame must be dropped, never negative.
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(9.9))
        client.writeVideo(idr, MediaTime.fromSeconds(10.0), null, true)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.0))
        client.writeVideo(slice, MediaTime.fromSeconds(10.05), null, false)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.05))

        awaitMedia(received, minVideo = 2, minAudio = 2)
        val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
        val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
        assertTrue(videos.size >= 2 && audios.size >= 2, "received=${received.size}")
        assertNonNegativeAndMonotonic(videos, audios)
        assertEquals(0L, videos[0].dtsMs)
        assertEquals(0L, audios[0].ptsMs)
        assertTrue(videos[1].dtsMs in 48L..52L)
        assertTrue(audios[1].ptsMs in 48L..52L)
    }

    /** Reconnecting resets baseTimeStamp so a lower or new timeline restarts cleanly from 0 ms. */
    @Test
    fun reconnectResetsTimestampBaseWithoutJumping() = withPair { client, received, awaitConnect ->
        client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
        client.connect()
        awaitConnect()

        client.writeVideo(idr, MediaTime.fromSeconds(100.0), null, true)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(100.2))
        awaitMedia(received, minVideo = 1, minAudio = 1)

        client.disconnect()
        Thread.sleep(150)
        received.clear()

        client.connect()
        awaitConnect()
        // New session starts at 5.0 s (far earlier than 100.0 s) with audio 120 ms after video.
        client.writeVideo(idr, MediaTime.fromSeconds(5.0), null, true)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(5.12))
        client.writeVideo(slice, MediaTime.fromSeconds(5.12), null, false)

        awaitMedia(received, minVideo = 2, minAudio = 1)
        val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
        val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
        assertTrue(videos.size >= 2 && audios.size >= 1, "received=${received.size}")
        assertNonNegativeAndMonotonic(videos, audios)
        assertEquals(0L, videos[0].dtsMs)
        assertTrue(audios[0].ptsMs in 115L..125L, "expected reconnected audio ~120 ms, got ${audios[0].ptsMs}")
        assertTrue(videos[1].dtsMs in 115L..125L, "expected reconnected video ~120 ms, got ${videos[1].dtsMs}")
    }

    /** B-frames (DTS != PTS): DTS advances monotonically from 0, CTS keeps PTS aligned with audio. */
    @Test
    fun bFramesPreserveMonotonicDtsAndCompositionOffset() = withPair { client, received, awaitConnect ->
        client.setVideoConfig(MpegTsVideoConfig.Avc(sps, pps))
        client.setAudioConfig(MpegTsAudioConfig.aacLc(48_000, 2), 48_000)
        client.connect()
        awaitConnect()

        // I-frame (dts=10.000, pts=10.066), P-frame (dts=10.033, pts=10.166),
        // B-frame (dts=10.066, pts=10.100), B-frame (dts=10.100, pts=10.133).
        client.writeVideo(idr, MediaTime.fromSeconds(10.066), MediaTime.fromSeconds(10.000), true)
        client.writeVideo(slice, MediaTime.fromSeconds(10.166), MediaTime.fromSeconds(10.033), false)
        client.writeVideo(slice, MediaTime.fromSeconds(10.100), MediaTime.fromSeconds(10.066), false)
        client.writeVideo(slice, MediaTime.fromSeconds(10.133), MediaTime.fromSeconds(10.100), false)
        client.writeAudio(aac, 0, aac.size, MediaTime.fromSeconds(10.100))

        awaitMedia(received, minVideo = 4, minAudio = 1)
        val videos = received.filterIsInstance<RtmpIngestMedia.VideoFrame>()
        val audios = received.filterIsInstance<RtmpIngestMedia.AudioFrame>()
        assertTrue(videos.size >= 4 && audios.size >= 1, "received=${received.size}")
        assertNonNegativeAndMonotonic(videos, audios)
        assertEquals(0L, videos[0].dtsMs)
        assertTrue(videos[0].ptsMs in 64L..68L, "IDR pts=${videos[0].ptsMs}")
        assertTrue(videos[1].dtsMs in 31L..35L && videos[1].ptsMs in 164L..168L, "P frame=${videos[1]}")
        assertTrue(videos[2].dtsMs in 64L..68L && videos[2].ptsMs in 98L..102L, "B1 frame=${videos[2]}")
        assertTrue(videos[3].dtsMs in 98L..102L && videos[3].ptsMs in 131L..135L, "B2 frame=${videos[3]}")
        assertTrue(audios[0].ptsMs in 98L..102L, "audio aligned to B1 pts=${audios[0].ptsMs}")
    }
}
