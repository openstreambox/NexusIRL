package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.transport.rtmp.server.IngestVideoCodec
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestServerCoordinatorTest {
    private val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")
    private val stream = RtmpServerStream(streamId, "ActionCam", "secret-key-1234", latencyMs = 500)
    private val spec = IngestServerSpec(port = 19350, streams = listOf(stream), outputChannels = 2)

    private class FakeSource(private val onEnded: (String) -> Unit) : ManagedIngestSource {
        override var isEnded = false
        override var hasVideo = false
        var closed = false

        override fun setVideoConfig(codec: IngestVideoCodec, config: ByteArray) = Unit

        override fun addVideo(isKeyFrame: Boolean, ptsNanos: Long, dtsNanos: Long, data: ByteArray) = Unit

        override fun setAudioConfig(config: ByteArray) = Unit

        override fun addAudio(ptsNanos: Long, data: ByteArray) = Unit

        override fun close() {
            closed = true
            isEnded = true
        }

        override fun simulateFailureForTest(reason: String) {
            isEnded = true
            onEnded(reason)
        }
    }

    private class FakeServer(override val port: Int, val listener: RtmpServerListener, private val failStart: () -> Boolean = { false }) :
        ManagedRtmpServer {
        var started = false
        var stopped = false
        val disconnects = mutableListOf<Triple<UUID, Long, String>>()

        override fun start() {
            if (failStart()) {
                throw IOException("Address already in use")
            }
            started = true
        }

        override fun stop() {
            stopped = true
        }

        override fun disconnectPublisher(streamId: UUID, sessionId: Long, reason: String) {
            disconnects += Triple(streamId, sessionId, reason)
        }
    }

    private class Harness(private val failStart: () -> Boolean = { false }) {
        val nowNanos = AtomicLong(1_000_000_000L)
        val controlQueue = ArrayDeque<() -> Unit>()
        val mainQueue = ArrayDeque<() -> Unit>()
        val delayed = mutableListOf<Pair<Long, Runnable>>()
        val servers = mutableListOf<FakeServer>()
        val sources = mutableListOf<FakeSource>()
        val toasts = mutableListOf<String>()
        var notifyCount = 0
        var lastRunning = false
        var lastError: String? = null
        var lastConnected: Set<UUID> = emptySet()

        val coordinator = IngestServerCoordinator(
            clock = HostClock { nowNanos.get() },
            executeControl = { controlQueue.addLast(it) },
            postMain = { mainQueue.addLast(it) },
            postMainDelayed = { delayMs, r -> delayed += delayMs to r },
            removeMainCallback = { r -> delayed.removeAll { it.second === r } },
            createServer = { s, listener -> FakeServer(s.port, listener, failStart).also { servers += it } },
            createSource = { _, _, onEnded -> FakeSource(onEnded).also { sources += it } },
            onState = { running, _, connected, error ->
                lastRunning = running
                lastConnected = connected
                lastError = error
            },
            onToast = { toasts += it },
            onNotify = { notifyCount += 1 },
        )

        fun drainAll() {
            while (controlQueue.isNotEmpty() || mainQueue.isNotEmpty()) {
                while (controlQueue.isNotEmpty()) controlQueue.removeFirst().invoke()
                while (mainQueue.isNotEmpty()) mainQueue.removeFirst().invoke()
            }
        }
    }

    @Test
    fun busyPortRetriesEveryThreeSecondsWithOneToastUntilFree() {
        var failCount = 2
        val h = Harness(failStart = { failCount-- > 0 })
        h.coordinator.updateDesired(spec)
        h.drainAll()

        assertFalse(h.lastRunning)
        assertTrue(h.lastError!!.contains("Address already in use"))
        assertEquals(1, h.toasts.size, "first failure shows one toast")
        assertEquals(1, h.delayed.size)
        assertEquals(3_000L, h.delayed.single().first)

        // First 3 s retry still fails: no second toast, another 3 s retry scheduled.
        h.delayed.removeAt(0).second.run()
        h.drainAll()
        assertFalse(h.lastRunning)
        assertEquals(1, h.toasts.size, "retry must not spam toasts")
        assertEquals(1, h.delayed.size)
        assertEquals(3_000L, h.delayed.single().first)

        // Second 3 s retry succeeds: server runs, error cleared, no more retries.
        h.delayed.removeAt(0).second.run()
        h.drainAll()
        assertTrue(h.lastRunning)
        assertEquals(null, h.lastError)
        assertTrue(h.delayed.isEmpty())
    }

    @Test
    fun rapidOffThenOnAlwaysStopsOldServerFirstAndGuardsStaleCallbacks() {
        val h = Harness()
        h.coordinator.updateDesired(spec)
        h.drainAll()
        val firstServer = h.servers.single()
        assertTrue(firstServer.started && !firstServer.stopped)

        // Rapid off -> on before controlExecutor runs.
        h.coordinator.updateDesired(null)
        h.coordinator.updateDesired(spec)
        h.drainAll()

        assertTrue(firstServer.stopped, "rapid off->on must really stop the first server")
        assertEquals(2, h.servers.size)
        val secondServer = h.servers[1]
        assertTrue(secondServer.started && !secondServer.stopped)

        // Late callbacks from the old server generation must change nothing and emit no toasts.
        h.toasts.clear()
        val notifyBefore = h.notifyCount
        firstServer.listener.onPublishStart(streamId, 99L)
        firstServer.listener.onPublishStop(streamId, 99L, "Connection closed")
        h.drainAll()
        assertTrue(h.toasts.isEmpty(), "old server callbacks must not toast: ${h.toasts}")
        assertEquals(notifyBefore, h.notifyCount, "old server callbacks must not notify")
        assertTrue(h.lastRunning)
    }

    @Test
    fun decoderFailureDisconnectsExactSessionAndRateLimitsToastsToThirtySeconds() {
        val h = Harness()
        h.coordinator.updateDesired(spec)
        h.drainAll()
        val server = h.servers.single()

        // Publish session 1 fails its decoder.
        server.listener.onPublishStart(streamId, 1L)
        h.drainAll()
        h.toasts.clear()
        h.sources.last().simulateFailureForTest("Video decoder failed")
        h.drainAll()

        assertEquals(listOf(Triple(streamId, 1L, "Video decoder failed")), server.disconnects)
        assertEquals(listOf("ActionCam (RTMP): Video decoder failed"), h.toasts)
        // Ensuing onPublishStop for session 1 does not duplicate the toast.
        server.listener.onPublishStop(streamId, 1L, "Video decoder failed")
        h.drainAll()
        assertEquals(1, h.toasts.size)

        // Camera reconnects 5 s later as session 2 and fails with the same reason: toast suppressed.
        h.nowNanos.addAndGet(5_000_000_000L)
        server.listener.onPublishStart(streamId, 2L)
        h.drainAll()
        h.toasts.clear()
        h.sources.last().simulateFailureForTest("Video decoder failed")
        h.drainAll()
        assertEquals(Triple(streamId, 2L, "Video decoder failed"), server.disconnects.last())
        assertTrue(h.toasts.isEmpty(), "same (stream, reason) within 30 s must be rate-limited: ${h.toasts}")

        // After 30 s, the same failure is allowed to toast again.
        h.nowNanos.addAndGet(30_000_000_000L)
        server.listener.onPublishStart(streamId, 3L)
        h.drainAll()
        h.toasts.clear()
        h.sources.last().simulateFailureForTest("Video decoder failed")
        h.drainAll()
        assertEquals(listOf("ActionCam (RTMP): Video decoder failed"), h.toasts)
    }
}
