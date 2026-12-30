// Port of the RTMP adaptive bitrate driving in Moblin/Various/Media.swift
// (rtmpStartStream, updateAdaptiveBitrateRtmp, streamTransportBitrate) @6c649424f.
package io.github.mesmerize08.nexusirl.transport.rtmp

import io.github.mesmerize08.nexusirl.core.clock.Cancellable
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import io.github.mesmerize08.nexusirl.transport.abr.AdaptiveBitrate
import io.github.mesmerize08.nexusirl.transport.abr.StreamStats

/**
 * Feeds [RtmpStream] statistics (RTT from server ACKs, bytes in flight, smoothed socket send rate)
 * to an [AdaptiveBitrate] algorithm every 200 ms. Runs on the stream's executor.
 */
class RtmpAdaptiveBitrateDriver internal constructor(
    private val stream: Source,
    private val adaptiveBitrate: AdaptiveBitrate,
    private val executor: SerialExecutor,
    targetBitrate: Long,
    /** Upstream disables the transport bitrate limit in CBR mode. */
    private val limitByTransportBitrate: Boolean = true,
    private val isEncoderStill: () -> Boolean = { false },
) {
    constructor(
        stream: RtmpStream,
        adaptiveBitrate: AdaptiveBitrate,
        executor: SerialExecutor,
        targetBitrate: Long,
        limitByTransportBitrate: Boolean = true,
        isEncoderStill: () -> Boolean = { false },
    ) : this(
        object : Source {
            override val isPublishing get() = stream.isPublishing
            override val stats get() = stream.info.stats

            override fun getTotalBytesSent() = stream.getTotalBytesSent()
        },
        adaptiveBitrate,
        executor,
        targetBitrate,
        limitByTransportBitrate,
        isEncoderStill,
    )

    internal interface Source {
        val isPublishing: Boolean
        val stats: RtmpStreamStats

        fun getTotalBytesSent(): Long
    }

    private var stillMaximumBitrate: Long? = null
    private var transportBitrate = targetBitrate
    private var previousTotalBytesSent = 0L
    private var tick200ms: Cancellable? = null
    private var tick1s: Cancellable? = null

    fun start() {
        executor.execute {
            tick200ms = executor.scheduleRepeating(200_000_000) { update() }
            tick1s = executor.scheduleRepeating(1_000_000_000) { updateTransportBitrate() }
        }
    }

    fun setTargetBitrate(bitrate: Long) {
        executor.execute { adaptiveBitrate.setTargetBitrate(bitrate) }
    }

    fun stop() {
        executor.execute {
            tick200ms?.cancel()
            tick1s?.cancel()
        }
    }

    internal fun update() {
        val still = isEncoderStill()
        if (!still) {
            stillMaximumBitrate = null
        } else if (stillMaximumBitrate == null) {
            stillMaximumBitrate = maxOf(adaptiveBitrate.getCurrentBitrate(), adaptiveBitrate.getCurrentMaximumBitrateInKbps() * 1000)
        }
        if (!stream.isPublishing) {
            return
        }
        val stats = stream.stats
        adaptiveBitrate.update(
            StreamStats(
                rttMs = stats.rttMs,
                packetsInFlight = stats.packetsInFlight.toDouble(),
                transportBitrate = if (limitByTransportBitrate) transportBitrate else null,
                latency = null,
                mbpsSendRate = null,
                relaxed = false,
                maximumBitrate = stillMaximumBitrate,
            ),
        )
    }

    internal fun updateTransportBitrate() {
        val total = stream.getTotalBytesSent()
        val byteCount = maxOf(total - previousTotalBytesSent, 0)
        previousTotalBytesSent = total
        if (isEncoderStill()) {
            return
        }
        transportBitrate = (transportBitrate * 0.7 + 8.0 * byteCount * 0.3).toLong()
    }
}
