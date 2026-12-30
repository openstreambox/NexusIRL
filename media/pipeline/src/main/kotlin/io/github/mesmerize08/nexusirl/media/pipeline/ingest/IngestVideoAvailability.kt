package io.github.mesmerize08.nexusirl.media.pipeline.ingest

/**
 * Decides whether an ingested video stream currently has usable, recent video input to start or
 * keep decoding.
 *
 * A publisher counts as having usable video only once it has supplied a video configuration, its
 * units are decodable from a key frame on without a gap ([IngestJitterBuffer.isWaitingForKeyFrame]
 * is false), and it has delivered a video unit within [staleNanos].
 *
 * When video last arrived is a fact about the publisher, so nothing the receiving side does
 * (skipping a backlog, restarting the decoder) changes it.
 *
 * [DEFAULT_STALE_NANOS] is 5 seconds, matching [IngestNoPictureWatchdog]'s 5 s no-picture timeout
 * and [IngestDecoderInFlight]'s 5 s stale-unit bound: brief 1–2 s wireless hiccups do not drop a
 * live camera, while a publisher that keeps sending audio after video stops is declared lost well
 * before the RTMP server's 10 s idle receive timeout (which audio keeps resetting anyway).
 *
 * Not thread-safe; the caller holds its video lock.
 */
internal class IngestVideoAvailability(private val staleNanos: Long = DEFAULT_STALE_NANOS) {
    private var hasConfig = false
    private var lastVideoNanos: Long? = null

    fun onVideoConfig() {
        hasConfig = true
    }

    fun onVideoUnit(nowNanos: Long) {
        lastVideoNanos = nowNanos
    }

    fun onShutdown() {
        hasConfig = false
        lastVideoNanos = null
    }

    fun isAvailable(nowNanos: Long, waitingForKeyFrame: Boolean): Boolean {
        if (!hasConfig || waitingForKeyFrame) return false
        val last = lastVideoNanos ?: return false
        return nowNanos - last <= staleNanos
    }

    companion object {
        const val DEFAULT_STALE_NANOS = 5_000_000_000L
    }
}
