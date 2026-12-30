package io.github.mesmerize08.nexusirl.stream

import android.content.Context
import android.util.Log
import io.github.mesmerize08.nexusirl.media.pipeline.Mp4Recorder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The gallery entries of recordings, from the moment one is created until it is published: those
 * of this process, and the leftovers of one that was killed.
 *
 * A repair reads a whole file and can take long on slow storage, so it has its own thread and
 * nothing waits for it. That is safe because it only touches what [repairLeftovers] listed, and
 * the list never holds an entry this process created.
 */
internal class RecordingFiles(private val store: PendingRecordingStore, private val ownPackageName: String) {
    /** Held while listing and while creating an entry, so a new recording is never seen half registered. */
    private val listing = Any()
    private val createdHere: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val repairStarted = AtomicBoolean(false)

    /** Creates the pending entry of a new recording; null when that failed. */
    fun create(displayName: String): Long? = synchronized(listing) {
        store.create(displayName)?.also { createdHere.add(it) }
    }

    /** Finishes and publishes what an earlier process left behind, once per process. Returns at once. */
    fun repairLeftovers() {
        if (!repairStarted.compareAndSet(false, true)) {
            return
        }
        thread(name = "recording-repair", isDaemon = true) {
            val leftovers = synchronized(listing) {
                RecordingRecovery.leftovers(store, ownPackageName).filter { it !in createdHere }
            }
            RecordingRecovery.repair(store, leftovers)
        }
    }

    /**
     * Stops [recorder] and publishes its entry [id]. When storage is stuck and the writer cannot
     * close the file in time, the entry stays pending and the result is
     * [RecordingResult.STILL_SAVING]; it is published once the writer is done, and [onSavedLater]
     * gets that result on the writer thread. If the app ends before that, the next start repairs it.
     */
    fun finish(id: Long, recorder: Mp4Recorder, onSavedLater: (RecordingResult) -> Unit): RecordingResult {
        recorder.stop()
        if (recorder.stopTimedOut) {
            recorder.whenClosed { onSavedLater(settle(id, recorder)) }
            return RecordingResult.STILL_SAVING
        }
        return settle(id, recorder)
    }

    /** Publishes or cleans up an entry whose file is closed. What cannot be published now stays for the next start. */
    private fun settle(id: Long, recorder: Mp4Recorder): RecordingResult {
        if (recorder.closedPlayable) {
            return when {
                !runCatching { store.publish(id) }.getOrDefault(false) -> RecordingResult.FAILED
                recorder.failed -> RecordingResult.CUT_SHORT
                else -> RecordingResult.SAVED
            }
        }
        val deleted = deleteIfEmpty(id)
        return if (deleted && !recorder.failed) RecordingResult.NOTHING_RECORDED else RecordingResult.FAILED
    }

    /**
     * Deletes the entry only after reading its file showed it to be empty: a write that failed may
     * still have left footage. Returns whether it was empty.
     */
    fun deleteIfEmpty(id: Long): Boolean {
        val size = runCatching { store.confirmedSize(id) }.getOrNull()
        if (size != 0L) {
            runCatching { Log.w(TAG, "Keeping unfinished recording $id for the next start (size=$size)") }
            return false
        }
        runCatching { store.deleteEmpty(id) }
        return true
    }

    companion object {
        private const val TAG = "RecordingFiles"

        fun inMediaStore(context: Context): RecordingFiles {
            val appContext = context.applicationContext
            return RecordingFiles(MediaStorePendingRecordingStore(appContext), appContext.packageName)
        }
    }
}
