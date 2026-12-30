package io.github.mesmerize08.nexusirl.media.pipeline.ingest

import android.graphics.SurfaceTexture
import android.view.Surface
import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [IngestSource.hasUsableVideo] through the real source and jitter buffer; only the codec is a
 * stand-in, which takes every unit and shows nothing.
 */
class IngestSourceAvailabilityTest {
    private class StandInDecoder(private val listener: Listener) : IngestVideoDecoder("test", softwareDecoding = false, listener) {
        val queued = mutableListOf<IngestVideoAccessUnit>()
        private var generation = 0

        override val currentGeneration: Int get() = generation

        override fun configure(codec: IngestVideoCodec, config: ByteArray, surface: Surface) {
            generation++
        }

        override fun canQueue(): Boolean = true

        override fun queue(unit: IngestVideoAccessUnit) {
            queued += unit
        }

        /** The codec failed and another one took over, as the software fallback does. */
        fun fallBack() {
            generation++
            listener.onRestarted()
        }
    }

    private val clock = FakeHostClock(100_000_000_000L)
    private lateinit var decoder: StandInDecoder
    private val source = IngestSource(
        name = "test",
        latencyNanos = 0,
        softwareDecoding = false,
        outputChannels = 2,
        clock = clock,
        createVideoDecoder = { listener -> StandInDecoder(listener).also { decoder = it } },
        onEnded = {},
    )
    private val surface = Surface(SurfaceTexture(false))

    @AfterTest
    fun tearDown() = source.close()

    /** One unit arriving now and due now. */
    private fun receive(isKeyFrame: Boolean) {
        val now = clock.nanoTime()
        source.addVideo(isKeyFrame, now, now, ByteArray(8))
    }

    private fun receiveInterFrames(count: Int) = repeat(count) {
        clock.advanceMillis(FRAME_MILLIS)
        receive(isKeyFrame = false)
    }

    /** The source on air, its key frame handed to the decoder and nothing left in the buffer. */
    private fun startOnAir() {
        source.setVideoConfig(IngestVideoCodec.H264, byteArrayOf(1))
        source.attachSurface(surface)
        receive(isKeyFrame = true)
        source.updateVideo(clock.nanoTime())
        assertEquals(1, decoder.queued.size)
        assertEquals(0, source.queuedUnits)
        assertTrue(source.hasUsableVideo)
    }

    @Test
    fun skippingABacklogKeepsACameraThatIsStillSendingUsable() {
        source.setVideoConfig(IngestVideoCodec.H264, byteArrayOf(1))
        // Off air for three seconds with a key frame every second.
        repeat(3) {
            receive(isKeyFrame = true)
            receiveInterFrames(29)
            clock.advanceMillis(FRAME_MILLIS)
        }
        val lastArrival = clock.nanoTime() - FRAME_MILLIS * 1_000_000
        assertTrue(source.hasUsableVideo)

        // Shown: decoding starts at the newest key frame, before the next packet arrives.
        source.attachSurface(surface)
        source.updateVideo(clock.nanoTime())
        assertTrue(decoder.queued.first().isKeyFrame)
        assertEquals(90, 60 + decoder.queued.size + source.queuedUnits, "the first two seconds were not skipped")
        assertTrue(source.hasUsableVideo, "a camera that is still sending was reported lost")

        // Skipping is not an arrival either: the stall limit still counts from the last packet.
        clock.nanos = lastArrival + STALE_NANOS
        assertTrue(source.hasUsableVideo)
        clock.nanos++
        assertFalse(source.hasUsableVideo)
    }

    @Test
    fun overflowWhileParkedNeedsANewKeyFrame() {
        startOnAir()
        // Off air: the decoder is parked and nothing takes units until the buffer overflows.
        source.detachSurface(surface)
        receiveInterFrames(1_250)
        assertEquals(0, source.queuedUnits, "the buffer did not overflow")
        assertFalse(source.hasUsableVideo, "usable although the frames after the decoder's last one are gone")

        // Going back on air does not help; the picture can only start again at a key frame.
        source.attachSurface(surface)
        source.updateVideo(clock.nanoTime())
        receiveInterFrames(1)
        assertFalse(source.hasUsableVideo)
        receive(isKeyFrame = true)
        assertTrue(source.hasUsableVideo)
        source.updateVideo(clock.nanoTime())
        assertEquals(0, source.queuedUnits)
        assertTrue(source.hasUsableVideo)
    }

    @Test
    fun parkedDecoderStaysUsableWhileNothingIsLost() {
        startOnAir()
        source.detachSurface(surface)
        // More than the stall limit, less than the buffer holds, and no key frame in it.
        receiveInterFrames(600)
        assertEquals(600, source.queuedUnits)
        assertTrue(source.hasUsableVideo)
    }

    @Test
    fun newConfigNeedsANewKeyFrame() {
        startOnAir()
        source.setVideoConfig(IngestVideoCodec.H264, byteArrayOf(1))
        assertTrue(source.hasUsableVideo, "the same config again must change nothing")

        source.setVideoConfig(IngestVideoCodec.H264, byteArrayOf(1, 2))
        assertFalse(source.hasUsableVideo)
        receiveInterFrames(1)
        assertFalse(source.hasUsableVideo)
        receive(isKeyFrame = true)
        assertTrue(source.hasUsableVideo)
    }

    @Test
    fun decoderFallbackNeedsANewKeyFrame() {
        startOnAir()
        decoder.fallBack()
        assertFalse(source.hasUsableVideo)
        receiveInterFrames(1)
        assertFalse(source.hasUsableVideo)
        receive(isKeyFrame = true)
        assertTrue(source.hasUsableVideo)
    }

    private companion object {
        const val FRAME_MILLIS = 33L
        const val STALE_NANOS = 5_000_000_000L
    }
}
