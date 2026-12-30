package io.github.mesmerize08.nexusirl.stream

import kotlin.test.Test
import kotlin.test.assertEquals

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
}
