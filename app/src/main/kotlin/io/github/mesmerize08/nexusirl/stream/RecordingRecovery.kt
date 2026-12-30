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

/** One pending MediaStore video entry considered for crash recovery. */
internal data class PendingRecordingEntry(val id: Long, val ownerPackage: String?, val relativePath: String?, val displayName: String?)

/** Minimal storage abstraction so crash-recovery rules can be tested on the JVM. */
internal interface PendingRecordingStore {
    fun queryPending(): List<PendingRecordingEntry>

    /**
     * Trims any trailing incomplete fragment in place (when writable) and returns the actual byte
     * size on disk, or null if the file could not be inspected.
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
 * content (or whose size cannot be read) is never deleted.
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
                var actualSize = Os.fstat(fd).st_size
                if (actualSize == 0L) {
                    // Double-check with a real read before treating a file as empty (guards against stale FUSE attrs).
                    val probe = ByteArray(1)
                    if (Os.pread(fd, probe, 0, 1, 0L) > 0) {
                        actualSize = Os.fstat(fd).st_size.coerceAtLeast(1L)
                    }
                }
                if (actualSize > 0L) {
                    val readChannel = FileInputStream(fd).channel
                    val validLength = try {
                        FragmentedMp4TailRepair.findLastCompleteLength(readChannel)
                    } catch (e: Exception) {
                        null
                    }
                    if (validLength != null) {
                        var modified = false
                        if (validLength < actualSize) {
                            try {
                                Os.ftruncate(fd, validLength)
                                actualSize = validLength
                                modified = true
                            } catch (e: Exception) {
                                Log.w("RecordingRecovery", "Failed to trim trailing fragment on $uri", e)
                            }
                        }
                        try {
                            val patches = FragmentedMp4TailRepair.computeDurationPatches(readChannel, actualSize)
                            for (patch in patches) {
                                Os.pwrite(fd, patch.bytes, 0, patch.bytes.size, patch.offset)
                                modified = true
                            }
                        } catch (e: Exception) {
                            Log.w("RecordingRecovery", "Failed to patch recovered duration on $uri", e)
                        }
                        if (modified) {
                            runCatching { Os.fsync(fd) }
                        }
                    }
                }
                actualSize
            }
        }
        return try {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                Os.fstat(pfd.fileDescriptor).st_size
            }
        } catch (e: Exception) {
            null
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
