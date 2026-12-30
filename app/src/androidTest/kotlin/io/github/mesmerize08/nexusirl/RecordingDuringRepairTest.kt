package io.github.mesmerize08.nexusirl

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentedMp4Writer
import io.github.mesmerize08.nexusirl.stream.MediaStorePendingRecordingStore
import io.github.mesmerize08.nexusirl.stream.PendingRecordingStore
import io.github.mesmerize08.nexusirl.stream.RecordingFiles
import io.github.mesmerize08.nexusirl.stream.RecordingResult
import io.github.mesmerize08.nexusirl.stream.StreamController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.channels.Channels
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Opens the app after a crash with a repair that takes long, as with an hour of footage on a slow
 * card, and records meanwhile: through the activity, the real camera and the real media store.
 */
@RunWith(AndroidJUnit4::class)
class RecordingDuringRepairTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val mediaStore = MediaStorePendingRecordingStore(context)

    private val repairStarted = CountDownLatch(1)
    private val continueRepair = CountDownLatch(1)
    private val created = CopyOnWriteArrayList<Long>()
    private val repaired = CopyOnWriteArrayList<Long>()
    private val leftBehind = CopyOnWriteArrayList<Long>()

    private val slowStore = object : PendingRecordingStore by mediaStore {
        override fun create(displayName: String): Long? = mediaStore.create(displayName)?.also { created.add(it) }

        override fun trimAndInspectSize(id: Long): Long? {
            repaired.add(id)
            repairStarted.countDown()
            continueRepair.await()
            return mediaStore.trimAndInspectSize(id)
        }
    }

    @Before
    fun grantPermissions() {
        listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).forEach {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, it)
        }
        instrumentation.runOnMainSync { StreamController.recordingFiles = RecordingFiles(slowStore, context.packageName) }
    }

    @After
    fun cleanUp() {
        continueRepair.countDown()
        instrumentation.runOnMainSync { StreamController.recordingFiles = null }
        (created + leftBehind).forEach { context.contentResolver.delete(fileUri(it), null, null) }
    }

    private fun uri(id: Long) = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)

    /** Once published, a recording without video is no longer found under its video address. */
    private fun fileUri(id: Long) = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), id)

    private fun fileSize(id: Long): Long? = context.contentResolver.openFileDescriptor(fileUri(id), "r")?.use { it.statSize }

    /** Sound of a recording that was killed in the middle of a fragment. Returns its id and complete length. */
    private fun leaveRecordingBehind(): Pair<Long, Long> {
        val bytes = ByteArrayOutputStream()
        val writer = FragmentedMp4Writer(Channels.newChannel(bytes))
        val track = writer.addAudioTrack(48000, 2, byteArrayOf(0x11, 0x90.toByte()))
        writer.start()
        for (frame in 0 until 200) {
            writer.writeSample(track, ByteArray(300), frame * 1024L * 1_000_000 / 48000, true)
        }
        val lastFragment = bytes.toString(Charsets.ISO_8859_1.name()).lastIndexOf("moof") - 4
        val cutOffFragment = bytes.toByteArray().copyOfRange(lastFragment, bytes.size() - 100)
        val id = checkNotNull(mediaStore.create("NexusIRL_leftover_${System.nanoTime()}.mp4"))
        leftBehind.add(id)
        checkNotNull(context.contentResolver.openOutputStream(uri(id), "w")).use {
            it.write(bytes.toByteArray())
            it.write(cutOffFragment)
        }
        return id to bytes.size().toLong()
    }

    private fun isPending(id: Long) = mediaStore.queryPending().any { it.id == id }

    private fun waitFor(what: String, seconds: Int, condition: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            assertTrue("Timed out waiting for: $what", System.nanoTime() < deadline)
            Thread.sleep(50)
        }
    }

    @Test
    fun recordingStartsAndStopsWhileALongRepairRuns() {
        val (leftover, completeLength) = leaveRecordingBehind()
        ActivityScenario.launch(MainActivity::class.java).use {
            assertTrue("The activity starts the repair", repairStarted.await(20, TimeUnit.SECONDS))

            val errors = CopyOnWriteArrayList<String>()
            instrumentation.runOnMainSync { StreamController.startRecording(context) { errors.add(it) } }
            waitFor("the new recording's file", 20) { created.isNotEmpty() }
            // A freshly started emulator can take many seconds to its first picture.
            waitFor("footage on storage", 40) { (mediaStore.confirmedSize(created.single()) ?: 0L) > 200_000L }
            val results = LinkedBlockingQueue<RecordingResult>()
            instrumentation.runOnMainSync { StreamController.stopRecording(context) { results.add(it) } }
            assertEquals(RecordingResult.SAVED, results.poll(20, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), errors.toList())
            val recording = created.single()
            assertTrue("Published while the repair still runs", !isPending(recording) && isPending(leftover))

            continueRepair.countDown()
            waitFor("the repaired leftover", 20) { !isPending(leftover) }
            assertTrue("The repair never touches the new recording", recording !in repaired)
            assertEquals("Only the cut-off fragment is gone", completeLength, fileSize(leftover))
        }
    }
}
