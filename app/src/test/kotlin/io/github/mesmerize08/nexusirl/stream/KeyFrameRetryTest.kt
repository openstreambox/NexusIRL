package io.github.mesmerize08.nexusirl.stream

import io.github.mesmerize08.nexusirl.core.clock.ManualSerialExecutor
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.MediaSink
import kotlin.test.Test
import kotlin.test.assertEquals

class KeyFrameRetryTest {
    private object Nowhere : MediaSink {
        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        override fun setVideoConfig(config: MpegTsVideoConfig) = Unit

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) =
            Unit
    }

    private val executor = ManualSerialExecutor()
    private var requests = 0
    private val retry = KeyFrameRetry(executor) { requests++ }
    private val gate = KeyFrameGate(Nowhere)

    private fun frame(isSync: Boolean) = gate.writeVideo(ByteArray(1), MediaTime(0, 1), null, isSync)

    @Test
    fun asksUntilTheDestinationHasAKeyFrame() {
        retry.start(gate)
        assertEquals(1, requests, "the first request must not wait")
        executor.advanceMillis(250)
        frame(isSync = false)
        executor.advanceMillis(250)
        assertEquals(3, requests)

        frame(isSync = true)
        executor.advanceMillis(5_000)
        assertEquals(3, requests, "asked on after the key frame, which costs picture quality")
    }

    @Test
    fun stopsWithTheDestination() {
        retry.start(gate)
        retry.stop()
        executor.advanceMillis(5_000)
        assertEquals(1, requests)
    }

    @Test
    fun aReconnectReplacesTheEarlierRetry() {
        retry.start(gate)
        retry.start(KeyFrameGate(Nowhere))
        requests = 0
        executor.advanceMillis(250)
        assertEquals(1, requests)
    }
}
