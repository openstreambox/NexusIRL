package io.github.mesmerize08.nexusirl.media.pipeline

import android.media.MediaFormat
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentWritten
import io.github.mesmerize08.nexusirl.media.mux.mp4.FragmentedMp4Writer
import io.github.mesmerize08.nexusirl.media.mux.mp4.Mp4VideoCodec
import io.github.mesmerize08.nexusirl.media.mux.nal.AvcNalUnitType
import io.github.mesmerize08.nexusirl.media.mux.nal.HevcNalUnitType
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.nio.channels.WritableByteChannel

/**
 * [Mp4Muxer] backed by [FragmentedMp4Writer], writing crash-safe fragmented MP4 directly to a
 * [FileDescriptor] or [WritableByteChannel].
 *
 * When constructed from a caller-owned [FileDescriptor] (such as a MediaStore
 * `ParcelFileDescriptor`), [release] leaves closing the underlying descriptor to its owner.
 */
class FragmentedMp4Muxer private constructor(private val writer: FragmentedMp4Writer, private val closeChannel: (() -> Unit)?) :
    Mp4Muxer {
    constructor(
        fileDescriptor: FileDescriptor,
        targetFragmentDurationUs: Long = FragmentedMp4Writer.DEFAULT_FRAGMENT_DURATION_US,
        syncOnFlush: Boolean = true,
    ) : this(
        writer = FragmentedMp4Writer(
            channel = FileOutputStream(fileDescriptor).channel,
            targetFragmentDurationUs = targetFragmentDurationUs,
            syncOnFlush = syncOnFlush,
            onFragmentWritten = ::logFragment,
        ),
        closeChannel = null,
    )

    internal constructor(
        channel: WritableByteChannel,
        targetFragmentDurationUs: Long = FragmentedMp4Writer.DEFAULT_FRAGMENT_DURATION_US,
        syncOnFlush: Boolean = false,
        closeOnRelease: Boolean = false,
    ) : this(
        writer = FragmentedMp4Writer(
            channel = channel,
            targetFragmentDurationUs = targetFragmentDurationUs,
            syncOnFlush = syncOnFlush,
            onFragmentWritten = ::logFragment,
        ),
        closeChannel = if (closeOnRelease) ({ channel.close() }) else null,
    )

    private var orientationHint = 0
    private var videoAdded = false

    override val hasPlayableOutput: Boolean
        get() = writer.hasPlayableOutput

    override fun setOrientationHint(degrees: Int) {
        orientationHint = degrees
        if (videoAdded) {
            writer.setOrientationHint(degrees)
        }
    }

    override fun addAudioTrack(sampleRate: Int, channels: Int, audioSpecificConfig: ByteArray): Int =
        writer.addAudioTrack(sampleRate, channels, audioSpecificConfig)

    override fun addVideoTrack(mime: String, width: Int, height: Int, codecSpecificData: List<ByteArray>): Int {
        val nals = FragmentedMp4Writer.extractParameterSetNals(codecSpecificData)
        val trackId = when (mime) {
            MediaFormat.MIMETYPE_VIDEO_AVC, "video/avc" -> {
                val sps = nals.filter { it.isNotEmpty() && (it[0].toInt() and 0x1F) == AvcNalUnitType.SPS }
                val pps = nals.filter { it.isNotEmpty() && (it[0].toInt() and 0x1F) == AvcNalUnitType.PPS }
                require(sps.isNotEmpty() && pps.isNotEmpty()) { "AVC track requires SPS and PPS" }
                writer.addVideoTrack(
                    codec = Mp4VideoCodec.AVC,
                    width = width,
                    height = height,
                    sps = sps,
                    pps = pps,
                    rotationDegrees = orientationHint,
                )
            }
            MediaFormat.MIMETYPE_VIDEO_HEVC, "video/hevc" -> {
                val vps = nals.filter { it.isNotEmpty() && ((it[0].toInt() ushr 1) and 0x3F) == HevcNalUnitType.VPS }
                val sps = nals.filter { it.isNotEmpty() && ((it[0].toInt() ushr 1) and 0x3F) == HevcNalUnitType.SPS }
                val pps = nals.filter { it.isNotEmpty() && ((it[0].toInt() ushr 1) and 0x3F) == HevcNalUnitType.PPS }
                require(vps.isNotEmpty() && sps.isNotEmpty() && pps.isNotEmpty()) { "HEVC track requires VPS, SPS and PPS" }
                writer.addVideoTrack(
                    codec = Mp4VideoCodec.HEVC,
                    width = width,
                    height = height,
                    sps = sps,
                    pps = pps,
                    vps = vps,
                    rotationDegrees = orientationHint,
                )
            }
            else -> throw IllegalArgumentException("Unsupported video MIME type: $mime")
        }
        videoAdded = true
        return trackId
    }

    override fun start() = writer.start()

    override fun writeSample(track: Int, data: ByteArray, presentationUs: Long, isKeyFrame: Boolean) {
        try {
            writer.writeSample(track, data, presentationUs, isKeyFrame)
        } catch (e: Exception) {
            runCatching { android.util.Log.w(TAG, "writeSample failed (flushed=${writer.flushedFragments})", e) }
            throw e
        }
    }

    override fun stop() = writer.stop()

    override fun release() {
        closeChannel?.invoke()
    }

    private companion object {
        const val TAG = "FragmentedMp4Muxer"

        /** What is safe on storage and since when, on the clock of the camera frames: the loss at a hard kill. */
        fun logFragment(fragment: FragmentWritten) {
            runCatching {
                android.util.Log.d(
                    TAG,
                    "Fragment #${fragment.number} on storage: lastPtsUs=${fragment.lastPresentationUs} bytes=${fragment.bytes} " +
                        "writeUs=${fragment.writeNanos / 1_000} nowUs=${System.nanoTime() / 1_000}",
                )
            }
        }
    }
}
