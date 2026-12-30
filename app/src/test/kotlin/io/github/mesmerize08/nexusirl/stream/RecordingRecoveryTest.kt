package io.github.mesmerize08.nexusirl.stream

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RecordingRecoveryTest {
    private class FakeStore(private val entries: List<PendingRecordingEntry>, private val sizes: Map<Long, Long?>) :
        PendingRecordingStore {
        val published = ArrayList<Long>()
        val deleted = ArrayList<Long>()

        override fun queryPending(): List<PendingRecordingEntry> = entries

        override fun create(displayName: String): Long? = null

        override fun trimAndInspectSize(id: Long): Long? = sizes[id]

        override fun confirmedSize(id: Long): Long? = sizes[id]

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

        val count = RecordingRecovery.repair(store, RecordingRecovery.leftovers(store, ownPkg))

        assertEquals(3, count)
        assertEquals(listOf(1L, 2L, 3L), store.published)
        assertEquals(listOf(4L), store.deleted)
    }

    @Test
    fun ignoresOtherAppsOtherFoldersAndNonMp4() {
        val store = FakeStore(
            entries = listOf(
                PendingRecordingEntry(10L, "com.other.camera", "Movies/NexusIRL/", "other.mp4"),
                PendingRecordingEntry(11L, null, "Movies/NexusIRL/", "unknown_owner.mp4"),
                PendingRecordingEntry(12L, ownPkg, "Movies/Other/", "NexusIRL_a.mp4"),
                PendingRecordingEntry(13L, ownPkg, "Movies/NexusIRL/", "notes.txt"),
                PendingRecordingEntry(15L, ownPkg, "Movies/NexusIRL/", "NexusIRL_crashed.mp4"),
            ),
            sizes = mapOf(
                10L to 1000L,
                11L to 1000L,
                12L to 1000L,
                13L to 1000L,
                15L to 9000L,
            ),
        )

        val count = RecordingRecovery.repair(store, RecordingRecovery.leftovers(store, ownPkg))

        assertEquals(1, count)
        assertEquals(listOf(15L), store.published)
        assertEquals(emptyList(), store.deleted)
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
