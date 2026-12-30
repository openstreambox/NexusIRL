package io.github.mesmerize08.nexusirl.media.pipeline.ingest

import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.AudioEncoderFormat
import io.github.mesmerize08.nexusirl.media.pipeline.AudioEncoderKey
import io.github.mesmerize08.nexusirl.media.pipeline.AudioPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.MediaSink
import io.github.mesmerize08.nexusirl.media.pipeline.MicrophoneRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The audio pipeline with a microphone that is slow to stop, busy or not allowed. */
@RunWith(AndroidJUnit4::class)
class AudioPipelineMicrophoneTest {
    private val cleanup = ArrayList<() -> Unit>()

    /** The PTS (nanoseconds) of every chunk queued to the encoder. */
    private val fed = CopyOnWriteArrayList<Long>()

    private object NoSink : MediaSink {
        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) {}

        override fun setVideoConfig(config: MpegTsVideoConfig) {}

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) {}

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {}
    }

    /**
     * Delivers a chunk every 21 ms. With [stuck] the first read lasts until that opens, whatever
     * [stop] does, and [ahead] shifts its times, so its chunks can be told apart.
     */
    private class FakeRecorder(
        private val records: Boolean = true,
        private val stuck: CountDownLatch? = null,
        private val ahead: Long = 0,
    ) : MicrophoneRecorder {
        val reading = CountDownLatch(1)
        val reads = AtomicInteger()
        val releases = AtomicInteger()

        @Volatile
        var stoppedAt = 0L

        @Volatile
        var releasedWhileReading = false

        @Volatile
        private var inRead = false

        override val isRecording: Boolean get() = records

        override fun start() {}

        override fun read(pcm: ShortArray): Int {
            inRead = true
            reads.incrementAndGet()
            reading.countDown()
            if (stuck != null) stuck.await() else Thread.sleep(21)
            inRead = false
            return pcm.size
        }

        override fun readTimestamp(timestamp: AudioTimestamp): Boolean {
            timestamp.framePosition = (reads.get() - 1) * 1024L
            timestamp.nanoTime = System.nanoTime() - 21_000_000 + ahead
            return true
        }

        override fun setPreferredDevice(device: AudioDeviceInfo?) {}

        override fun stop() {
            if (stoppedAt == 0L) stoppedAt = System.nanoTime()
        }

        override fun release() {
            releasedWhileReading = releasedWhileReading || inRead
            releases.incrementAndGet()
        }
    }

    @Before
    fun setUp() = assumeTrue("no AAC encoder", AacTestEncoder.has())

    @After
    fun tearDown() = cleanup.asReversed().forEach { it() }

    private fun pipeline(): AudioPipeline {
        val pipeline = AudioPipeline()
        cleanup += { pipeline.stop() }
        pipeline.encoderInputListener = { _, ptsNanos, _ -> fed += ptsNanos }
        pipeline.addEncoder(AAC, NoSink)
        return pipeline
    }

    private fun threads(name: String) = Thread.getAllStackTraces().keys.filter { it.name == name && it.isAlive }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000
        while (!condition()) {
            assertTrue("timed out: $what", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    private fun assertStillFed() {
        val before = fed.size
        waitUntil("chunks still arrive") { fed.size >= before + 5 }
    }

    @Test
    fun aReadThatOutlivesTheStopNeitherFeedsNorRunsOnAfterTheNextStart() {
        val unblock = CountDownLatch(1)
        cleanup += { unblock.countDown() }
        val slow = FakeRecorder(stuck = unblock, ahead = HOUR)
        val next = FakeRecorder()
        val recorders = ArrayDeque(listOf(slow, next))
        val pipeline = pipeline()
        pipeline.openRecorder = { recorders.removeFirst() }
        pipeline.start()
        assertTrue(slow.reading.await(3, TimeUnit.SECONDS))

        val stopping = System.nanoTime()
        pipeline.stop()
        assertTrue("the recorder was never stopped", slow.stoppedAt != 0L)
        val stoppedAfter = (slow.stoppedAt - stopping) / 1_000_000
        assertTrue("the recorder was stopped after $stoppedAfter ms, not before the wait", stoppedAfter < 500)
        assertEquals("released while its thread was in a read", 0, slow.releases.get())

        pipeline.addEncoder(AAC, NoSink)
        pipeline.start()
        waitUntil("the second microphone is read") { next.reads.get() >= 3 }
        unblock.countDown()
        waitUntil("the first microphone is released") { slow.releases.get() == 1 }
        waitUntil("one capture thread is left") { threads("audio-capture").size == 1 }
        assertStillFed()
        assertEquals("the old thread read on", 1, slow.reads.get())
        assertEquals(1, slow.releases.get())
        assertFalse(slow.releasedWhileReading)
        val limit = System.nanoTime() + HOUR / 2
        assertTrue("a chunk of the old microphone was sent", fed.none { it > limit })

        pipeline.stop()
        assertEquals(1, next.releases.get())
        assertFalse(next.releasedWhileReading)
        assertTrue(threads("audio-capture").isEmpty())
    }

    @Test
    fun aSilenceThreadThatOutlivesTheStopEndsInsteadOfRunningBesideTheNextOne() {
        val unblock = CountDownLatch(1)
        cleanup += { unblock.countDown() }
        val waiting = CountDownLatch(1)
        val slow = AtomicReference<Thread>()
        val pipeline = pipeline()
        pipeline.openRecorder = { null }
        pipeline.silenceWait = { nanos ->
            if (slow.compareAndSet(null, Thread.currentThread())) {
                waiting.countDown()
                unblock.await()
            } else {
                Thread.sleep(nanos / 1_000_000)
            }
        }
        pipeline.start()
        assertTrue(waiting.await(3, TimeUnit.SECONDS))
        pipeline.stop()

        pipeline.addEncoder(AAC, NoSink)
        pipeline.start()
        waitUntil("the second silence loop runs") { fed.size >= 3 }
        unblock.countDown()
        waitUntil("the first silence loop ends") { !slow.get().isAlive }
        assertEquals(1, threads("audio-silence").size)
        assertStillFed()
        pipeline.stop()
        assertTrue(threads("audio-silence").isEmpty())
    }

    @Test
    fun aBusyMicrophoneAfterANetworkOneGivesSilenceUntilARetryOpensIt() {
        val opened = CopyOnWriteArrayList<FakeRecorder>()
        var open: () -> FakeRecorder? = { FakeRecorder(records = false) }
        val pipeline = pipeline()
        pipeline.openRecorder = { open()?.also { opened += it } }
        pipeline.start(openMicrophone = false)
        pipeline.useIngestSilence()
        assertFalse("nothing to try while a network microphone is selected", pipeline.retryHardwareMicrophone())
        assertTrue(opened.isEmpty())

        // Opens but does not record: another app has it.
        pipeline.useIngestAudio(null, videoDelayNanos = 0)
        assertFalse(pipeline.microphoneAvailable)
        assertFalse(pipeline.isHardwareMicrophoneOpen)
        assertStillFed()
        assertFalse(pipeline.retryHardwareMicrophone())
        assertEquals("every failed try gives its recorder back", listOf(1, 1), opened.map { it.releases.get() })

        // Not allowed: does not open at all.
        open = { null }
        assertFalse(pipeline.retryHardwareMicrophone())
        assertFalse(pipeline.microphoneAvailable)
        assertStillFed()

        open = { FakeRecorder() }
        assertTrue(pipeline.retryHardwareMicrophone())
        assertTrue(pipeline.microphoneAvailable)
        assertTrue(pipeline.isHardwareMicrophoneOpen)
        assertTrue("silence still runs beside the microphone", threads("audio-silence").isEmpty())
        assertStillFed()
        assertTrue("an open microphone is not opened again", pipeline.retryHardwareMicrophone())
        assertEquals(3, opened.size)
    }

    /** Without a network microphone nothing changes: what opens is used, recording or not. */
    @Test
    fun theFirstStartDoesNotAskWhetherTheMicrophoneRecords() {
        val recorder = FakeRecorder(records = false)
        val pipeline = pipeline()
        pipeline.openRecorder = { recorder }
        pipeline.start()
        assertTrue(pipeline.isHardwareMicrophoneOpen)
        assertTrue(pipeline.microphoneAvailable)
        assertStillFed()
    }

    private companion object {
        const val HOUR = 3_600_000_000_000L
        val AAC = AudioEncoderKey(AudioEncoderFormat.AAC, 128_000)
    }
}
