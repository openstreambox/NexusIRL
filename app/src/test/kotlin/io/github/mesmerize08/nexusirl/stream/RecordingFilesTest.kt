package io.github.mesmerize08.nexusirl.stream

import io.github.mesmerize08.nexusirl.core.clock.MediaTime
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentedMp4Writer
import io.github.mesmerize08.nexusirl.media.mux.mp4.Mp4VideoCodec
import io.github.mesmerize08.nexusirl.media.mux.ts.MpegTsVideoConfig
import io.github.mesmerize08.nexusirl.media.pipeline.Mp4Muxer
import io.github.mesmerize08.nexusirl.media.pipeline.Mp4Recorder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Recordings from creating the entry to publishing it, with the real recorder and file writer on files that hang or fail. */
@Timeout(20)
class RecordingFilesTest {
    @TempDir
    lateinit var directory: File

    private val ownPackage = "io.github.mesmerize08.nexusirl"

    /** Pending entries over files in [directory]; what happens to them is in [events]. */
    private inner class FileStore : PendingRecordingStore {
        val pending = ConcurrentHashMap<Long, String>()
        val events: MutableList<String> = Collections.synchronizedList(ArrayList<String>())
        val repairing = CountDownLatch(1)

        @Volatile
        var continueRepair = CountDownLatch(0)

        @Volatile
        var continueCreate = CountDownLatch(0)
        val inserted = CountDownLatch(1)
        var failPublish = false
        private val ids = AtomicLong()

        fun file(id: Long) = File(directory, "$id.mp4")

        override fun create(displayName: String): Long? {
            val id = ids.incrementAndGet()
            file(id).createNewFile()
            pending[id] = displayName
            inserted.countDown()
            continueCreate.await(10, TimeUnit.SECONDS)
            return id
        }

        override fun queryPending() =
            pending.map { (id, name) -> PendingRecordingEntry(id, ownPackage, "${RecordingRecovery.RELATIVE_PATH}/", name) }

        override fun trimAndInspectSize(id: Long): Long? {
            events.add("repair $id")
            repairing.countDown()
            continueRepair.await(10, TimeUnit.SECONDS)
            return confirmedSize(id)
        }

        override fun confirmedSize(id: Long): Long? = file(id).length()

        override fun publish(id: Long): Boolean {
            if (failPublish) {
                throw IOException("No space left on device")
            }
            events.add("publish $id")
            return pending.remove(id) != null
        }

        override fun deleteEmpty(id: Long): Boolean {
            events.add("delete $id")
            return pending.remove(id) != null && file(id).delete()
        }

        /** An entry of a process that was killed while recording. */
        fun leaveBehind(): Long = assertNotNull(create("old.mp4")).also { file(it).writeBytes(ByteArray(5000)) }
    }

    /** Storage that hangs or fails once [bytes] are written; then truncating fails too. */
    private class Storage(file: File, private val bytes: Long, private val hang: CountDownLatch?) : SeekableByteChannel {
        private val channel = FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)
        val reached = CountDownLatch(1)

        override fun write(source: ByteBuffer): Int {
            val room = bytes - channel.position()
            if (room >= source.remaining() || (hang != null && hang.count == 0L)) {
                return channel.write(source)
            }
            reached.countDown()
            if (hang == null) {
                if (room > 0) {
                    source.limit(source.position() + room.toInt())
                    return channel.write(source)
                }
                throw IOException("I/O error")
            }
            hang.await(10, TimeUnit.SECONDS)
            return channel.write(source)
        }

        override fun truncate(size: Long): SeekableByteChannel {
            if (hang == null) {
                throw IOException("I/O error")
            }
            channel.truncate(size)
            return this
        }

        override fun read(target: ByteBuffer): Int = channel.read(target)
        override fun position(): Long = channel.position()
        override fun position(newPosition: Long): SeekableByteChannel = apply { channel.position(newPosition) }
        override fun size(): Long = channel.size()
        override fun isOpen(): Boolean = channel.isOpen
        override fun close() = channel.close()
    }

    private class FileMuxer(private val storage: Storage) : Mp4Muxer {
        private val writer = FragmentedMp4Writer(storage)
        override val hasPlayableOutput: Boolean
            get() = writer.hasPlayableOutput

        override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>) =
            writer.addVideoTrack(Mp4VideoCodec.AVC, width, height, listOf(SPS), listOf(PPS))
        override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray) =
            writer.addAudioTrack(sampleRate, channels, audioSpecificConfig)
        override fun start() = writer.start()
        override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) =
            writer.writeSample(track, data, presentationUs, isKeyFrame)
        override fun stop() = writer.stop()
        override fun release() = storage.close()
    }

    private val hangs = ArrayList<CountDownLatch>()

    @AfterEach
    fun releaseThreads() = hangs.forEach { it.countDown() }

    private fun latch() = CountDownLatch(1).also { hangs.add(it) }

    /** A recorder that was given [seconds] of video. */
    private fun record(storage: Storage, seconds: Int = 5): Mp4Recorder {
        val recorder = Mp4Recorder(FileMuxer(storage), 1280, 720, stopTimeoutMs = 300L)
        recorder.setNoAudio()
        recorder.setVideoConfig(MpegTsVideoConfig.Avc(SPS, PPS))
        for (frame in 0 until seconds * 30) {
            recorder.writeVideo(ByteArray(1000), MediaTime(frame.toLong(), 30), null, frame % 60 == 0)
        }
        return recorder
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for: $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun fileOfAStuckWriterStaysPendingUntilTheWriterClosedIt() {
        val store = FileStore()
        val files = RecordingFiles(store, ownPackage)
        val id = assertNotNull(files.create("new.mp4"))
        val hang = latch()
        val storage = Storage(store.file(id), bytes = 70_000 + 65_536, hang)
        val recorder = record(storage)
        assertTrue(storage.reached.await(5, TimeUnit.SECONDS))
        waitFor("footage before storage hangs") { recorder.hasPlayableOutput }

        val later = LinkedBlockingQueue<RecordingResult>()
        assertEquals(RecordingResult.STILL_SAVING, files.finish(id, recorder) { later.add(it) })
        // The app's screen opens again meanwhile: the file is no leftover either.
        val old = store.leaveBehind()
        files.repairLeftovers()
        waitFor("the leftover") { "publish $old" in store.events }
        assertNull(later.poll(200, TimeUnit.MILLISECONDS))
        assertEquals(listOf("repair $old", "publish $old"), store.events.toList())
        assertTrue(store.pending.containsKey(id))

        hang.countDown()
        assertEquals(RecordingResult.SAVED, later.poll(5, TimeUnit.SECONDS))
        assertEquals("publish $id", store.events.last())
        assertFalse(storage.isOpen, "Published only after the file is closed")
        assertEquals(150, recorder.videoFrames)
        assertTrue(store.file(id).length() > 150_000)
    }

    @Test
    fun fileOfAStuckWriterIsRepairedAtTheNextStartIfTheAppEndsBefore() {
        val store = FileStore()
        val files = RecordingFiles(store, ownPackage)
        val id = assertNotNull(files.create("new.mp4"))
        val storage = Storage(store.file(id), bytes = 70_000 + 65_536, latch())
        val recorder = record(storage)
        assertTrue(storage.reached.await(5, TimeUnit.SECONDS))
        assertEquals(RecordingResult.STILL_SAVING, files.finish(id, recorder) {})

        RecordingFiles(store, ownPackage).repairLeftovers()
        waitFor("repair at the next start") { "publish $id" in store.events }
        assertEquals(listOf("repair $id", "publish $id"), store.events.toList())
    }

    @Test
    fun recordingStartsAndStopsWhileARepairIsRunningAndIsNotTouchedByIt() {
        val store = FileStore()
        store.continueRepair = latch()
        val old = store.leaveBehind()
        val older = store.leaveBehind()
        val files = RecordingFiles(store, ownPackage)
        files.repairLeftovers()
        assertTrue(store.repairing.await(5, TimeUnit.SECONDS))

        // On this thread, as capture control does it: a wait for the repair would never end here.
        val id = assertNotNull(files.create("new.mp4"))
        assertEquals(RecordingResult.SAVED, files.finish(id, record(Storage(store.file(id), Long.MAX_VALUE, null))) {})
        val unfinished = assertNotNull(files.create("newer.mp4"))
        assertEquals(1, store.events.count { it.startsWith("repair") })

        store.continueRepair.countDown()
        waitFor("both leftovers") { "publish $old" in store.events && "publish $older" in store.events }
        assertEquals(setOf("repair $old", "repair $older"), store.events.filter { it.startsWith("repair") }.toSet())
        assertEquals(setOf(unfinished), store.pending.keys.toSet())
    }

    @Test
    fun recordingCreatedWhileLeftoversAreListedIsNoLeftover() {
        val store = FileStore()
        val old = store.leaveBehind()
        val files = RecordingFiles(store, ownPackage)
        // The entry shows in the media store before its id is known here.
        store.continueCreate = latch()
        val creating = thread { files.create("new.mp4") }
        waitFor("the new entry") { store.pending.size == 2 }
        files.repairLeftovers()
        Thread.sleep(100)
        store.continueCreate.countDown()
        creating.join(5000)
        waitFor("the leftover") { "publish $old" in store.events }
        Thread.sleep(50)
        assertEquals(listOf("repair $old", "publish $old"), store.events.toList())
    }

    @Test
    fun footageLeftByAFailedFirstWriteAndRollbackIsKept() {
        val store = FileStore()
        val files = RecordingFiles(store, ownPackage)
        val id = assertNotNull(files.create("new.mp4"))
        // Fails in the middle of the first fragment, and cannot be cut back either.
        val recorder = record(Storage(store.file(id), bytes = 80_000, hang = null))
        assertEquals(RecordingResult.FAILED, files.finish(id, recorder) {})
        assertFalse(recorder.hasPlayableOutput)
        assertEquals(80_000, store.file(id).length())
        assertEquals(emptyList(), store.events.toList())

        RecordingFiles(store, ownPackage).repairLeftovers()
        waitFor("publishing at the next start") { "publish $id" in store.events }
    }

    @Test
    fun entryWithoutAnyFootageIsDeleted() {
        val store = FileStore()
        val files = RecordingFiles(store, ownPackage)
        val id = assertNotNull(files.create("new.mp4"))
        val recorder = record(Storage(store.file(id), Long.MAX_VALUE, null), seconds = 0)
        assertEquals(RecordingResult.NOTHING_RECORDED, files.finish(id, recorder) {})
        assertEquals(listOf("delete $id"), store.events.toList())
    }

    @Test
    fun recordingThatCannotBePublishedStaysPending() {
        val store = FileStore()
        store.failPublish = true
        val files = RecordingFiles(store, ownPackage)
        val id = assertNotNull(files.create("new.mp4"))
        assertEquals(RecordingResult.FAILED, files.finish(id, record(Storage(store.file(id), Long.MAX_VALUE, null))) {})
        assertEquals(emptyList(), store.events.toList())
        assertTrue(store.pending.containsKey(id))
    }

    private companion object {
        val SPS = byteArrayOf(0x67, 0x42, 0x00, 0x1F)
        val PPS = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    }
}
