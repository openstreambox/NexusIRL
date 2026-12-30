package io.github.mesmerize08.nexusirl.stream

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.system.Os
import android.util.Log
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentedMp4TailRepair
import java.io.FileInputStream
import java.io.IOException

/** One pending MediaStore video entry considered for crash recovery. */
internal data class PendingRecordingEntry(val id: Long, val ownerPackage: String?, val relativePath: String?, val displayName: String?)

/** Minimal storage abstraction so crash-recovery rules can be tested on the JVM. */
internal interface PendingRecordingStore {
    fun queryPending(): List<PendingRecordingEntry>

    /**
     * Trims any trailing incomplete fragment in place (when writable) and returns the confirmed
     * byte size on disk (0 only after a real EOF read confirms zero readable bytes), or null if
     * the file could not be inspected.
     */
    fun trimAndInspectSize(id: Long): Long?

    /** Clears `IS_PENDING` so the recording appears in the gallery. */
    fun publish(id: Long): Boolean

    /** Removes a confirmed 0-byte placeholder entry. */
    fun deleteEmpty(id: Long): Boolean
}

/**
 * Finishes leftover `IS_PENDING` recordings created by this app in `Movies/NexusIRL` after a
 * crash, power loss, or hard kill.
 *
 * Only entries owned by this app are touched; an active recording is skipped; a file with any
 * content (or whose size cannot be confirmed empty via a real EOF read) is never deleted.
 */
object RecordingRecovery {
    private const val TAG = "RecordingRecovery"
    internal const val RELATIVE_PATH = "Movies/NexusIRL"

    fun recoverMediaStore(context: Context, activeRecordingId: Long? = null): Int {
        val appContext = context.applicationContext
        val store = MediaStorePendingRecordingStore(appContext)
        return recover(store, appContext.packageName, activeRecordingId)
    }

    internal fun recover(store: PendingRecordingStore, ownPackageName: String, activeRecordingId: Long? = null): Int {
        var recovered = 0
        val entries = try {
            store.queryPending()
        } catch (e: Exception) {
            return 0
        }
        for (entry in entries) {
            if (!isOwnRecording(entry, ownPackageName)) continue
            if (activeRecordingId != null && entry.id == activeRecordingId) continue
            val size = try {
                store.trimAndInspectSize(entry.id)
            } catch (e: Exception) {
                null
            }
            if (size == 0L) {
                runCatching { store.deleteEmpty(entry.id) }
            } else {
                // Never delete a file with content (or one whose size could not be confirmed empty).
                if (runCatching { store.publish(entry.id) }.getOrDefault(false)) {
                    recovered++
                }
            }
        }
        return recovered
    }

    /**
     * Confirms a file is genuinely empty before returning 0L: when `fstat` reports 0 (e.g. stale
     * Android 11+ FUSE attribute cache), performs a real 1-byte read at offset 0.
     */
    internal fun inspectSizeWithConfirmedEof(fstatSize: () -> Long, preadOneByte: () -> Int): Long {
        val size = fstatSize()
        if (size > 0L) return size
        return if (preadOneByte() > 0) fstatSize().coerceAtLeast(1L) else 0L
    }

    /** Writes all [bytes] at [offset], looping over short writes and throwing on zero/negative writes. */
    @Throws(IOException::class)
    internal fun pwriteAll(offset: Long, bytes: ByteArray, writeChunk: (ByteArray, Int, Int, Long) -> Int) {
        var written = 0
        while (written < bytes.size) {
            val n = writeChunk(bytes, written, bytes.size - written, offset + written)
            if (n <= 0) {
                throw IOException("Zero-byte pwrite at offset ${offset + written}")
            }
            written += n
        }
    }

    /**
     * Publishes a finished recording, leaving playable or timed-out footage pending for retry on
     * next app start if publication fails (e.g. ENOSPC) and deleting only confirmed unplayable
     * placeholders.
     */
    internal fun finalizeRecordingEntry(
        playable: Boolean,
        hasPlayableOutput: Boolean,
        stopTimedOut: Boolean,
        failed: Boolean,
        publish: () -> Boolean,
        deletePlaceholder: () -> Unit,
    ): RecordingResult {
        val keepPendingOnFailure = playable || hasPlayableOutput || stopTimedOut
        val published = playable &&
            try {
                publish()
            } catch (e: Exception) {
                false
            }
        if (!published && !keepPendingOnFailure) {
            try {
                deletePlaceholder()
            } catch (e: Exception) {
                // Best-effort cleanup of empty placeholder.
            }
        }
        return when {
            published && failed -> RecordingResult.CUT_SHORT
            published -> RecordingResult.SAVED
            failed || keepPendingOnFailure -> RecordingResult.FAILED
            else -> RecordingResult.NOTHING_RECORDED
        }
    }

    private fun isOwnRecording(entry: PendingRecordingEntry, ownPackageName: String): Boolean {
        if (entry.ownerPackage != ownPackageName) return false
        val path = entry.relativePath ?: return false
        if (path != RELATIVE_PATH && path != "$RELATIVE_PATH/") return false
        val name = entry.displayName ?: return false
        return name.endsWith(".mp4", ignoreCase = true)
    }
}

private class MediaStorePendingRecordingStore(context: Context) : PendingRecordingStore {
    private val resolver: ContentResolver = context.contentResolver
    private val packageName: String = context.packageName

    override fun queryPending(): List<PendingRecordingEntry> {
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.OWNER_PACKAGE_NAME,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.DISPLAY_NAME,
        )
        val pathClause = "(${MediaStore.Video.Media.RELATIVE_PATH} = ? OR ${MediaStore.Video.Media.RELATIVE_PATH} = ?)"
        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val args = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
                putString(
                    ContentResolver.QUERY_ARG_SQL_SELECTION,
                    "${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND $pathClause",
                )
                putStringArray(
                    ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                    arrayOf(packageName, "${RecordingRecovery.RELATIVE_PATH}/", RecordingRecovery.RELATIVE_PATH),
                )
            }
            resolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, args, null)
        } else {
            @Suppress("DEPRECATION") // Only API for pending entries on Android 10 (API 29).
            val uri = MediaStore.setIncludePending(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            resolver.query(
                uri,
                projection,
                "${MediaStore.Video.Media.IS_PENDING} = 1 AND ${MediaStore.Video.Media.OWNER_PACKAGE_NAME} = ? AND $pathClause",
                arrayOf(packageName, "${RecordingRecovery.RELATIVE_PATH}/", RecordingRecovery.RELATIVE_PATH),
                null,
            )
        }
        return cursor?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        PendingRecordingEntry(
                            id = c.getLong(0),
                            ownerPackage = c.getString(1),
                            relativePath = c.getString(2),
                            displayName = c.getString(3),
                        ),
                    )
                }
            }
        } ?: emptyList()
    }

    override fun trimAndInspectSize(id: Long): Long? {
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        val rw = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: Exception) {
            null
        }
        if (rw != null) {
            return rw.use { pfd ->
                val fd = pfd.fileDescriptor
                var actualSize = RecordingRecovery.inspectSizeWithConfirmedEof(
                    fstatSize = { Os.fstat(fd).st_size },
                    preadOneByte = { Os.pread(fd, ByteArray(1), 0, 1, 0L) },
                )
                if (actualSize > 0L) {
                    val readChannel = FileInputStream(fd).channel
                    val inspection = try {
                        FragmentedMp4TailRepair.inspect(readChannel)
                    } catch (e: Exception) {
                        null
                    }
                    when (inspection) {
                        is FragmentedMp4TailRepair.InspectResult.Malformed -> {
                            Log.w(
                                "RecordingRecovery",
                                "Leaving malformed MP4 unchanged ($uri at offset ${inspection.offset}: ${inspection.reason})",
                            )
                        }
                        is FragmentedMp4TailRepair.InspectResult.TruncatedTail -> {
                            var modified = false
                            if (inspection.validLength < actualSize) {
                                try {
                                    Os.ftruncate(fd, inspection.validLength)
                                    Os.fsync(fd)
                                    actualSize = inspection.validLength
                                    modified = true
                                } catch (e: Exception) {
                                    Log.w("RecordingRecovery", "Failed to trim trailing fragment on $uri", e)
                                }
                            }
                            applyDurationPatches(fd, readChannel, actualSize, uri, modified)
                        }
                        is FragmentedMp4TailRepair.InspectResult.Complete -> {
                            applyDurationPatches(fd, readChannel, inspection.validLength, uri, alreadyModified = false)
                        }
                        FragmentedMp4TailRepair.InspectResult.NoCompleteFragment, null -> Unit
                    }
                }
                actualSize
            }
        }
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val fd = pfd.fileDescriptor
                RecordingRecovery.inspectSizeWithConfirmedEof(
                    fstatSize = { Os.fstat(fd).st_size },
                    preadOneByte = { Os.pread(fd, ByteArray(1), 0, 1, 0L) },
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun applyDurationPatches(
        fd: java.io.FileDescriptor,
        readChannel: java.nio.channels.SeekableByteChannel,
        validLength: Long,
        uri: android.net.Uri,
        alreadyModified: Boolean,
    ) {
        var modified = alreadyModified
        try {
            val patches = FragmentedMp4TailRepair.computeDurationPatches(readChannel, validLength)
            for (patch in patches) {
                RecordingRecovery.pwriteAll(patch.offset, patch.bytes) { buf, off, len, pos ->
                    Os.pwrite(fd, buf, off, len, pos)
                }
                modified = true
                if (patch.syncAfter) {
                    Os.fsync(fd)
                }
            }
        } catch (e: Exception) {
            Log.w("RecordingRecovery", "Failed to patch recovered duration on $uri", e)
        }
        if (modified) {
            runCatching { Os.fsync(fd) }
        }
    }

    override fun publish(id: Long): Boolean {
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        return resolver.update(uri, values, null, null) > 0
    }

    override fun deleteEmpty(id: Long): Boolean {
        val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        return resolver.delete(uri, null, null) > 0
    }
}
