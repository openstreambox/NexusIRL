package io.github.mesmerize08.nexusirl.media.mux.mp4

import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Feeds the writer with thousands of random but possible recordings and checks what a player would read.
 * Every case follows from its number alone, so a failure can be repeated.
 */
class FragmentedMp4WriterRandomTest {
    /** One call of the writer. The times of a recording start at [START_US]. */
    private data class Sample(val isPicture: Boolean, val us: Long, val key: Boolean, val bytes: Int) {
        override fun toString(): String {
            val kind = when {
                !isPicture -> "S"
                key -> "K"
                else -> "P"
            }
            return "$kind${(us - START_US) / 1_000.0}/$bytes"
        }
    }

    private class Recording(val codec: Mp4VideoCodec, val hasSound: Boolean, val maxPendingBytes: Long, val samples: List<Sample>)

    @Test
    fun everyRecordingIsWrittenOnceInOrderAndInTime() {
        val failures = (0 until CASES).mapNotNull { seed -> firstFault(recording(seed))?.let { seed to it } }
        val (seed, fault) = failures.firstOrNull() ?: return
        val full = recording(seed)
        val short = shorten(full)
        val kinds = failures.groupingBy { it.second.removePrefix("Before stop: ").split(" ").take(2).joinToString(" ") }.eachCount()
        fail(
            "${failures.size} of $CASES recordings are wrong: $kinds\n" +
                "Seed $seed, ${full.codec}, limit ${full.maxPendingBytes} bytes: $fault\n" +
                "Shortened to ${short.samples.size} samples (K keyframe, P picture, S sound, ms/bytes): ${firstFault(short)}\n" +
                short.samples.joinToString(" "),
        )
    }

    /** Leaves out samples as long as the recording stays wrong. Without a picture the order of the others is still possible. */
    private fun shorten(recording: Recording): Recording {
        var best = recording
        var step = best.samples.size / 2
        while (step > 0) {
            var from = 0
            while (from < best.samples.size) {
                val rest = best.samples.filterIndexed { i, _ -> i < from || i >= from + step }
                val firstPicture = rest.firstOrNull { it.isPicture }
                val shorter = Recording(best.codec, best.hasSound, best.maxPendingBytes, rest)
                if ((firstPicture == null || firstPicture.key) && firstFault(shorter) != null) best = shorter else from += step
            }
            step /= 2
        }
        return best
    }

    private fun recording(seed: Int): Recording {
        val random = Random(seed)
        val codec = Mp4VideoCodec.entries.random(random)
        val pictures = pictures(random, codec)
        val firstPictureUs = pictures.first().second.us
        val hasSound = random.nextInt(5) > 0
        // Sound may pause at any time, or together with the pictures.
        val endUs = pictures.maxOf { it.first }
        val pauseUs = random.nextLong(firstPictureUs, endUs + 1L)
        val pause = when (random.nextInt(4)) {
            0 -> pauseUs..pauseUs + random.nextLong(3_000_000L)
            1 -> pictures.map { it.second.us }.sorted().zipWithNext().maxByOrNull { (a, b) -> b - a }?.let { (a, b) -> a + 50_000L..b }
            else -> null
        }
        val sound = if (hasSound) sound(random, firstPictureUs, endUs, pause ?: LongRange.EMPTY) else emptyList()
        // The first picture comes before the sound from the same time on.
        val merged = (pictures + sound).sortedBy { it.first }.map { it.second }
        val end = if (random.nextInt(3) == 0) random.nextInt(1, merged.size + 1) else merged.size
        val limit = if (random.nextInt(5) == 0) random.nextLong(3_000L, 40_000L) else FragmentedMp4Writer.DEFAULT_MAX_PENDING_FRAGMENT_BYTES
        return Recording(codec, hasSound, limit, merged.take(end))
    }

    /** Pictures in the order an encoder sends them, each with the time at which it arrives. */
    private fun pictures(random: Random, codec: Mp4VideoCodec): List<Pair<Long, Sample>> {
        val intervalUs = listOf(16_667L, 33_333L, 40_000L).random(random)
        val between = if (random.nextBoolean()) 0 else random.nextInt(1, 4)
        val pyramid = random.nextBoolean()
        val openGroups = random.nextBoolean()
        val groupUs = if (random.nextInt(3) == 0) Long.MAX_VALUE else random.nextLong(300_000L, 5_000_000L)
        val count = random.nextInt(1, 400)
        val lossy = random.nextInt(3) == 0
        val gapAt = List(random.nextInt(3)) { random.nextInt(count) }

        val shownUs = ArrayList<Long>()
        var us = START_US
        for (i in 0 until count) {
            if (i == 0 || !lossy || random.nextInt(10) > 0) shownUs.add(us + random.nextLong(-2_000L, 2_000L).coerceAtLeast(START_US - us))
            us += intervalUs + if (i in gapAt) random.nextLong(100_000L, 12_000_000L) else 0L
        }

        val sent = ArrayList<Sample>()
        fun send(i: Int, key: Boolean = false) = sent.add(Sample(true, shownUs[i], key, 10 + random.nextInt(if (key) 2_000 else 300)))
        fun sendBetween(from: Int, until: Int) {
            if (from >= until) return
            val first = if (pyramid) (from + until) / 2 else from
            send(first)
            sendBetween(from, first)
            sendBetween(first + 1, until)
        }
        send(0, key = true)
        var lastKeyUs = shownUs[0]
        var next = 1
        while (next < shownUs.size) {
            var anchor = minOf(next + between, shownUs.lastIndex)
            val keyAt = (next..anchor).firstOrNull { shownUs[it] - lastKeyUs >= groupUs || random.nextInt(200) == 0 }
            // A closed group ends with a picture that needs none of the next group.
            if (keyAt != null) anchor = if (openGroups || keyAt == next) keyAt else keyAt - 1
            val isKey = anchor == keyAt
            if (isKey) lastKeyUs = shownUs[anchor]
            // Android does not mark the first picture of an open H.264 group as a keyframe.
            send(anchor, key = isKey && (codec == Mp4VideoCodec.HEVC || anchor == next))
            sendBetween(next, anchor)
            next = anchor + 1
        }

        // The encoder may stop for a while anywhere, also between a picture and those shown before it.
        val delayUs = random.nextLong(0L, 300_000L)
        val stallAt = List(random.nextInt(4)) { random.nextInt(sent.size) }
        var arrivesUs = 0L
        return sent.mapIndexed { i, sample ->
            arrivesUs = maxOf(arrivesUs, sample.us + if (i == 0) 0L else delayUs)
            if (i > 0 && i in stallAt) arrivesUs += random.nextLong(200_000L, 6_000_000L)
            arrivesUs to sample
        }
    }

    private fun sound(random: Random, firstPictureUs: Long, endUs: Long, pause: LongRange): List<Pair<Long, Sample>> {
        val bytes = random.nextInt(10, 400)
        val startUs = firstPictureUs + if (random.nextInt(3) == 0) random.nextLong(-2_500_000L, 2_500_000L) else random.nextLong(30_000L)
        val endsEarly = random.nextInt(5) == 0
        val untilUs = if (endsEarly) {
            random.nextLong(startUs, maxOf(startUs, endUs) + 1L)
        } else {
            endUs + random.nextLong(2_000_000L)
        }
        return generateSequence(0L) { it + 1L }
            .map { startUs + it * 1_024_000L / 48L }
            .takeWhile { it <= untilUs }
            .filter { it !in pause }
            .map { it + 1L to Sample(false, it, true, bytes) }
            .toList()
    }

    /** Writes the recording. Returns what is wrong with the file, or null. */
    private fun firstFault(recording: Recording): String? = try {
        val file = MemoryChannel()
        val written = ArrayList<ByteArray>()
        val writer = FragmentedMp4Writer(
            file,
            syncOnFlush = false,
            maxPendingFragmentBytes = recording.maxPendingBytes,
            onSegmentWritten = { isInit, bytes -> if (!isInit) written.add(bytes) },
        )
        val video = if (recording.codec == Mp4VideoCodec.AVC) {
            writer.addVideoTrack(recording.codec, 640, 360, listOf(byteArrayOf(0x67, 0x42, 0x10, 0x1F)), listOf(byteArrayOf(0x68, 0x42)))
        } else {
            val sps = byteArrayOf(0x42, 0x01) + ByteArray(20) { 1 }
            writer.addVideoTrack(
                recording.codec,
                640,
                360,
                listOf(sps),
                listOf(byteArrayOf(0x44, 0x01, 1)),
                listOf(byteArrayOf(0x40, 0x01, 1)),
            )
        }
        val audio = if (recording.hasSound) writer.addAudioTrack(48_000, 2, byteArrayOf(0x11, 0x90.toByte())) else -1
        writer.start()

        val pictures = ArrayList<Sample>()
        val sounds = ArrayList<Sample>()
        var fragmentsRead = 0
        var soundsWritten = 0
        var fault: String? = null
        var limitReached = false
        for (sample in recording.samples) {
            val sent = if (sample.isPicture) pictures else sounds
            val type = when {
                !sample.isPicture -> byteArrayOf()
                recording.codec == Mp4VideoCodec.AVC -> byteArrayOf(0, 0, 0, 1, if (sample.key) 0x65 else 0x41)
                else -> byteArrayOf(0, 0, 0, 1, if (sample.key) 0x2A else 0x02, 0x01)
            }
            val data = type + ByteArray(sample.bytes) { 0x55 } + sampleNumber(sent.size)
            sent.add(sample)
            try {
                writer.writeSample(if (sample.isPicture) video else audio, data, sample.us, sample.key)
            } catch (e: FragmentBufferLimitException) {
                limitReached = true
                break
            }
            while (fragmentsRead < written.size) {
                soundsWritten += readSamples(written[fragmentsRead++], audio).size
            }
            if (!sample.isPicture && soundsWritten < sounds.size && sample.us - sounds[soundsWritten].us > MAX_SOUND_AT_RISK_US) {
                fault = fault ?: "Sound since ${sounds[soundsWritten]} is not written at $sample"
            }
        }
        val beforeStop = file.bytes()
        writer.stop()
        val afterStop = file.bytes()
        if (limitReached && recording.maxPendingBytes == FragmentedMp4Writer.DEFAULT_MAX_PENDING_FRAGMENT_BYTES) {
            fault = fault ?: "Ended by a limit"
        }
        fault
            ?: faultIn(beforeStop, video, audio, pictures, sounds, isComplete = false)?.let { "Before stop: $it" }
            ?: faultIn(afterStop, video, audio, pictures, sounds, isComplete = !limitReached)
    } catch (e: IllegalStateException) {
        "Not readable: $e"
    } catch (e: AssertionError) {
        "Not readable: $e"
    }

    private fun faultIn(
        file: ByteArray,
        videoTrack: Int,
        audioTrack: Int,
        pictures: List<Sample>,
        sounds: List<Sample>,
        isComplete: Boolean,
    ): String? {
        val video = readSamples(file, videoTrack)
        val audio = readSamples(file, audioTrack)
        for ((read, sent) in listOf(video to pictures, audio to sounds)) {
            if (read.map { it.id } != read.indices.toList()) return "Not once and in order: ${read.map { it.id }}"
            // A limit may take the very last one along or not.
            if (isComplete && read.size != sent.size) return "Samples are missing: ${read.size} of ${sent.size}"
        }
        video.firstOrNull { it.dts > it.pts }?.let { return "Decoded after it is shown: $it" }
        for (read in listOf(video, audio)) {
            for ((sample, next) in read.zipWithNext()) {
                if (sample.dts + sample.duration > next.dts) return "Decode times overlap: $sample, $next"
            }
        }
        for ((picture, next) in video.zipWithNext()) {
            if (picture.dts + picture.duration < next.dts) return "Hole between $picture and $next"
        }
        if (pictures.zipWithNext().all { (a, b) -> a.us < b.us }) {
            video.dropLast(1).firstOrNull { it.duration <= 1L }?.let { return "Shown for one tick: $it" }
        }
        // All times in the file are moved by the same amount.
        val timesUs =
            video.map { it.pts * 1_000_000.0 / 90_000 - pictures[it.id].us } +
                audio.map { it.pts * 1_000_000.0 / 48_000 - sounds[it.id].us }
        if (timesUs.any { abs(it - timesUs.first()) > 50.0 }) return "Moved by ${timesUs.min()} to ${timesUs.max()} us"
        return null
    }

    private class MemoryChannel : SeekableByteChannel {
        private var data = ByteArray(1 shl 16)
        private var size = 0
        private var position = 0

        fun bytes() = data.copyOf(size)

        override fun write(source: ByteBuffer): Int {
            val count = source.remaining()
            if (position + count > data.size) data = data.copyOf(maxOf(position + count, data.size * 2))
            source.get(data, position, count)
            position += count
            size = maxOf(size, position)
            return count
        }

        override fun position() = position.toLong()

        override fun position(newPosition: Long) = apply { position = newPosition.toInt() }

        override fun size() = size.toLong()

        override fun truncate(newSize: Long) = apply { size = minOf(size, newSize.toInt()) }

        override fun read(target: ByteBuffer): Int = throw UnsupportedOperationException()

        override fun isOpen() = true

        override fun close() = Unit
    }

    private companion object {
        const val CASES = 4_000
        const val START_US = 10_000_000L

        /** A fragment of at most 1.25 s, a second in which pictures may be late, and the last steps between them. */
        const val MAX_SOUND_AT_RISK_US = 3_500_000L
    }
}
