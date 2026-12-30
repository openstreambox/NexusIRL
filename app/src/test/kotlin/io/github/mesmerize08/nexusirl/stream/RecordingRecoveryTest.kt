package io.github.mesmerize08.nexusirl.stream

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingRecoveryTest {
    private class FakeStore(private val entries: List<PendingRecordingEntry>, private val sizes: Map<Long, Long?>) :
        PendingRecordingStore {
        val published = ArrayList<Long>()
        val deleted = ArrayList<Long>()

        override fun queryPending(): List<PendingRecordingEntry> = entries

        override fun trimAndInspectSize(id: Long): Long? = sizes[id]

        override fun publish(id: Long): Boolean {
            published.add(id)
            return true
        }

        override fun deleteEmpty(id: Long): Boolean {
            deleted.add(id)
            return true
        }
    }

    private val ownPkg = "io.github.mesmerize08.nexusirl"

    @Test
    fun recoversOwnPendingWithContentAndNeverDeletesContent() {
        val store = FakeStore(
            entries = listOf(
                PendingRecordingEntry(1L, ownPkg, "Movies/NexusIRL/", "NexusIRL_2026-12-30_01-00-00.mp4"),
                PendingRecordingEntry(2L, ownPkg, "Movies/NexusIRL", "NexusIRL_2026-12-30_01-05-00.mp4"),
                // Unreadable size (null) must still be published, never deleted.
                PendingRecordingEntry(3L, ownPkg, "Movies/NexusIRL/", "NexusIRL_2026-12-30_01-10-00.mp4"),
                // Confirmed 0-byte placeholder may be removed.
                PendingRecordingEntry(4L, ownPkg, "Movies/NexusIRL/", "NexusIRL_2026-12-30_01-15-00.mp4"),
            ),
            sizes = mapOf(
                1L to 4_200_000L,
                2L to 128L,
                3L to null,
                4L to 0L,
            ),
        )

        val count = RecordingRecovery.recover(store, ownPkg, activeRecordingId = null)

        assertEquals(3, count)
        assertEquals(listOf(1L, 2L, 3L), store.published)
        assertEquals(listOf(4L), store.deleted)
    }

    @Test
    fun ignoresOtherAppsOtherFoldersNonMp4AndActiveRecording() {
        val store = FakeStore(
            entries = listOf(
                PendingRecordingEntry(10L, "com.other.camera", "Movies/NexusIRL/", "other.mp4"),
                PendingRecordingEntry(11L, null, "Movies/NexusIRL/", "unknown_owner.mp4"),
                PendingRecordingEntry(12L, ownPkg, "Movies/Other/", "NexusIRL_a.mp4"),
                PendingRecordingEntry(13L, ownPkg, "Movies/NexusIRL/", "notes.txt"),
                PendingRecordingEntry(14L, ownPkg, "Movies/NexusIRL/", "NexusIRL_active.mp4"),
                PendingRecordingEntry(15L, ownPkg, "Movies/NexusIRL/", "NexusIRL_crashed.mp4"),
            ),
            sizes = mapOf(
                10L to 1000L,
                11L to 1000L,
                12L to 1000L,
                13L to 1000L,
                14L to 5000L,
                15L to 9000L,
            ),
        )

        val count = RecordingRecovery.recover(store, ownPkg, activeRecordingId = 14L)

        assertEquals(1, count)
        assertEquals(listOf(15L), store.published)
        assertEquals(emptyList(), store.deleted)
    }

    @Test
    fun recordingStartingDuringRecoveryIsSerializedOnCaptureControl() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val control = CaptureControl(executor = executor, main = { it.run() })
            val events = CopyOnWriteArrayList<String>()
            val inRecovery = CountDownLatch(1)
            val allowRecoveryFinish = CountDownLatch(1)
            val allDone = CountDownLatch(2)
            val openRanDuringRecovery = AtomicBoolean(false)
            val recoveryActive = AtomicBoolean(false)
            var activeId: Long? = null

            val liveEntries = CopyOnWriteArrayList<PendingRecordingEntry>().apply {
                add(PendingRecordingEntry(1L, ownPkg, "Movies/NexusIRL/", "leftover.mp4"))
            }
            val deletedIds = CopyOnWriteArrayList<Long>()
            val publishedIds = CopyOnWriteArrayList<Long>()
            val store = object : PendingRecordingStore {
                override fun queryPending() = liveEntries.toList()
                override fun trimAndInspectSize(id: Long) = if (id == 1L) 4096L else 0L
                override fun publish(id: Long): Boolean {
                    publishedIds.add(id)
                    return true
                }
                override fun deleteEmpty(id: Long): Boolean {
                    deletedIds.add(id)
                    return true
                }
            }

            // 1. Recovery starts on captureControl; while it runs, startRecording queues openRecording.
            control.post {
                recoveryActive.set(true)
                events.add("recover-start")
                inRecovery.countDown()
                allowRecoveryFinish.await(3, TimeUnit.SECONDS)
                RecordingRecovery.recover(store, ownPkg, activeRecordingId = activeId)
                events.add("recover-end")
                recoveryActive.set(false)
                allDone.countDown()
            }
            assertTrue(inRecovery.await(2, TimeUnit.SECONDS))

            // Queue openRecording while recovery is still mid-flight.
            control.run({
                if (recoveryActive.get()) openRanDuringRecovery.set(true)
                events.add("open")
                activeId = 2L
                liveEntries.add(PendingRecordingEntry(2L, ownPkg, "Movies/NexusIRL/", "brand_new_empty.mp4"))
                true
            }) {
                allDone.countDown()
            }

            allowRecoveryFinish.countDown()
            assertTrue(allDone.await(3, TimeUnit.SECONDS))

            assertFalse(openRanDuringRecovery.get(), "openRecording must wait for recovery on captureControl")
            assertEquals(listOf("recover-start", "recover-end", "open"), events)
            assertEquals(listOf(1L), publishedIds)
            assertEquals(emptyList(), deletedIds, "New recording #2 must never be deleted by recovery")

            // 2. If recovery runs AFTER openRecording (while recording #2 is active), activeId skips #2.
            val afterOpenDone = CountDownLatch(1)
            control.post {
                RecordingRecovery.recover(store, ownPkg, activeRecordingId = activeId)
                afterOpenDone.countDown()
            }
            assertTrue(afterOpenDone.await(2, TimeUnit.SECONDS))
            assertEquals(emptyList(), deletedIds, "Active recording #2 must be skipped even while 0 bytes")
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun publishFailureUnderEnospcLeavesPlayableFootagePendingAndDeletesOnlyEmpty() {
        // 1. Playable file fails publish (ENOSPC) -> MUST NOT delete; stays pending for retry.
        var deletedPlayable = false
        val enospcResult = RecordingRecovery.finalizeRecordingEntry(
            playable = true,
            hasPlayableOutput = true,
            stopTimedOut = false,
            failed = false,
            publish = { throw IOException("No space left on device") },
            deletePlaceholder = { deletedPlayable = true },
        )
        assertFalse(deletedPlayable, "Playable footage must NEVER be deleted when IS_PENDING=0 fails")
        assertEquals(RecordingResult.FAILED, enospcResult)

        // 2. Timed-out stop on hung storage -> MUST NOT delete; stays pending.
        var deletedTimedOut = false
        val timedOutResult = RecordingRecovery.finalizeRecordingEntry(
            playable = false,
            hasPlayableOutput = false,
            stopTimedOut = true,
            failed = true,
            publish = { false },
            deletePlaceholder = { deletedTimedOut = true },
        )
        assertFalse(deletedTimedOut, "Timed-out recording must stay pending, never deleted")
        assertEquals(RecordingResult.FAILED, timedOutResult)

        // 3. Confirmed empty recording (nothing recorded) -> empty placeholder IS deleted.
        var deletedEmpty = false
        val emptyResult = RecordingRecovery.finalizeRecordingEntry(
            playable = false,
            hasPlayableOutput = false,
            stopTimedOut = false,
            failed = false,
            publish = { false },
            deletePlaceholder = { deletedEmpty = true },
        )
        assertTrue(deletedEmpty, "Empty placeholder with no footage should be cleaned up")
        assertEquals(RecordingResult.NOTHING_RECORDED, emptyResult)
    }

    @Test
    fun inspectSizeConfirmsEofBeforeReturningZeroAndPwriteHandlesShortWrites() {
        // Stale FUSE fstat reports 0, but real pread sees 1 byte -> must NOT return 0!
        var statCalls = 0
        val staleSize = RecordingRecovery.inspectSizeWithConfirmedEof(
            fstatSize = {
                statCalls++
                0L
            },
            preadOneByte = { 1 },
        )
        assertTrue(staleSize >= 1L, "Stale 0-byte fstat with readable data must never return 0")
        assertEquals(2, statCalls)

        // Truly empty file: fstat == 0 AND pread == 0 -> confirmed 0L.
        val emptySize = RecordingRecovery.inspectSizeWithConfirmedEof(
            fstatSize = { 0L },
            preadOneByte = { 0 },
        )
        assertEquals(0L, emptySize)

        // pwriteAll loops over short writes (2 bytes at a time) until complete.
        val dest = ByteArray(10)
        val src = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        var calls = 0
        RecordingRecovery.pwriteAll(0L, src) { buf, off, len, pos ->
            calls++
            val chunk = minOf(len, 2)
            buf.copyInto(dest, destinationOffset = pos.toInt(), startIndex = off, endIndex = off + chunk)
            chunk
        }
        assertEquals(5, calls)
        assertContentEquals(src, dest)

        // Zero-byte pwrite throws IOException instead of silently truncating.
        assertFailsWith<IOException> {
            RecordingRecovery.pwriteAll(0L, src) { _, _, _, _ -> 0 }
        }
    }
}
