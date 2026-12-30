package io.github.mesmerize08.nexusirl.chat

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PCM layout of a WAV file written by `TextToSpeech.synthesizeToFile`. */
internal data class SpeechAudioFormat(val sampleRate: Int, val channelCount: Int, val bitsPerSample: Int) {
    val frameSize: Int = channelCount * bitsPerSample / 8

    /** 8-bit PCM is unsigned, so its silence is the middle value. */
    val silence: Byte = if (bitsPerSample == 8) 0x80.toByte() else 0

    fun bytesFor(millis: Int): Int = (sampleRate * millis / 1000).coerceAtLeast(1) * frameSize

    companion object {
        private const val HEADER_SIZE = 44
        private const val TAG_FORMAT = "fmt "
        private const val TAG_DATA = "data"

        /** Reads the fixed header Android puts before synthesized speech, or null for anything else. */
        fun read(input: InputStream): SpeechAudioFormat? {
            val header = ByteArray(HEADER_SIZE)
            if (runCatching { DataInputStream(input).readFully(header) }.isFailure) {
                return null
            }
            fun tag(offset: Int) = String(header, offset, 4, Charsets.US_ASCII)
            if (tag(0) != "RIFF" || tag(8) != "WAVE" || tag(12) != TAG_FORMAT || tag(36) != TAG_DATA) {
                return null
            }
            val fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val format = SpeechAudioFormat(
                sampleRate = fields.getInt(24),
                channelCount = fields.getShort(22).toInt(),
                bitsPerSample = fields.getShort(34).toInt(),
            )
            val isKnown = format.sampleRate in 4_000..192_000 && format.channelCount in 1..2 && format.bitsPerSample in setOf(8, 16, 32)
            return format.takeIf { isKnown }
        }
    }
}

/** The one audio track a message is played on; route answers are about this very track. */
internal interface SpeechTrack {
    /** Whether the track plays on Bluetooth outputs and nothing else right now; false when unclear. */
    fun isOnBluetooth(): Boolean

    fun start()

    /** Queues audio without blocking and returns the bytes taken, negative on error. */
    fun write(bytes: ByteArray, offset: Int, size: Int): Int

    fun playedFrames(): Long

    /** Mutes the track and drops what it has not played yet. May be called from any thread. */
    fun silence()

    fun release()
}

/**
 * Plays one synthesized message on our own track, over Bluetooth only.
 *
 * The speech engine plays from its own process, where neither its route nor a change of it is
 * visible to us. So the engine only renders the message, and the route is taken from the track it
 * is really played on: the track runs on silence until Android confirms Bluetooth for it, the route
 * is checked again before every short piece of speech and until the last one is played, and a lost
 * or unclear route ends the message.
 */
internal class BluetoothOnlyPlayback(
    private val openTrack: (format: SpeechAudioFormat, volume: Float) -> SpeechTrack,
    private val timeoutMillis: Long = TIMEOUT_MILLIS,
) {
    @Volatile
    private var isCancelled = false

    @Volatile
    private var track: SpeechTrack? = null

    /** Falls silent at once; [play] then returns [UtteranceOutcome.STOPPED]. */
    fun cancel() {
        isCancelled = true
        track?.silence()
    }

    /**
     * Blocks until [file] is played or stopped. The file is deleted as soon as it is open.
     * [beforeSpeech] runs once the route is confirmed; the message stays silent if it returns false.
     */
    fun play(file: File, volume: Float, beforeSpeech: () -> Boolean): UtteranceOutcome = try {
        file.inputStream().use { input ->
            file.delete()
            val format = SpeechAudioFormat.read(input)
            if (format == null) {
                UtteranceOutcome.ERROR
            } else {
                val opened = openTrack(format, volume)
                track = opened
                try {
                    play(input, format, opened, beforeSpeech)
                } finally {
                    opened.silence()
                    opened.release()
                }
            }
        }
    } catch (e: Exception) {
        UtteranceOutcome.ERROR
    }

    private fun play(input: InputStream, format: SpeechAudioFormat, track: SpeechTrack, beforeSpeech: () -> Boolean): UtteranceOutcome {
        val quiet = ByteArray(format.bytesFor(PIECE_MILLIS)) { format.silence }
        var writtenBytes = 0L
        track.start()

        var confirmations = 0
        val confirmBy = System.nanoTime() + timeoutMillis * NANOS_PER_MILLI
        while (confirmations < CONFIRMATIONS) {
            if (isCancelled || System.nanoTime() > confirmBy) {
                return UtteranceOutcome.STOPPED
            }
            confirmations = if (track.isOnBluetooth()) confirmations + 1 else 0
            val written = track.write(quiet, 0, quiet.size)
            if (written < 0) {
                return UtteranceOutcome.ERROR
            }
            writtenBytes += written
            Thread.sleep(POLL_MILLIS)
        }
        if (!beforeSpeech()) {
            return UtteranceOutcome.ERROR
        }

        val speech = ByteArray(quiet.size)
        var piece = speech
        var offset = 0
        var size = 0
        var speechEnd: Long? = null
        var playedFrames = track.playedFrames()
        var progressAt = System.nanoTime()
        while (true) {
            if (offset == size) {
                offset = 0
                size = if (speechEnd == null) readPiece(input, speech, format.frameSize) else quiet.size
                if (size == 0) {
                    // Keep the track running on silence, so its route stays known until the speech has been played.
                    speechEnd = writtenBytes / format.frameSize
                    piece = quiet
                    size = quiet.size
                }
            }
            if (isCancelled || !track.isOnBluetooth()) {
                return UtteranceOutcome.STOPPED
            }
            val played = track.playedFrames()
            if (speechEnd != null && played >= speechEnd) {
                return UtteranceOutcome.DONE
            }
            val written = track.write(piece, offset, size - offset)
            if (written < 0) {
                return UtteranceOutcome.ERROR
            }
            offset += written
            writtenBytes += written
            val now = System.nanoTime()
            if (written > 0 || played != playedFrames) {
                playedFrames = played
                progressAt = now
            } else if (now - progressAt > timeoutMillis * NANOS_PER_MILLI) {
                return UtteranceOutcome.ERROR
            }
            if (written == 0) {
                Thread.sleep(POLL_MILLIS)
            }
        }
    }

    /** Fills [piece] with whole frames; 0 at the end of the speech. */
    private fun readPiece(input: InputStream, piece: ByteArray, frameSize: Int): Int {
        var size = 0
        while (size < piece.size) {
            val read = input.read(piece, size, piece.size - size)
            if (read < 0) {
                break
            }
            size += read
        }
        return size - size % frameSize
    }

    private companion object {
        const val PIECE_MILLIS = 20
        const val POLL_MILLIS = 10L
        const val CONFIRMATIONS = 5
        const val TIMEOUT_MILLIS = 2_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/** [SpeechTrack] on a real [AudioTrack], with a short buffer so little is left behind when the route changes. */
internal class AndroidSpeechTrack(format: SpeechAudioFormat, volume: Float, attributes: AudioAttributes) : SpeechTrack {
    private val track: AudioTrack
    private var isReleased = false

    init {
        val encoding = when (format.bitsPerSample) {
            8 -> AudioFormat.ENCODING_PCM_8BIT
            16 -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_FLOAT
        }
        val channels = if (format.channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(format.sampleRate).setChannelMask(channels).setEncoding(encoding).build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(format.sampleRate, channels, encoding).coerceAtLeast(format.bytesFor(MIN_BUFFER_MILLIS)),
            )
            .build()
        track.setVolume(volume)
    }

    override fun isOnBluetooth(): Boolean = runCatching {
        val routed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            track.routedDevices
        } else {
            listOfNotNull(track.routedDevice)
        }
        BluetoothOutputRoute.isConfirmed(routed.map { it.type })
    }.getOrDefault(false)

    override fun start() = track.play()

    override fun write(bytes: ByteArray, offset: Int, size: Int): Int =
        track.write(ByteBuffer.wrap(bytes, offset, size), size, AudioTrack.WRITE_NON_BLOCKING)

    override fun playedFrames(): Long = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL

    @Synchronized
    override fun silence() {
        if (isReleased) {
            return
        }
        runCatching {
            track.setVolume(0f)
            track.pause()
            track.flush()
        }
    }

    @Synchronized
    override fun release() {
        isReleased = true
        track.release()
    }

    private companion object {
        const val MIN_BUFFER_MILLIS = 60
    }
}
