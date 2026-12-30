package io.github.mesmerize08.nexusirl.media.pipeline

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import kotlin.math.max

/** What [AudioPipeline] uses of an [AudioRecord], so tests can stand in a slow or busy one. */
internal interface MicrophoneRecorder {
    val isRecording: Boolean

    fun start()

    /** Blocks until [pcm] is full, or the recorder is stopped. Negative on an error. */
    fun read(pcm: ShortArray): Int

    fun readTimestamp(timestamp: AudioTimestamp): Boolean

    fun setPreferredDevice(device: AudioDeviceInfo?)

    fun stop()

    fun release()
}

internal class AndroidMicrophoneRecorder private constructor(private val record: AudioRecord) : MicrophoneRecorder {
    override val isRecording: Boolean get() = record.recordingState == AudioRecord.RECORDSTATE_RECORDING

    override fun start() = record.startRecording()

    override fun read(pcm: ShortArray): Int = record.read(pcm, 0, pcm.size)

    override fun readTimestamp(timestamp: AudioTimestamp): Boolean =
        record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS

    override fun setPreferredDevice(device: AudioDeviceInfo?) {
        record.setPreferredDevice(device)
    }

    override fun stop() = record.stop()

    override fun release() = record.release()

    companion object {
        /** Null without the permission, or when the microphone is busy. */
        @SuppressLint("MissingPermission")
        fun open(sampleRate: Int, channels: Int): MicrophoneRecorder? {
            val channelMask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val minimum = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val record = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minimum, sampleRate * channels * 2 / 10),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return null
            }
            return AndroidMicrophoneRecorder(record)
        }
    }
}
