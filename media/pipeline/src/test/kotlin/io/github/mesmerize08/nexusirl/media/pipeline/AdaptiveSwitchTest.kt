package io.github.mesmerize08.nexusirl.media.pipeline

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsAudioConfig
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Switches of [AdaptiveVideoEncoder] with the real [SwitchableVideoSink] and encoders that do only
 * what the test tells them: headers in parts, late or never, requests ignored, calls that hang.
 */
class AdaptiveSwitchTest {
    private class ScriptedEncoder(settings: VideoEncoderSettings, val sink: MediaSink) : AdaptiveVideoEncoder.ManagedEncoder {
        override val info: VideoEncoderInfo? = null
        override val width = settings.width
        override val height = settings.height

        @Volatile
        override var currentBitrate = settings.bitrate
        override val appliedBitrate get() = currentBitrate
        override val stillPicture = false
        override val encodedFrames = 0L
        override val limitedFrames = 0L

        @Volatile
        override var onFrameTimestamp: ((Long) -> Unit)? = null

        val keyFrameRequests = AtomicInteger(0)

        override fun setBitrate(bitrate: Long) {
            currentBitrate = bitrate
        }

        /** Counted and otherwise ignored, as some encoders do. */
        override fun requestKeyFrame() {
            keyFrameRequests.incrementAndGet()
        }

        fun write(tag: String, ptsMs: Long, isSync: Boolean = false, before: ByteArray = byteArrayOf()) =
            sink.writeVideo(before + START_CODE + slice(isSync) + tag.encodeToByteArray(), pts(ptsMs), null, isSync)

        private fun slice(isSync: Boolean): ByteArray = byteArrayOf(if (isSync) 0x65 else 0x41, 0)
    }

    private class ScriptedHost(
        private val onCreate: (ScriptedEncoder) -> Unit = {},
        private val onAttach: (ScriptedEncoder) -> Boolean = { true },
        private val onStop: (ScriptedEncoder) -> Unit = {},
    ) : AdaptiveVideoEncoder.Host {
        override val cleanup = EncoderCleanup()
        val encoders = CopyOnWriteArrayList<ScriptedEncoder>()
        val attached = CopyOnWriteArrayList<ScriptedEncoder>()
        val live = AtomicInteger(0)
        val peakLive = AtomicInteger(0)

        override fun startInitial(settings: VideoEncoderSettings, sink: MediaSink) = create(settings, sink).also { attached += it }

        override fun createReplacement(settings: VideoEncoderSettings, sink: MediaSink) =
            cleanup.create("create", CALL_TIMEOUT_NANOS, { create(settings, sink).also(onCreate) }, { live.decrementAndGet() })

        override fun attach(encoder: AdaptiveVideoEncoder.ManagedEncoder): Boolean {
            val ok = onAttach(encoder as ScriptedEncoder)
            if (ok) {
                attached += encoder
            }
            return ok
        }

        override fun stop(encoder: AdaptiveVideoEncoder.ManagedEncoder): Boolean = cleanup.run("stop", CALL_TIMEOUT_NANOS) {
            attached.remove(encoder)
            onStop(encoder as ScriptedEncoder)
            live.decrementAndGet()
        }

        private fun create(settings: VideoEncoderSettings, sink: MediaSink): ScriptedEncoder {
            peakLive.accumulateAndGet(live.incrementAndGet(), ::maxOf)
            return ScriptedEncoder(settings, sink).also { encoders += it }
        }
    }

    /** What reaches the outputs, as text: "config vps1 sps1 pps1" or "old@33", key frames with "*". */
    private class Output : MediaSink {
        val events = CopyOnWriteArrayList<String>()

        @Volatile
        var onKeyFrame: (String) -> Unit = {}

        override fun setAudioConfig(config: MpegTsAudioConfig, sampleRate: Int) = Unit

        override fun writeAudio(frame: ByteArray, presentationTimeStamp: MediaTime) = Unit

        override fun setVideoConfig(config: MpegTsVideoConfig) {
            val sets = when (config) {
                is MpegTsVideoConfig.Avc -> listOf(config.sequenceParameterSet, config.pictureParameterSet)

                is MpegTsVideoConfig.Hevc ->
                    listOf(config.videoParameterSet, config.sequenceParameterSet, config.pictureParameterSet)
            }
            events += "config " + sets.joinToString(" ") { it?.drop(2)?.toByteArray()?.decodeToString() ?: "missing" }
        }

        override fun writeVideo(accessUnit: ByteArray, presentationTimeStamp: MediaTime, decodeTimeStamp: MediaTime?, isSync: Boolean) {
            val tag = accessUnit.decodeToString().takeLast(3)
            events += tag + "@" + presentationTimeStamp.value / 1_000 + if (isSync) "*" else ""
            if (isSync) {
                onKeyFrame(tag)
            }
        }
    }

    private class Switch(val hevc: Boolean = false, val host: ScriptedHost = ScriptedHost(), cutoverTimeoutMs: Long = 20_000) {
        val clock = FakeHostClock()
        val output = Output()
        val encoder = assertNotNull(
            AdaptiveVideoEncoder.startForTest(
                VideoEncoderSettings(1280, 720, 30, 3_000_000, hevc = hevc, adaptiveResolution = true),
                host,
                null,
                output,
                clock = clock,
                cutoverTimeoutMs = cutoverTimeoutMs,
            ),
        )
        val old = host.encoders.single()

        init {
            old.sink.setVideoConfig(config(hevc, 1))
            old.write("old", 0, isSync = true)
        }

        /** Lets the bitrate fall so far that 360p is chosen, and waits for the new encoder. */
        fun begin(): ScriptedEncoder {
            encoder.setBitrate(200_000)
            encoder.onFrameTimestamp(1_000_000_000)
            assertTrue(waitUntil { host.attached.size == 2 }, "no replacement attached")
            return host.encoders.last()
        }
    }

    private fun forBothCodecs(test: (Boolean) -> Unit) = listOf(false, true).forEach(test)

    @Test
    fun headersInPartsHandOverOnlyWhenComplete() = forBothCodecs { hevc ->
        val switch = Switch(hevc)
        val new = switch.begin()
        val parts = parts(hevc, 2)
        // A key frame after each part but the last: it cannot be decoded, so it must not go out.
        parts.dropLast(1).forEachIndexed { index, part ->
            new.sink.setVideoConfig(part)
            new.write("new", 10L + index * 10, isSync = true)
        }
        switch.old.write("old", 50)
        assertEquals(0, switch.encoder.switchCount.get())
        new.sink.setVideoConfig(parts.last())
        new.write("new", 60, isSync = false)
        new.write("new", 70, isSync = true)
        assertTrue(waitUntil { switch.encoder.switchCount.get() == 1 }, "no switch with complete headers")
        assertEquals(
            listOf(switch.configText(1), "old@0*", "old@50", switch.configText(2), "new@70*"),
            switch.output.events,
        )
        assertTrue(switch.encoder.stop())
    }

    @Test
    fun headersLongBeforeTheKeyFrameDoNotReachTheOutputs() = forBothCodecs { hevc ->
        val switch = Switch(hevc)
        val new = switch.begin()
        new.sink.setVideoConfig(config(hevc, 2))
        switch.old.write("old", 33)
        switch.clock.advanceMillis(300)
        assertTrue(waitUntil { switch.output.events.last() == "old@33" })
        assertEquals(listOf(switch.configText(1), "old@0*", "old@33"), switch.output.events)
        new.write("new", 66, isSync = true)
        assertEquals(listOf(switch.configText(2), "new@66*"), switch.output.events.takeLast(2))
        switch.encoder.stop()
    }

    @Test
    fun headersInsideTheKeyFrameAreEnough() = forBothCodecs { hevc ->
        val switch = Switch(hevc)
        val new = switch.begin()
        new.write("new", 33, isSync = true, before = inline(hevc, 2))
        assertTrue(waitUntil { switch.encoder.switchCount.get() == 1 }, "no switch with inline headers")
        assertEquals(listOf(switch.configText(1), "old@0*", switch.configText(2), "new@33*"), switch.output.events)
        switch.encoder.stop()
    }

    @Test
    fun headersThatNeverCompleteKeepTheOldEncoderLive() = forBothCodecs { hevc ->
        val switch = Switch(hevc, cutoverTimeoutMs = 300)
        val new = switch.begin()
        parts(hevc, 2).dropLast(1).forEach { new.sink.setVideoConfig(it) }
        new.write("new", 20, isSync = true)
        switch.old.write("old", 33)
        assertTrue(waitUntil { new !in switch.host.attached }, "the replacement was not given up")
        switch.old.write("old", 66)
        assertTrue(waitUntil { switch.output.events.size == 4 })
        assertEquals(listOf(switch.configText(1), "old@0*", "old@33", "old@66"), switch.output.events)
        assertEquals(0, switch.encoder.switchCount.get())
        assertEquals(VideoSize(1280, 720), switch.encoder.currentSize)

        // An encoder that cannot do it is not tried again, however long the stream runs.
        switch.clock.advanceMillis(1_000_000)
        switch.encoder.onFrameTimestamp(1_000_000_000_000)
        Thread.sleep(100)
        assertEquals(1, switch.host.encoders.count { it.height == 360 })
        switch.encoder.stop()
    }

    @Test
    fun firstStartWaitsForItsHeadersButNotForEver() = forBothCodecs { hevc ->
        fun start(): Pair<ScriptedHost, Output> {
            val host = ScriptedHost()
            val output = Output()
            val settings = VideoEncoderSettings(1280, 720, 30, 3_000_000, hevc = hevc, adaptiveResolution = true)
            assertNotNull(AdaptiveVideoEncoder.startForTest(settings, host, null, output))
            return host to output
        }
        val complete = (if (hevc) "config vps1 " else "config ") + "sps1 pps1"
        start().let { (host, output) ->
            parts(hevc, 1).forEach { host.encoders[0].sink.setVideoConfig(it) }
            host.encoders[0].write("old", 0, isSync = true)
            assertEquals(listOf(complete, "old@0*"), output.events)
        }
        start().let { (host, output) ->
            host.encoders[0].write("old", 0, isSync = true, before = inline(hevc, 1))
            assertEquals(listOf(complete, "old@0*"), output.events)
        }
        start().let { (host, output) ->
            host.encoders[0].sink.setVideoConfig(parts(hevc, 1).last())
            host.encoders[0].write("old", 0, isSync = true)
            assertEquals("old@0*", output.events.last(), "an unusual encoder must still give a stream")
        }
    }

    @Test
    fun ignoredKeyFrameRequestsPutTheSizeOffWithoutAFrozenPicture() {
        val switch = Switch(cutoverTimeoutMs = 600)
        val slow = switch.begin()
        slow.sink.setVideoConfig(config(false, 2))
        // Its only key frame takes longer than frames are held back for, and it ignores requests.
        for (frame in 1L..5L) {
            switch.old.write("old", frame * 33)
        }
        switch.clock.advanceMillis(250)
        assertTrue(waitUntil { switch.output.events.last() == "old@165" }, "the old encoder's picture froze")
        slow.write("new", 33, isSync = true)
        assertTrue(slow.keyFrameRequests.get() > 0)
        for (frame in 6L..8L) {
            switch.old.write("old", frame * 33)
            slow.write("new", frame * 33)
        }
        assertTrue(waitUntil { slow !in switch.host.attached })
        val expected = listOf("config sps1 pps1", "old@0*") + (1L..8L).map { "old@${it * 33}" }
        assertTrue(waitUntil { switch.output.events.size == expected.size })
        assertEquals(expected, switch.output.events)

        // Only the timing was wrong, so the size gets another chance, but not at once.
        switch.clock.advanceMillis(9_000)
        switch.encoder.onFrameTimestamp(10_000_000_000)
        Thread.sleep(100)
        assertEquals(1, switch.host.encoders.count { it.height == 360 })
        switch.clock.advanceMillis(2_000)
        switch.encoder.onFrameTimestamp(12_000_000_000)
        assertTrue(waitUntil { switch.host.encoders.count { it.height == 360 } == 2 }, "the size was ruled out for good")
        assertTrue(waitUntil { switch.host.attached.size == 2 })
        val next = switch.host.encoders.last()
        next.sink.setVideoConfig(config(false, 3))
        next.write("new", 12_000, isSync = true)
        assertTrue(waitUntil { switch.encoder.currentSize == VideoSize(640, 360) })
        switch.encoder.stop()
    }

    @Test
    fun requestsAndBitrateBetweenHandOverAndPublicationReachTheNewEncoder() {
        val switch = Switch()
        val new = switch.begin()
        var requests = 0
        var bitrate = 0L
        var published = true
        // Called while the hand-over is written: the new encoder is live, but not published yet.
        switch.output.onKeyFrame = {
            published = switch.encoder.currentSize != VideoSize(1280, 720)
            val before = new.keyFrameRequests.get()
            switch.encoder.requestKeyFrame()
            requests = new.keyFrameRequests.get() - before
            switch.encoder.setBitrate(420_000)
            bitrate = new.currentBitrate
        }
        new.sink.setVideoConfig(config(false, 2))
        new.write("new", 33, isSync = true)
        assertFalse(published, "the test must act before the publication")
        assertEquals(1, requests, "the key frame request must reach the encoder that is live now")
        assertEquals(420_000L, bitrate)
        assertTrue(waitUntil { switch.encoder.switchCount.get() == 1 })
        assertEquals(420_000L, new.currentBitrate, "publication must not bring the old bitrate back")
        assertEquals(420_000L, switch.encoder.currentBitrate)
        switch.encoder.stop()
    }

    @Test
    fun requestBeforeTheHandOverReachesBothEncoders() {
        val switch = Switch()
        val new = switch.begin()
        switch.encoder.requestKeyFrame()
        assertEquals(1, switch.old.keyFrameRequests.get())
        assertEquals(1, new.keyFrameRequests.get())
        switch.encoder.stop()
    }

    @Test
    fun noNewEncoderWhileAnOldOneStillWaitsForCleanup() {
        val release = CountDownLatch(1)
        val host = ScriptedHost(onStop = {
            if (it.height == 720) {
                release.await()
            }
        })
        val switch = Switch(host = host)
        val new = switch.begin()
        new.sink.setVideoConfig(config(false, 2))
        new.write("new", 33, isSync = true)
        assertTrue(waitUntil { host.cleanup.pending }, "the hanging release is not reported")

        switch.encoder.setBitrate(3_000_000)
        for (second in 10L..14L) {
            switch.encoder.onFrameTimestamp(second * 1_000_000_000)
            Thread.sleep(40)
        }
        assertEquals(2, host.encoders.size, "a third encoder while the first is still there")

        release.countDown()
        assertTrue(waitUntil { !host.cleanup.pending })
        assertTrue(
            waitUntil {
                switch.encoder.onFrameTimestamp(15_000_000_000)
                host.encoders.size == 3
            },
            "switching did not go on after the cleanup",
        )
        assertEquals(2, host.peakLive.get())
        switch.encoder.stop()
        assertTrue(waitUntil { host.live.get() == 0 })
    }

    @Test
    fun stopIsBoundedAndHonestWhateverHangs() {
        for (hanging in listOf("create", "attach", "stop")) {
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            fun hang(call: String) {
                if (call == hanging) {
                    reached.countDown()
                    release.await()
                }
            }
            val host = ScriptedHost(
                onCreate = { hang("create") },
                onAttach = {
                    hang("attach")
                    true
                },
                onStop = { hang("stop") },
            )
            val switch = Switch(host = host)
            switch.encoder.setBitrate(200_000)
            switch.encoder.onFrameTimestamp(1_000_000_000)
            assertTrue(if (hanging == "stop") waitUntil { host.attached.size == 2 } else reached.await(3, TimeUnit.SECONDS))

            val started = System.nanoTime()
            assertFalse(switch.encoder.stop(), "a hanging $hanging must be reported")
            val seconds = (System.nanoTime() - started) / 1e9
            assertTrue(seconds < 8, "stop() took $seconds s with a hanging $hanging")
            assertTrue(host.cleanup.pending)

            release.countDown()
            assertTrue(waitUntil { !host.cleanup.pending && host.live.get() == 0 }, "no late cleanup after a hanging $hanging")
            assertTrue(host.attached.isEmpty())
        }
    }

    @Test
    fun anAttachGivenUpOnThatStillHandsOverIsKept() {
        lateinit var output: MediaSink
        val host = ScriptedHost(onAttach = {
            // The GL thread attaches just as the wait for it ends, and the first picture is out.
            output = it.sink
            it.sink.setVideoConfig(config(false, 2))
            it.write("new", 33, isSync = true)
            false
        })
        val switch = Switch(host = host)
        switch.encoder.setBitrate(200_000)
        switch.encoder.onFrameTimestamp(1_000_000_000)
        assertTrue(waitUntil { switch.encoder.currentSize == VideoSize(640, 360) }, "the live encoder was thrown away")
        assertTrue(waitUntil { host.live.get() == 1 })
        assertNotNull(output)
        switch.encoder.stop()
        assertTrue(waitUntil { host.live.get() == 0 })
    }

    /** The GL thread reads the ruled out sizes while the switch thread adds to them. */
    @Test
    fun ruledOutSizesAreOnlyTouchedUnderTheLock() {
        val host = ScriptedHost(onCreate = { throw IllegalStateException("no such size") })
        val switch = Switch(host = host)
        fun field(name: String) = AdaptiveVideoEncoder::class.java.getDeclaredField(name).apply { isAccessible = true }
        val lock = field("stateLock").get(switch.encoder)
        val unlocked = AtomicInteger(0)
        val reads = AtomicInteger(0)
        val writes = AtomicInteger(0)
        val guarded = object : HashSet<VideoSize>() {
            override fun iterator(): MutableIterator<VideoSize> {
                reads.incrementAndGet()
                check()
                return super.iterator()
            }

            override fun add(element: VideoSize): Boolean {
                writes.incrementAndGet()
                check()
                return super.add(element)
            }

            private fun check() {
                if (!Thread.holdsLock(lock)) {
                    unlocked.incrementAndGet()
                }
            }
        }
        field("failedSizes").set(switch.encoder, guarded)
        switch.encoder.setBitrate(50_000)
        for (second in 1L..20L) {
            switch.encoder.onFrameTimestamp(second * 1_000_000_000)
            Thread.sleep(5)
        }
        assertTrue(reads.get() > 0 && writes.get() > 0, "the test did not reach the set")
        assertEquals(0, unlocked.get())
        switch.encoder.stop()
        assertNull(switch.encoder.info)
    }

    private companion object {
        const val CALL_TIMEOUT_NANOS = 300_000_000L
        val START_CODE = byteArrayOf(0, 0, 0, 1)

        fun pts(ms: Long) = MediaTime(ms * 1_000, 1_000_000)

        fun Switch.configText(id: Int) = (if (hevc) "config vps$id " else "config ") + "sps$id pps$id"

        /** Two header bytes (one is enough for H.264) and a name to recognize it by. */
        fun set(type: Int, name: String, hevc: Boolean): ByteArray =
            byteArrayOf(if (hevc) (type shl 1).toByte() else (0x60 or type).toByte(), 1) + name.encodeToByteArray()

        fun config(hevc: Boolean, id: Int): MpegTsVideoConfig = if (hevc) {
            MpegTsVideoConfig.Hevc(set(32, "vps$id", true), set(33, "sps$id", true), set(34, "pps$id", true))
        } else {
            MpegTsVideoConfig.Avc(set(7, "sps$id", false), set(8, "pps$id", false))
        }

        /** [config] one parameter set at a time. */
        fun parts(hevc: Boolean, id: Int): List<MpegTsVideoConfig> = when (val all = config(hevc, id)) {
            is MpegTsVideoConfig.Avc -> listOf(
                MpegTsVideoConfig.Avc(all.sequenceParameterSet, null),
                MpegTsVideoConfig.Avc(null, all.pictureParameterSet),
            )

            is MpegTsVideoConfig.Hevc -> listOf(
                MpegTsVideoConfig.Hevc(all.videoParameterSet, null, null),
                MpegTsVideoConfig.Hevc(null, all.sequenceParameterSet, null),
                MpegTsVideoConfig.Hevc(null, null, all.pictureParameterSet),
            )
        }

        /** [config] as it stands in front of a key frame. */
        fun inline(hevc: Boolean, id: Int): ByteArray = when (val all = config(hevc, id)) {
            is MpegTsVideoConfig.Avc -> listOf(all.sequenceParameterSet, all.pictureParameterSet)
            is MpegTsVideoConfig.Hevc -> listOf(all.videoParameterSet, all.sequenceParameterSet, all.pictureParameterSet)
        }.fold(byteArrayOf()) { unit, set -> unit + START_CODE + set!! }

        fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
            val end = System.nanoTime() + timeoutMs * 1_000_000
            while (!condition()) {
                if (System.nanoTime() > end) {
                    return false
                }
                Thread.sleep(5)
            }
            return true
        }
    }
}
