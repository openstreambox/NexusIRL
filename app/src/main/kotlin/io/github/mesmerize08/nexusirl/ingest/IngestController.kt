// Port of Moblin/Various/Model/ModelRtmpServer.swift @6c649424f.
package io.github.mesmerize08.nexusirl.ingest

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.mesmerize08.nexusirl.chat.ChatController
import io.github.mesmerize08.nexusirl.core.secrets.MissingSecretException
import io.github.mesmerize08.nexusirl.dji.DjiController
import io.github.mesmerize08.nexusirl.media.pipeline.VideoPipeline
import io.github.mesmerize08.nexusirl.media.pipeline.VideoSourceWidgetSpec
import io.github.mesmerize08.nexusirl.media.pipeline.ingest.IngestSource
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.SceneCamera
import io.github.mesmerize08.nexusirl.settings.SettingsRtmpServer
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.stream.Microphones
import io.github.mesmerize08.nexusirl.stream.StreamController
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServer
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerSettings
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/** One local publish URL entry: [maskedUrl] for display, [fullUrl] for authenticated copy. */
data class PublishUrlEntry(val maskedUrl: String, val fullUrl: String)

/**
 * Owns the RTMP ingest server and its active [IngestSource]s (spec stage 8).
 *
 * Lifecycle (decision 3): runs only when `rtmpServer.enabled` is true AND the app is visible,
 * live or recording. Starting and stopping [RtmpServer] happens on a dedicated serial thread so
 * stopping never blocks the main thread. Each publish session owns one [IngestSource], closed when
 * publishing stops or the server stops. [IngestSource.onEnded] is always posted to the main thread
 * and never waits on the GL thread; it disconnects that exact publisher, off the main thread, so
 * the camera reconnects.
 */
object IngestController {
    private const val TAG = "IngestController"
    private const val STATS_PERIOD_MILLIS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val executors = IngestExecutors()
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

    /** Latest `ingestsSoftwareVideoDecoding` setting; applies to new sources only (spec §11). */
    @Volatile
    private var softwareDecoding = false

    private var statsTicking = false

    private class RealIngestSource(val raw: IngestSource) : ManagedIngestSource {
        override val isEnded: Boolean get() = raw.isEnded
        override val hasVideo: Boolean get() = raw.hasVideo
        override val hasUsableVideo: Boolean get() = raw.hasUsableVideo

        override fun setVideoConfig(codec: ServerVideoCodec, config: ByteArray) = raw.setVideoConfig(codec.toPipeline(), config)

        override fun addVideo(isKeyFrame: Boolean, ptsNanos: Long, dtsNanos: Long, data: ByteArray) =
            raw.addVideo(isKeyFrame, ptsNanos, dtsNanos, data)

        override fun setAudioConfig(config: ByteArray) = raw.setAudioConfig(config)

        override fun addAudio(ptsNanos: Long, data: ByteArray) = raw.addAudio(ptsNanos, data)

        override fun close() = raw.close()

        override fun simulateFailureForTest(reason: String) = raw.simulateFailureForTest(reason)

        private fun ServerVideoCodec.toPipeline(): PipelineVideoCodec = when (this) {
            ServerVideoCodec.H264 -> PipelineVideoCodec.H264
            ServerVideoCodec.H265 -> PipelineVideoCodec.H265
        }
    }

    private class RealRtmpServer(private val raw: RtmpServer) : ManagedRtmpServer {
        override val port: Int get() = raw.port

        override fun start() = raw.start()

        override fun stop() = raw.stop()

        override fun disconnectPublisher(streamId: UUID, sessionId: Long, reason: String) =
            raw.disconnectPublisher(streamId, sessionId, reason)
    }

    private val coordinator: IngestServerCoordinator<RealIngestSource> by lazy {
        IngestServerCoordinator(
            executeControl = executors::control,
            executeDisconnect = executors::disconnect,
            postMain = { task -> mainHandler.post(task) },
            postMainDelayed = { delayMs, runnable -> mainHandler.postDelayed(runnable, delayMs) },
            removeMainCallback = { runnable -> mainHandler.removeCallbacks(runnable) },
            createServer = { spec, listener ->
                val redactor = store?.redactor()
                val context = appContext
                val server = RtmpServer(
                    settings = RtmpServerSettings(spec.port, spec.streams),
                    listener = listener,
                    acceptPeer = { local, remote ->
                        context != null && IngestNetworkPolicy.isAllowedRtmpPeer(context, local, remote)
                    },
                    log = { line -> Log.i(TAG, redactor?.redact(line) ?: line) },
                )
                RealRtmpServer(server)
            },
            createSource = { stream, outputChannels, onEnded ->
                RealIngestSource(
                    IngestSource(
                        name = stream.name,
                        latencyNanos = stream.latencyMs.toLong() * 1_000_000L,
                        softwareDecoding = softwareDecoding,
                        outputChannels = outputChannels,
                        onEnded = onEnded,
                    ),
                )
            },
            onState = { running, port, connectedIds, error ->
                if (running) {
                    val wasRunning = mutableState.value.running
                    if (!wasRunning) {
                        statsFormatter.reset()
                    }
                    val statusText = if (!wasRunning) {
                        statsFormatter.update(running = true, totalBytes = 0L, clientCount = connectedIds.size)
                    } else {
                        mutableState.value.statusText
                    }
                    mutableState.value = IngestServerState(
                        running = true,
                        port = port,
                        connectedStreamIds = connectedIds,
                        statusText = statusText,
                        error = null,
                    )
                    startStatsTick()
                } else {
                    stopStatsTick()
                    statsFormatter.reset()
                    mutableState.value = IngestServerState(running = false, error = error)
                }
            },
            onToast = ChatController::showToast,
            onNotify = ::notifyMicsThenPipelines,
            onLogWarning = { message -> Log.w(TAG, message) },
            onServerListening = DjiController::onRtmpServerListening,
            onPublishStarted = DjiController::markDjiIsStreamingIfNeeded,
            onPublishStopped = DjiController::onRtmpStreamDisconnected,
        )
    }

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
    fun isStreamConnected(streamId: UUID): Boolean = coordinator.isStreamConnected(streamId)

    /** True while [streamId] is connected AND has already produced a picture. */
    fun isStreamReady(streamId: UUID): Boolean = coordinator.isStreamReady(streamId)

    /**
     * True while [streamId] is connected, has a video configuration and a startable key frame
     * (or an already-started decoder), and has received video recently.
     */
    fun isStreamVideoAvailable(streamId: UUID): Boolean = coordinator.isStreamVideoAvailable(streamId)

    /**
     * Local Wi-Fi / hotspot / Ethernet publish URL entries for [streamId]. Hides mobile data,
     * VPN/Tailscale and loopback addresses. [PublishUrlEntry.maskedUrl] masks the key for display;
     * [PublishUrlEntry.fullUrl] is for authenticated copy only.
     */
    fun publishUrlEntries(streamId: UUID, settingsStore: SettingsStore? = store, context: Context? = appContext): List<PublishUrlEntry> {
        val resolvedStore = settingsStore ?: return emptyList()
        val ctx = context ?: return emptyList()
        val server = resolvedStore.current.rtmpServer
        val stream = server.streams.firstOrNull { it.id == streamId } ?: return emptyList()
        val key = resolveKey(resolvedStore, stream.streamKey)
        if (key.isEmpty()) {
            return emptyList()
        }
        return IngestNetworkPolicy.localPublishHosts(ctx).map { host ->
            PublishUrlEntry(
                maskedUrl = SettingsRtmpServer.maskedPublishUrl(host, server.port),
                fullUrl = SettingsRtmpServer.publishUrl(host, server.port, key),
            )
        }
    }

    /** Local Wi-Fi / hotspot / Ethernet publish URLs for [streamId], with its resolved key (memory only). */
    fun publishUrls(streamId: UUID, settingsStore: SettingsStore? = store): List<String> =
        publishUrlEntries(streamId, settingsStore).map { it.fullUrl }

    /** The first local publish URL for [streamId], or null when unavailable. */
    fun publishUrl(streamId: UUID): String? = publishUrls(streamId).firstOrNull()

    /** Active, non-ended [IngestSource] for [streamId], for the video and audio pipelines. */
    fun activeSource(streamId: UUID): IngestSource? = coordinator.activeSource(streamId)?.raw

    /** Currently connected RTMP streams as network mics, in the order the streams were added. */
    fun networkMics(): List<NetworkMic> = coordinator.networkMics()

    /** Status text for remote control `topRight.rtmpServer`, or null when the server is off. */
    fun remoteStatusText(): String? = mutableState.value.statusText

    /**
     * Called BEFORE [VideoPipeline.start] so neither an RTMP scene nor a None scene ever opens
     * the built-in camera, not even briefly on pipeline re-creation.
     */
    fun attachToNewPipeline(pipeline: VideoPipeline, scene: SettingsScene?) {
        when (scene?.camera) {
            SceneCamera.RTMP -> pipeline.showIngestSource(activeSource(scene.rtmpCameraId), keepCameraReleased = true)
            SceneCamera.NONE -> pipeline.showIngestSource(null, keepCameraReleased = true)
            SceneCamera.BACK, SceneCamera.FRONT, null -> Unit
        }
    }

    /**
     * Applies [scene]'s video source (and optional [videoSourceWidgets] inset camera specs) to a
     * running [pipeline] in one GL-thread turn: shows the RTMP stream (or black with the built-in
     * camera released when disconnected or for None), or returns to [fallbackCameraId] for a
     * camera scene.
     */
    fun applySceneToPipeline(
        pipeline: VideoPipeline?,
        scene: SettingsScene?,
        fallbackCameraId: String?,
        videoSourceWidgets: List<VideoSourceWidgetSpec> = emptyList(),
    ) {
        val video = pipeline ?: return
        when (scene?.camera) {
            SceneCamera.RTMP -> video.updateSceneSources(
                activeSource(scene.rtmpCameraId),
                keepCameraReleased = true,
                videoSourceWidgets = videoSourceWidgets,
            )
            SceneCamera.NONE -> video.updateSceneSources(
                null,
                keepCameraReleased = true,
                videoSourceWidgets = videoSourceWidgets,
            )
            SceneCamera.BACK, SceneCamera.FRONT, null -> video.updateSceneSources(
                null,
                cameraIdWhenNull = fallbackCameraId,
                videoSourceWidgets = videoSourceWidgets,
            )
        }
    }

    /** Test hook: simulates a decoder failure on [streamId]'s active source. */
    internal fun failActiveSourceForTest(streamId: UUID, reason: String = "Simulated decoder failure"): Boolean =
        coordinator.failActiveSourceForTest(streamId, reason)

    /** Stops the server synchronously (for tests). Call off the main thread. */
    internal fun stopForTest() {
        coordinator.stopSynchronously { task ->
            val done = CountDownLatch(1)
            executors.control {
                try {
                    task()
                } finally {
                    done.countDown()
                }
            }
            done.await(5, TimeUnit.SECONDS)
        }
    }

    // Lifecycle reconciliation (main thread).

    private fun reconcile(database: Database) {
        val settingsStore = store ?: return
        val config = database.rtmpServer
        val shouldRun = config.enabled && (uiVisible || live || recording)
        val spec = if (shouldRun) buildSpec(settingsStore, database) else null
        coordinator.updateDesired(spec)
    }

    private fun buildSpec(settingsStore: SettingsStore, database: Database): IngestServerSpec {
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
        return IngestServerSpec(port = config.port, streams = streams, outputChannels = channels)
    }

    private fun resolveKey(settingsStore: SettingsStore, stored: String): String = try {
        settingsStore.resolve(stored).trim()
    } catch (e: MissingSecretException) {
        ""
    }

    /**
     * Updates microphone selection BEFORE routing audio/video so a disconnect never queues the
     * stale RTMP mic selection to [SharedAudio].
     */
    private fun notifyMicsThenPipelines() {
        val context = appContext ?: return
        Microphones.onIngestChanged()
        StreamController.onIngestChanged(context)
    }

    private val statsTick = object : Runnable {
        override fun run() {
            if (coordinator.activeSession == null) {
                statsTicking = false
                return
            }
            val ids = coordinator.connectedIds()
            val text = statsFormatter.update(running = true, totalBytes = coordinator.bytesReceived(), clientCount = ids.size)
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
}
