package io.github.mesmerize08.nexusirl.stream

import android.media.AudioDeviceInfo
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MicrophoneRouterTest {
    /** Behaves like the audio pipeline: hardware is opened by a switch to it, and only then. */
    private class FakeAudio(var busy: Boolean = false) : RoutedAudio {
        override val channels = 1
        override var microphoneAvailable = true
        override val isIngestOutputRunning = false
        var hardwareOpen = false
        var opens = 0

        override fun setPreferredDevice(device: AudioDeviceInfo?) = Unit

        override fun useIngest(source: IngestSource, videoDelayNanos: Long) = error("No source in these tests")

        override fun useSilence() {
            hardwareOpen = false
            suppressed = true
        }

        override fun useMicrophone() {
            if (suppressed) open()
            suppressed = false
        }

        override fun retryMicrophone(): Boolean {
            open()
            return hardwareOpen
        }

        private var suppressed = false

        fun open() {
            opens += 1
            hardwareOpen = !busy
            microphoneAvailable = hardwareOpen
        }
    }

    private class Rig(busy: Boolean) {
        val audio = FakeAudio(busy)
        val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
        var name = ""
        val router = MicrophoneRouter(
            audio = audio,
            ingestSource = { null },
            videoDelayNanos = { 0L },
            runLater = { delay, task -> scheduled += delay to task },
            onName = { name = it },
        )

        fun runNext(): Long {
            val (delay, task) = scheduled.removeFirst()
            task()
            return delay
        }
    }

    private val phone = AppMic(id = "15:Built-in", name = "Phone")
    private val camera = AppMic(id = "A 0", name = "Camera (RTMP)", ingestStreamId = UUID.randomUUID())

    @Test
    fun busyMicrophoneAfterANetworkOneIsTriedEveryThreeSecondsUntilItWorks() {
        val rig = Rig(busy = true)
        rig.router.follow(camera)
        assertEquals("Camera (RTMP) (silence)", rig.name)
        rig.router.follow(phone)
        assertEquals(AudioRoutePolicy.NO_MICROPHONE, rig.name)
        assertEquals(1, rig.audio.opens)

        assertEquals(3_000L, rig.runNext())
        assertEquals(AudioRoutePolicy.NO_MICROPHONE, rig.name)
        // Routing the same selection again, as every camera event does, adds no second retry.
        rig.router.follow(phone)
        assertEquals(1, rig.scheduled.size)

        rig.audio.busy = false
        assertEquals(3_000L, rig.runNext())
        assertEquals("Phone", rig.name)
        assertTrue(rig.audio.hardwareOpen)
        assertTrue(rig.scheduled.isEmpty())
    }

    @Test
    fun retriesEndWhenAnotherMicrophoneIsSelectedOrCaptureStops() {
        val rig = Rig(busy = true)
        rig.router.follow(camera)
        rig.router.follow(phone)
        rig.router.follow(camera)
        rig.runNext()
        assertEquals(1, rig.audio.opens, "the camera is selected: the phone's microphone stays closed")
        assertEquals("Camera (RTMP) (silence)", rig.name)

        rig.router.follow(phone)
        rig.router.stop()
        rig.runNext()
        assertEquals(2, rig.audio.opens)
        assertTrue(rig.scheduled.isEmpty())
    }

    @Test
    fun aRetryLeftOverFromAnEarlierSelectionDoesNotAddToTheNewOne() {
        val rig = Rig(busy = true)
        rig.router.follow(camera)
        rig.router.follow(phone)
        rig.router.follow(camera)
        rig.router.follow(phone)
        assertEquals(2, rig.scheduled.size)
        rig.runNext()
        assertEquals(2, rig.audio.opens)
        assertEquals(1, rig.scheduled.size)
    }

    @Test
    fun withoutANetworkMicrophoneABusyOneIsNotTriedAgain() {
        val rig = Rig(busy = true)
        rig.audio.open()
        rig.router.follow(phone)
        assertEquals(AudioRoutePolicy.NO_MICROPHONE, rig.name)
        assertTrue(rig.scheduled.isEmpty())
        assertEquals(1, rig.audio.opens)
    }
}
