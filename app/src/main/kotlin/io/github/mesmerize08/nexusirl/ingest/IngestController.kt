// Port of Moblin/Various/Model/ModelRtmpServer.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ingest

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.mesmerize08.nexusirl.chat.ChatController
import io.github.mesmerize08.nexusirl.core.secrets.MissingSecretException
import io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.remote.RemoteControlAssistantController
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.SceneCamera
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.stream.Microphones
import io.github.mesmerize08.nexusirl.stream.StreamController
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServer
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerSettings
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestVideoCodec as PipelineVideoCodec
import io.github.mesmerize08.nexusirl.transport.rtmp.server.IngestVideoCodec as ServerVideoCodec

/** Snapshot of the RTMP ingest server for the UI and remote control status. */
data class IngestServerState(
    val running: Boolean = false,
    val port: Int = 0,
    val connectedStreamIds: Set<UUID> = emptySet(),
    /** Formatted for `topRight.rtmpServer`, or null when the server is off. */
    val statusText: String? = null,
    val error: String? = null,
)

/** One connected RTMP stream offered as a network microphone. */
data class NetworkMic(val streamId: UUID, val id: String, val name: String)

/**
 * Owns the RTMP ingest server and its active [IngestSource]s (spec stage 8).
 *
 * Lifecycle (decision 3): runs only when `rtmpServer.enabled` is true AND the app is visible,
 * live or recording. Starting and stopping [RtmpServer] happens on a dedicated serial thread so
 * stopping never blocks the main thread. Each publish session owns one [IngestSource], closed when
 * publishing stops or the server stops. [IngestSource.onEnded] is always posted to the main thread
 * and never waits on the GL thread.
 */
object IngestController {
    private const val TAG = "IngestController"
    private const val SERVER_STOP = "Server stop"
    private const val STATS_PERIOD_MILLIS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val controlExecutor = Executors.newSingleThreadExecutor { Thread(it, "ingest-control").apply { isDaemon = true } }
    private val statsFormatter = IngestStatsFormatter()

    private val mutableState = MutableStateFlow(IngestServerState())
    val state: StateFlow<IngestServerState> = mutableState

    @SuppressLint("StaticFieldLeak") // Application context only.
    private var appContext: Context? = null
    private var store: SettingsStore? = null
    private var started = false

    // Main-thread lifecycle flags.
    private var uiVisible = false
    private var live = false
    private var recording = false

    /** The server config most recently requested on the main thread; null when the server should be stopped. */
    @Volatile
    private var desiredSpec: ServerSpec? = null

    /** The running server session; mutated on [controlExecutor] only, read atomically from any thread. */
    @Volatile
    private var activeServer: ServerSession? = null

    /** Latest `ingestsSoftwareVideoDecoding` setting; applies to new sources only (spec §11). */
    @Volatile
    private var softwareDecoding = false

    private var statsTicking = false

    private data class ServerSpec(val port: Int, val streams: List<RtmpServerStream>, val outputChannels: Int)

    private class ActiveSource(
        val streamId: UUID,
        val streamName: String,
        val cameraName: String,
        val micId: String,
        val source: IngestSource,
        val token: Any = Any(),
    )

    private class ServerSession(
        val spec: ServerSpec,
        val server: RtmpServer,
        val sources: ConcurrentHashMap<UUID, ActiveSource>,
        val bytesReceived: AtomicLong,
    )

    fun start(context: Context) {
        if (started) {
            return
        }
        started = true
        appContext = context.applicationContext
        val settingsStore = StreamController.settings(context)
        store = settingsStore
        scope.launch {
            settingsStore.database.collect { database ->
                softwareDecoding = database.ingestsSoftwareVideoDecoding
                reconcile(database)
            }
        }
    }

    /** Updates app visibility / capture state (main thread). */
    fun updateLifecycle(context: Context, uiVisible: Boolean, live: Boolean, recording: Boolean) {
        start(context)
        this.uiVisible = uiVisible
        this.live = live
        this.recording = recording
        store?.current?.let(::reconcile)
    }

    /** Re-evaluates server config after a settings import or audio-channel change (main thread). */
    fun onSettingsChanged(context: Context) {
        start(context)
        store?.current?.let(::reconcile)
    }

    // Public query API for scenes, audio, UI, and future work (automatic scene switching, DJI setup).

    /** True while [streamId] has a connected publisher whose decoder has not ended. */
    fun isStreamConnected(streamId: UUID): Boolean {
        val active = activeServer?.sources?.get(streamId) ?: return false
        return !active.source.isEnded
    }

    /** True while [streamId] is connected AND has already produced a picture. */
    fun isStreamReady(streamId: UUID): Boolean {
        val active = activeServer?.sources?.get(streamId) ?: return false
        return !active.source.isEnded && active.source.hasVideo
    }

    /**
     * Local Wi-Fi / hotspot publish URLs for [streamId], with its resolved key (memory only).
     * Never returns mobile-data, VPN/Tailscale or loopback addresses; empty if the stream or its
     * key is missing or Wi-Fi/hotspot is off.
     */
    fun publishUrls(streamId: UUID, settingsStore: SettingsStore? = store): List<String> {
        val resolvedStore = settingsStore ?: return emptyList()
        val server = resolvedStore.current.rtmpServer
        val stream = server.streams.firstOrNull { it.id == streamId } ?: return emptyList()
        val key = resolveKey(resolvedStore, stream.streamKey)
        if (key.isEmpty()) {
            return emptyList()
        }
        return RemoteControlAssistantController.localAddresses()
            .filter(::isWifiLanIpv4)
            .map { host -> SettingsRtmpServer.publishUrl(host, server.port, key) }
    }

    /** The first Wi-Fi / hotspot publish URL for [streamId], or null when unavailable. */
    fun publishUrl(streamId: UUID): String? = publishUrls(streamId).firstOrNull()

    /** Active, non-ended [IngestSource] for [streamId], for the video and audio pipelines. */
    fun activeSource(streamId: UUID): IngestSource? = activeServer?.sources?.get(streamId)?.source?.takeIf { !it.isEnded }

    /** Currently connected RTMP streams as network mics, in configured stream order. */
    fun networkMics(): List<NetworkMic> {
        val server = activeServer ?: return emptyList()
        val active = server.sources
        return server.spec.streams.mapNotNull { stream ->
            val entry = active[stream.id]
            if (entry != null && !entry.source.isEnded) {
                NetworkMic(entry.streamId, entry.micId, entry.cameraName)
            } else {
                null
            }
        }
    }

    /** Status text for remote control `topRight.rtmpServer`, or null when the server is off. */
    fun remoteStatusText(): String? = mutableState.value.statusText

    /** Called BEFORE [VideoPipeline.start] so an RTMP scene never opens the built-in camera (spec §11). */
    fun attachToNewPipeline(pipeline: VideoPipeline, scene: SettingsScene?) {
        if (scene?.camera == SceneCamera.RTMP) {
            pipeline.showIngestSource(activeSource(scene.rtmpCameraId), keepCameraReleased = true)
        }
    }

    /**
     * Applies [scene]'s video source to a running [pipeline]: shows the RTMP stream (or black with
     * the built-in camera released when disconnected), or returns to [fallbackCameraId] for a
     * camera scene.
     */
    fun applySceneToPipeline(pipeline: VideoPipeline?, scene: SettingsScene?, fallbackCameraId: String?) {
        val video = pipeline ?: return
        when (scene?.camera) {
            SceneCamera.RTMP -> video.showIngestSource(activeSource(scene.rtmpCameraId), keepCameraReleased = true)
            SceneCamera.NONE -> video.showIngestSource(null, keepCameraReleased = true)
            SceneCamera.BACK, SceneCamera.FRONT, null -> video.showIngestSource(null, cameraIdWhenNull = fallbackCameraId)
        }
    }

    /** Stops the server synchronously (for tests). Call off the main thread. */
    internal fun stopForTest() {
        desiredSpec = null
        val done = java.util.concurrent.CountDownLatch(1)
        controlExecutor.execute {
            try {
                stopActiveServer()
            } finally {
                done.countDown()
            }
        }
        done.await(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    // Lifecycle reconciliation (main thread).

    private fun reconcile(database: Database) {
        val settingsStore = store ?: return
        val config = database.rtmpServer
        val shouldRun = config.enabled && (uiVisible || live || recording)
        val spec = if (shouldRun) buildSpec(settingsStore, database) else null
        if (spec == desiredSpec) {
            // Even when the server did not restart, stream names in scenes/mics might have changed.
            return
        }
        desiredSpec = spec
        controlExecutor.execute { applyDesiredSpec() }
    }

    private fun buildSpec(settingsStore: SettingsStore, database: Database): ServerSpec {
        val config = database.rtmpServer
        val streams = config.streams.map { stream ->
            RtmpServerStream(
                id = stream.id,
                name = stream.name,
                streamKey = resolveKey(settingsStore, stream.streamKey),
                latencyMs = stream.latency,
            )
        }
        val channels = appContext?.let { StreamController.audioChannelsTarget(it) }
            ?: if (database.audio.preferStereoMic) 2 else 1
        return ServerSpec(port = config.port, streams = streams, outputChannels = channels)
    }

    private fun resolveKey(settingsStore: SettingsStore, stored: String): String = try {
        settingsStore.resolve(stored).trim()
    } catch (e: MissingSecretException) {
        ""
    }

    // Control thread: start/stop RtmpServer cleanly off the main thread.

    private fun applyDesiredSpec() {
        val wanted = desiredSpec
        val current = activeServer
        if (wanted == current?.spec) {
            return
        }
        stopActiveServer()
        if (wanted == null) {
            mainHandler.post { onServerStopped(error = null) }
            return
        }
        if (wanted.port !in 1024..65535) {
            val message = "Port ${wanted.port} is not allowed on Android (use 1024–65535)"
            Log.w(TAG, message)
            mainHandler.post { onServerStopped(error = message) }
            return
        }
        val sources = ConcurrentHashMap<UUID, ActiveSource>()
        val bytesReceived = AtomicLong()
        val streamsById = wanted.streams.associateBy { it.id }
        val redactor = store?.redactor()
        lateinit var session: ServerSession
        val listener = object : RtmpServerListener {
            override fun onPublishStart(streamId: UUID) {
                val stream = streamsById[streamId] ?: return
                val cameraName = "${stream.name} (RTMP)"
                val micId = "${stream.id.toString().uppercase(java.util.Locale.ROOT)} 0"
                val token = Any()
                val source = IngestSource(
                    name = stream.name,
                    latencyNanos = stream.latencyMs.toLong() * 1_000_000L,
                    softwareDecoding = softwareDecoding,
                    outputChannels = wanted.outputChannels,
                    onEnded = { reason ->
                        // Spec §11: always post onEnded; never wait on the GL thread from inside it.
                        mainHandler.post { handleSourceEnded(session, streamId, token, cameraName, reason) }
                    },
                )
                val entry = ActiveSource(streamId, stream.name, cameraName, micId, source, token)
                sources.put(streamId, entry)?.let { previous ->
                    // Defensive: RtmpServer stops the previous publisher first, but never leak one.
                    previous.source.close()
                }
                mainHandler.post { handlePublishStarted(session, entry) }
            }

            override fun onPublishStop(streamId: UUID, reason: String) {
                val removed = sources.remove(streamId)
                // Close synchronously on the RTMP executor so the decoding registry place is freed
                // before a replacement publisher's onPublishStart runs (newest-publisher-wins).
                removed?.source?.close()
                val stream = streamsById[streamId]
                val cameraName = removed?.cameraName ?: stream?.let { "${it.name} (RTMP)" } ?: "RTMP"
                mainHandler.post { handlePublishStopped(session, streamId, cameraName, reason) }
            }

            override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                val entry = sources[streamId] ?: return
                when (media) {
                    is RtmpIngestMedia.VideoConfig -> {
                        bytesReceived.addAndGet(media.config.size.toLong())
                        entry.source.setVideoConfig(media.codec.toPipeline(), media.config)
                    }
                    is RtmpIngestMedia.VideoFrame -> {
                        bytesReceived.addAndGet(media.data.size.toLong())
                        entry.source.addVideo(
                            isKeyFrame = media.isKeyFrame,
                            ptsNanos = media.ptsMs * 1_000_000L,
                            dtsNanos = media.dtsMs * 1_000_000L,
                            lengthPrefixed = media.data,
                        )
                    }
                    is RtmpIngestMedia.AudioConfig -> {
                        bytesReceived.addAndGet(media.audioSpecificConfig.size.toLong())
                        entry.source.setAudioConfig(media.audioSpecificConfig)
                    }
                    is RtmpIngestMedia.AudioFrame -> {
                        bytesReceived.addAndGet(media.data.size.toLong())
                        entry.source.addAudio(media.ptsMs * 1_000_000L, media.data)
                    }
                }
            }
        }
        val server = RtmpServer(
            settings = RtmpServerSettings(wanted.port, wanted.streams),
            listener = listener,
            acceptPeer = RemoteControlAssistantController::isAllowedLocalAddress,
            log = { line -> Log.i(TAG, redactor?.redact(line) ?: line) },
        )
        session = ServerSession(wanted, server, sources, bytesReceived)
        try {
            server.start()
        } catch (e: IOException) {
            val message = "Could not listen on port ${wanted.port}: ${e.message ?: e.javaClass.simpleName}"
            Log.w(TAG, message)
            mainHandler.post { onServerStopped(error = message) }
            return
        }
        activeServer = session
        mainHandler.post { onServerStarted(session) }
    }

    private fun stopActiveServer() {
        val current = activeServer ?: return
        activeServer = null
        current.server.stop()
        // Close any source that did not go through onPublishStop (spec §11: close every source).
        for (key in current.sources.keys.toList()) {
            current.sources.remove(key)?.source?.close()
        }
    }

    // Main-thread callbacks and state updates.

    private fun onServerStarted(session: ServerSession) {
        if (activeServer !== session) {
            return
        }
        statsFormatter.reset()
        mutableState.value = IngestServerState(
            running = true,
            port = session.server.port,
            connectedStreamIds = connectedIds(session),
            statusText = statsFormatter.update(running = true, totalBytes = 0L, clientCount = 0),
        )
        startStatsTick()
        notifyPipelinesAndMics()
    }

    private fun onServerStopped(error: String?) {
        if (activeServer != null) {
            return
        }
        stopStatsTick()
        statsFormatter.reset()
        mutableState.value = IngestServerState(running = false, error = error)
        if (error != null) {
            ChatController.showToast("RTMP server: $error")
        }
        notifyPipelinesAndMics()
    }

    private fun handlePublishStarted(session: ServerSession, entry: ActiveSource) {
        if (activeServer !== session || session.sources[entry.streamId] !== entry) {
            return
        }
        ChatController.showToast("${entry.cameraName} connected")
        publishConnectedIds(session)
        notifyPipelinesAndMics()
    }

    private fun handlePublishStopped(session: ServerSession, streamId: UUID, cameraName: String, reason: String) {
        if (reason != SERVER_STOP) {
            val message = if (reason.isNotEmpty()) "$cameraName disconnected ($reason)" else "$cameraName disconnected"
            ChatController.showToast(message)
        }
        if (activeServer === session) {
            publishConnectedIds(session)
        }
        notifyPipelinesAndMics()
    }

    private fun handleSourceEnded(session: ServerSession, streamId: UUID, token: Any, cameraName: String, reason: String) {
        val current = session.sources[streamId]
        if (current?.token !== token) {
            return
        }
        session.sources.remove(streamId, current)
        ChatController.showToast("$cameraName: $reason")
        if (activeServer === session) {
            publishConnectedIds(session)
        }
        notifyPipelinesAndMics()
    }

    private fun connectedIds(session: ServerSession): Set<UUID> =
        session.sources.entries.filter { !it.value.source.isEnded }.map { it.key }.toSet()

    private fun publishConnectedIds(session: ServerSession) {
        val ids = connectedIds(session)
        mutableState.value = mutableState.value.copy(connectedStreamIds = ids)
    }

    private fun notifyPipelinesAndMics() {
        val context = appContext ?: return
        StreamController.onIngestChanged(context)
        Microphones.onIngestChanged()
    }

    private val statsTick = object : Runnable {
        override fun run() {
            val session = activeServer
            if (session == null) {
                statsTicking = false
                return
            }
            val ids = connectedIds(session)
            val text = statsFormatter.update(running = true, totalBytes = session.bytesReceived.get(), clientCount = ids.size)
            mutableState.value = mutableState.value.copy(connectedStreamIds = ids, statusText = text)
            mainHandler.postDelayed(this, STATS_PERIOD_MILLIS)
        }
    }

    private fun startStatsTick() {
        if (statsTicking) {
            return
        }
        statsTicking = true
        mainHandler.postDelayed(statsTick, STATS_PERIOD_MILLIS)
    }

    private fun stopStatsTick() {
        statsTicking = false
        mainHandler.removeCallbacks(statsTick)
    }

    private fun ServerVideoCodec.toPipeline(): PipelineVideoCodec = when (this) {
        ServerVideoCodec.H264 -> PipelineVideoCodec.H264
        ServerVideoCodec.H265 -> PipelineVideoCodec.H265
    }
}
