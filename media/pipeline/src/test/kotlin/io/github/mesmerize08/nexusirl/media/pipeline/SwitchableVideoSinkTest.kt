package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SwitchableVideoSinkTest {
    private sealed interface Event {
        data class Config(val spsId: Byte) : Event

        data class Frame(val tag: Byte, val ptsUs: Long, val isSync: Boolean) : Event
    }

    private class RecordingSink : MediaSink {
        val events = ArrayList<Event>()

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        override fun setVideoConfig(config: MpegTsVideoConfig) {
            val avc = config as MpegTsVideoConfig.Avc
            events += Event.Config(avc.sequenceParameterSet!![0])
        }

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            events += Event.Frame(accessUnit[0], presentationTimeStamp.value, isSync)
        }
    }

    private fun cfg(id: Byte) = MpegTsVideoConfig.Avc(byteArrayOf(id), byteArrayOf(0x68))

    private fun pts(us: Long) = MediaTime(us, 1_000_000)

    @Test
    fun noOldSizeFrameAfterNewHeaderAndMonotonicTimestamps() {
        val downstream = RecordingSink()
        val cutovers = ArrayList<Int>()
        val switchSink = SwitchableVideoSink(downstream) { cutovers += it }

        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)

        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(1_000_000), null, true)
        enc1.writeVideo(byteArrayOf(1), pts(1_033_333), null, false)

        // Encoder 2 emits its config before its first keyframe: must not leak out yet,
        // and encoder 1's still-draining frame goes out cleanly under config 1.
        enc2.setVideoConfig(cfg(2))
        enc1.writeVideo(byteArrayOf(1), pts(1_066_666), null, false)

        // Non-keyframe from encoder 2 before its first keyframe is ignored.
        enc2.writeVideo(byteArrayOf(2), pts(1_090_000), null, false)

        // Encoder 2 delivers its keyframe -> atomic cutover: Config(2) then Frame(2, sync).
        enc2.writeVideo(byteArrayOf(2), pts(1_100_000), null, true)

        // Late frame still draining from encoder 1 MUST be dropped (never follows Config(2)).
        enc1.writeVideo(byteArrayOf(1), pts(1_133_333), null, false)
        enc1.setVideoConfig(cfg(1))

        // Subsequent frames from encoder 2 flow normally.
        enc2.writeVideo(byteArrayOf(2), pts(1_133_333), null, false)

        assertEquals(listOf(2), cutovers)
        assertEquals(
            listOf(
                Event.Config(1),
                Event.Frame(1, 1_000_000, true),
                Event.Frame(1, 1_033_333, false),
                Event.Frame(1, 1_066_666, false),
                Event.Config(2),
                Event.Frame(2, 1_100_000, true),
                Event.Frame(2, 1_133_333, false),
            ),
            downstream.events,
        )
    }

    @Test
    fun rapidSupersedingSwitchSkipsStaleEncoder() {
        val downstream = RecordingSink()
        val switchSink = SwitchableVideoSink(downstream)

        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)
        val enc3 = switchSink.sinkFor(3)

        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(1_000_000), null, true)

        // Encoder 2 configures, then before it produces a keyframe, encoder 3 takes over.
        enc2.setVideoConfig(cfg(2))
        enc3.setVideoConfig(cfg(3))
        enc3.writeVideo(byteArrayOf(3), pts(1_066_666), null, true)

        // Late keyframe from encoder 2 must be dropped.
        enc2.writeVideo(byteArrayOf(2), pts(1_033_333), null, true)
        enc3.writeVideo(byteArrayOf(3), pts(1_100_000), null, false)

        assertEquals(
            listOf(
                Event.Config(1),
                Event.Frame(1, 1_000_000, true),
                Event.Config(3),
                Event.Frame(3, 1_066_666, true),
                Event.Frame(3, 1_100_000, false),
            ),
            downstream.events,
        )
    }

    @Test
    fun cutoverNeverEmitsNonMonotonicPts() {
        val downstream = RecordingSink()
        val switchSink = SwitchableVideoSink(downstream)

        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)

        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(1_000_000), null, true)
        enc2.setVideoConfig(cfg(2))
        // Even if the new codec reports the same or slightly earlier PTS, downstream sees strictly rising PTS.
        enc2.writeVideo(byteArrayOf(2), pts(1_000_000), null, true)

        val frames = downstream.events.filterIsInstance<Event.Frame>()
        assertEquals(2, frames.size)
        assertTrue(frames[1].ptsUs > frames[0].ptsUs, "Expected strictly rising PTS: $frames")
    }
}
