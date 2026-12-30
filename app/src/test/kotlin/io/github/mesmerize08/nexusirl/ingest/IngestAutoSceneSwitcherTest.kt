package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestJitterBuffer
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestVideoAccessUnit
import io.github.mesmerize08.nexusirl.scene.AutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcherScene
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitchers
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.transport.rtmp.server.IngestVideoCodec
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IngestAutoSceneSwitcherTest {
    private val streamId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")
    private val stream = RtmpServerStream(streamId, "ActionCam", "secret-key-1234", latencyMs = 500)
    private val spec = IngestServerSpec(port = 19350, streams = listOf(stream), outputChannels = 2)

    private class TrackingSource(private val nowNanos: () -> Long, private val onEnded: (String) -> Unit) : ManagedIngestSource {
        private val jitter = IngestJitterBuffer()
        private var hasConfig = false
        private var lastVideoNanos: Long? = null

        override var isEnded = false
        override var hasVideo = false

        override val hasUsableVideo: Boolean
            get() {
                if (isEnded || !hasConfig) return false
                val last = lastVideoNanos ?: return false
                return jitter.hasKeyFrame() && nowNanos() - last <= IngestSource.VIDEO_STALE_NANOS
            }

        override fun setVideoConfig(codec: IngestVideoCodec, config: ByteArray) {
            jitter.clear()
            hasConfig = true
            lastVideoNanos = null
        }

        override fun addVideo(isKeyFrame: Boolean, ptsNanos: Long, dtsNanos: Long, data: ByteArray) {
            lastVideoNanos = nowNanos()
            jitter.add(IngestVideoAccessUnit(isKeyFrame, ptsNanos, dtsNanos, data))
        }

        override fun setAudioConfig(config: ByteArray) = Unit

        override fun addAudio(ptsNanos: Long, data: ByteArray) = Unit

        override fun close() {
            isEnded = true
            jitter.clear()
        }

        override fun simulateFailureForTest(reason: String) {
            isEnded = true
            onEnded(reason)
        }
    }

    private class FakeServer(override val port: Int, val listener: RtmpServerListener) : ManagedRtmpServer {
        val disconnects = mutableListOf<Triple<UUID, Long, String>>()

        override fun start() = Unit

        override fun stop() = Unit

        override fun disconnectPublisher(streamId: UUID, sessionId: Long, reason: String) {
            disconnects += Triple(streamId, sessionId, reason)
        }
    }

    private inner class Harness {
        val nowNanos = AtomicLong(1_000_000_000L)
        val controlQueue = ArrayDeque<() -> Unit>()
        val disconnectQueue = ArrayDeque<() -> Unit>()
        val mainQueue = ArrayDeque<() -> Unit>()
        lateinit var server: FakeServer
        val sources = mutableListOf<TrackingSource>()
        var onNotifyHook: () -> Unit = {}

        val coordinator = IngestServerCoordinator(
            clock = HostClock { nowNanos.get() },
            executeControl = { controlQueue.addLast(it) },
            executeDisconnect = { disconnectQueue.addLast(it) },
            postMain = { mainQueue.addLast(it) },
            postMainDelayed = { _, _ -> },
            removeMainCallback = {},
            createServer = { s, listener -> FakeServer(s.port, listener).also { server = it } },
            createSource = { _, _, onEnded -> TrackingSource(nowNanos::get, onEnded).also { sources += it } },
            onState = { _, _, _, _ -> },
            onToast = {},
            onNotify = { onNotifyHook() },
        )

        fun startServer() {
            coordinator.updateDesired(spec)
            drain()
        }

        fun drain() {
            while (controlQueue.isNotEmpty() || mainQueue.isNotEmpty() || disconnectQueue.isNotEmpty()) {
                while (disconnectQueue.isNotEmpty()) disconnectQueue.removeFirst().invoke()
                while (controlQueue.isNotEmpty()) controlQueue.removeFirst().invoke()
                while (mainQueue.isNotEmpty()) mainQueue.removeFirst().invoke()
            }
        }
    }

    @Test
    fun audioOnlyPublisherDoesNotDisplaceBack() {
        val h = Harness()
        h.startServer()
        h.server.listener.onPublishStart(streamId, 1L)
        h.server.listener.onMedia(streamId, RtmpIngestMedia.AudioConfig(byteArrayOf(0x11, 0x90.toByte())))
        h.server.listener.onMedia(streamId, RtmpIngestMedia.AudioFrame(0L, byteArrayOf(1, 2, 3)))
        h.drain()
        assertTrue(h.coordinator.isStreamConnected(streamId))
        assertFalse(h.coordinator.isStreamReady(streamId))
        assertFalse(h.coordinator.isStreamVideoAvailable(streamId))

        val back = SettingsScene(name = "Back")
        val remote = SettingsScene(name = "Remote", cameraPosition = "RTMP", rtmpCameraId = streamId)
        val sw = SettingsAutoSceneSwitcher(scenes = listOf(SettingsAutoSceneSwitcherScene(sceneId = remote.id)))
        var selected = back.id
        val engine = AutoSceneSwitcher(
            clock = HostClock { h.nowNanos.get() },
            readSwitchers = { SettingsAutoSceneSwitchers(sw.id, listOf(sw)) },
            readScenes = { listOf(back, remote) },
            isSceneVideoSourceActive = { it == back.id || h.coordinator.isStreamVideoAvailable(streamId) },
            selectScene = { selected = it },
            selectedSceneId = { selected },
        )
        engine.update()
        assertEquals(back.id, selected, "Audio-only publisher must not displace Back")
    }

    @Test
    fun delayedFirstVideoAndStallRecoveryControlSceneSelection() {
        val h = Harness()
        h.startServer()
        h.server.listener.onPublishStart(streamId, 1L)
        h.drain()

        val back = SettingsScene(name = "Back")
        val remote = SettingsScene(name = "Remote", cameraPosition = "RTMP", rtmpCameraId = streamId)
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = remote.id, time = 300),
                SettingsAutoSceneSwitcherScene(sceneId = back.id, time = 5),
            ),
        )
        var selected = back.id
        val engine = AutoSceneSwitcher(
            clock = HostClock { h.nowNanos.get() },
            readSwitchers = { SettingsAutoSceneSwitchers(sw.id, listOf(sw)) },
            readScenes = { listOf(back, remote) },
            isSceneVideoSourceActive = { it == back.id || h.coordinator.isStreamVideoAvailable(streamId) },
            selectScene = { selected = it },
            selectedSceneId = { selected },
        )

        // Video config + non-keyframe only: not yet usable, stays on Back.
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoConfig(IngestVideoCodec.H264, byteArrayOf(1, 2)))
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoFrame(false, 0L, 0L, byteArrayOf(3)))
        engine.update()
        assertEquals(back.id, selected)

        // Keyframe arrives -> becomes usable; next due tick selects Remote.
        h.nowNanos.addAndGet(5_000_000_000L)
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoFrame(true, 5_000L, 5_000L, byteArrayOf(4)))
        assertTrue(h.coordinator.isStreamVideoAvailable(streamId))
        engine.update()
        assertEquals(remote.id, selected)

        // Video stalls while audio/TCP stay connected: stays on Remote up to 5 s, then leaves on next tick!
        h.nowNanos.addAndGet(4_000_000_000L)
        engine.update()
        assertEquals(remote.id, selected)

        h.nowNanos.addAndGet(2_000_000_000L) // 6 s without video (> 5 s stall limit), still 294 s before hold ends.
        assertFalse(h.coordinator.isStreamVideoAvailable(streamId))
        engine.update()
        assertEquals(back.id, selected)

        // Video recovers -> next due tick switches back to Remote.
        h.nowNanos.addAndGet(5_000_000_000L)
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoFrame(true, 16_000L, 16_000L, byteArrayOf(5)))
        assertTrue(h.coordinator.isStreamVideoAvailable(streamId))
        engine.update()
        assertEquals(remote.id, selected)
    }

    @Test
    fun decoderNoPictureWatchdogEndSwitchesAwayImmediately() {
        val h = Harness()
        h.startServer()
        h.server.listener.onPublishStart(streamId, 1L)
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoConfig(IngestVideoCodec.H264, byteArrayOf(1, 2)))
        h.server.listener.onMedia(streamId, RtmpIngestMedia.VideoFrame(true, 0L, 0L, byteArrayOf(3)))
        h.drain()

        val back = SettingsScene(name = "Back")
        val remote = SettingsScene(name = "Remote", cameraPosition = "RTMP", rtmpCameraId = streamId)
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = remote.id, time = 300),
                SettingsAutoSceneSwitcherScene(sceneId = back.id, time = 5),
            ),
        )
        var selected = back.id
        val engine = AutoSceneSwitcher(
            clock = HostClock { h.nowNanos.get() },
            readSwitchers = { SettingsAutoSceneSwitchers(sw.id, listOf(sw)) },
            readScenes = { listOf(back, remote) },
            isSceneVideoSourceActive = { it == back.id || h.coordinator.isStreamVideoAvailable(streamId) },
            selectScene = { selected = it },
            selectedSceneId = { selected },
        )
        h.onNotifyHook = { engine.onVideoSourceDisconnected() }

        engine.update()
        assertEquals(remote.id, selected)

        // Existing decoder watchdog ends the source when no picture is produced after selection.
        h.sources.single().simulateFailureForTest("Video decoder produced no picture")
        h.drain()
        assertEquals(back.id, selected)
        assertFalse(h.coordinator.isStreamVideoAvailable(streamId))
        assertEquals(listOf(Triple(streamId, 1L, "Video decoder produced no picture")), h.server.disconnects)
    }
}
