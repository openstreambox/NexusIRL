package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import kotlin.test.Test
import kotlin.test.assertEquals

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
        val switchSink = SwitchableVideoSink(downstream, onCutover = { cutovers += it })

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
    fun keyFrameAtATimestampStillHeldReplacesItWithoutGapOrDuplicate() {
        val downstream = RecordingSink()
        val switchSink = SwitchableVideoSink(downstream, clock = FakeHostClock())
        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)
        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(0), null, true)

        switchSink.beginHandover()
        for (frame in 1L..4L) {
            enc1.writeVideo(byteArrayOf(1), pts(frame * 33_000), null, false)
        }
        // The new encoder was fed from frame 2 on and is only now done with it.
        enc2.setVideoConfig(cfg(2))
        enc2.writeVideo(byteArrayOf(2), pts(66_000), null, true)
        enc2.writeVideo(byteArrayOf(2), pts(99_000), null, false)
        enc2.writeVideo(byteArrayOf(2), pts(132_000), null, false)

        assertEquals(
            listOf(
                Event.Config(1),
                Event.Frame(1, 0, true),
                Event.Frame(1, 33_000, false),
                Event.Config(2),
                Event.Frame(2, 66_000, true),
                Event.Frame(2, 99_000, false),
                Event.Frame(2, 132_000, false),
            ),
            downstream.events,
        )
    }

    @Test
    fun liveOutputIsNeverHeldLongerThanTheLimit() {
        val downstream = RecordingSink()
        val clock = FakeHostClock()
        val requests = ArrayList<Int>()
        val switchSink = SwitchableVideoSink(downstream, clock = clock, requestKeyFrame = { requests += it })
        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)
        fun frames() = downstream.events.filterIsInstance<Event.Frame>().map { it.ptsUs }
        enc1.setVideoConfig(cfg(1))
        switchSink.beginHandover()
        enc1.writeVideo(byteArrayOf(1), pts(1_000), null, true)
        clock.advanceMillis(199)
        switchSink.releaseOverdue()
        assertEquals(emptyList(), frames())
        clock.advanceMillis(1)
        switchSink.releaseOverdue()
        assertEquals(listOf(1_000L), frames(), "held for more than 200 ms")

        // Too late: another key frame is asked for, and gets more time.
        enc2.setVideoConfig(cfg(2))
        enc2.writeVideo(byteArrayOf(2), pts(1_000), null, true)
        assertEquals(listOf(2), requests)
        enc1.writeVideo(byteArrayOf(1), pts(34_000), null, false)
        clock.advanceMillis(499)
        switchSink.releaseOverdue()
        assertEquals(listOf(1_000L), frames())
        clock.advanceMillis(1)
        switchSink.releaseOverdue()
        assertEquals(listOf(1_000L, 34_000L), frames(), "held for more than 500 ms")

        // The replacement works, so its size is worth another try later.
        enc1.writeVideo(byteArrayOf(1), pts(67_000), null, false)
        assertEquals(SwitchableVideoSink.Handover.LATE, switchSink.abandon(2))
        assertEquals(listOf(1_000L, 34_000L, 67_000L), frames(), "a failed hand-over must not lose frames")
    }

    @Test
    fun abandonedGenerationLateKeyFrameNeverCutsOver() {
        val downstream = RecordingSink()
        val cutovers = ArrayList<Int>()
        val switchSink = SwitchableVideoSink(downstream, onCutover = { cutovers += it })

        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)

        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(1_000_000), null, true)
        enc2.setVideoConfig(cfg(2))

        // Replacement timed out before delivering a key frame -> abandon generation 2.
        assertEquals(SwitchableVideoSink.Handover.NOT_READY, switchSink.abandon(2))

        // Late key frame and config from generation 2 must never cut over or reach downstream.
        enc2.writeVideo(byteArrayOf(2), pts(1_033_333), null, true)
        enc2.setVideoConfig(cfg(2))
        enc2.writeVideo(byteArrayOf(2), pts(1_066_666), null, true)

        // Generation 1 keeps flowing untouched.
        enc1.writeVideo(byteArrayOf(1), pts(1_033_333), null, false)

        assertEquals(emptyList(), cutovers)
        assertEquals(
            listOf(
                Event.Config(1),
                Event.Frame(1, 1_000_000, true),
                Event.Frame(1, 1_033_333, false),
            ),
            downstream.events,
        )
    }

    @Test
    fun abandonAfterCutoverSaysSoAndKeepsNewGeneration() {
        val downstream = RecordingSink()
        val switchSink = SwitchableVideoSink(downstream)

        val enc1 = switchSink.sinkFor(1)
        val enc2 = switchSink.sinkFor(2)

        enc1.setVideoConfig(cfg(1))
        enc1.writeVideo(byteArrayOf(1), pts(1_000_000), null, true)
        enc2.setVideoConfig(cfg(2))
        enc2.writeVideo(byteArrayOf(2), pts(1_033_333), null, true)

        // Cutover already happened -> abandon must report that and leave generation 2 active.
        assertEquals(SwitchableVideoSink.Handover.CUT_OVER, switchSink.abandon(2))
        enc2.writeVideo(byteArrayOf(2), pts(1_066_666), null, false)
        assertEquals(3, downstream.events.filterIsInstance<Event.Frame>().size)
    }
}
