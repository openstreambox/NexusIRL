package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpIngestMedia
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerListener
import io.github.mesmerize08.nexusirl.transport.rtmp.server.RtmpServerStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** Server specification desired by [IngestController]. */
internal data class IngestServerSpec(val port: Int, val streams: List<RtmpServerStream>, val outputChannels: Int)

/**
 * Background threads of the RTMP server. Starting and stopping it may take a while, so closing one
 * publisher's connection has its own thread and never waits behind that.
 */
internal class IngestExecutors {
    private val controlExecutor = singleThread("ingest-control")
    private val disconnectExecutor = singleThread("ingest-disconnect")

    fun control(task: () -> Unit) = controlExecutor.execute(task)

    fun disconnect(task: () -> Unit) = disconnectExecutor.execute(task)

    private fun singleThread(name: String) = Executors.newSingleThreadExecutor { Thread(it, name).apply { isDaemon = true } }
}

/** Minimal server interface so [IngestServerCoordinator] can be unit-tested without sockets. */
internal interface ManagedRtmpServer {
    val port: Int

    fun start()

    fun stop()

    fun disconnectPublisher(streamId: UUID, sessionId: Long, reason: String)
}

/** Minimal ingest source interface so [IngestServerCoordinator] can be unit-tested without MediaCodec. */
internal interface ManagedIngestSource {
    val isEnded: Boolean
    val hasVideo: Boolean
    val hasUsableVideo: Boolean

    fun setVideoConfig(codec: io.github.mesmerize08.nexusirl.transport.rtmp.server.IngestVideoCodec, config: ByteArray)

    fun addVideo(isKeyFrame: Boolean, ptsNanos: Long, dtsNanos: Long, data: ByteArray)

    fun setAudioConfig(config: ByteArray)

    fun addAudio(ptsNanos: Long, data: ByteArray)

    fun close()

    fun simulateFailureForTest(reason: String)
}

/** Rate-limits repeated toasts to at most one per key within [windowNanos]. Main-thread only. */
internal class ToastRateLimiter(private val windowNanos: Long = DEFAULT_WINDOW_NANOS, private val clock: HostClock = HostClock.system) {
    private val lastShown = HashMap<Any, Long>()

    fun allow(key: Any): Boolean {
        val now = clock.nanoTime()
        val previous = lastShown[key]
        if (previous != null && now - previous < windowNanos) {
            return false
        }
        lastShown[key] = now
        if (lastShown.size > MAX_ENTRIES) {
            lastShown.values.removeAll { now - it >= windowNanos }
        }
        return true
    }

    fun clear() = lastShown.clear()

    companion object {
        const val DEFAULT_WINDOW_NANOS = 30_000_000_000L
        private const val MAX_ENTRIES = 128
    }
}

/**
 * Coordinates RTMP server lifecycle, generation guards, busy-port 3 s retries, serialized off->on
 * stops, exact-session disconnect on decoder failure, and rate-limited toasts.
 */
internal class IngestServerCoordinator<S : ManagedIngestSource>(
    private val clock: HostClock = HostClock.system,
    private val executeControl: (() -> Unit) -> Unit,
    /** Closes publisher connections: not the main thread, and never held up by [executeControl]. */
    private val executeDisconnect: (() -> Unit) -> Unit,
    private val postMain: (() -> Unit) -> Unit,
    private val postMainDelayed: (Long, Runnable) -> Unit,
    private val removeMainCallback: (Runnable) -> Unit,
    private val createServer: (IngestServerSpec, RtmpServerListener) -> ManagedRtmpServer,
    private val createSource: (stream: RtmpServerStream, outputChannels: Int, onEnded: (String) -> Unit) -> S,
    private val onState: (running: Boolean, port: Int, connectedIds: Set<UUID>, error: String?) -> Unit,
    private val onToast: (String) -> Unit,
    private val onNotify: () -> Unit,
    private val onLogWarning: (String) -> Unit = {},
    private val onServerListening: (Set<UUID>) -> Unit = {},
    private val onPublishStarted: (UUID) -> Unit = {},
    private val onPublishStopped: (UUID, String) -> Unit = { _, _ -> },
) {
    internal class ActiveEntry<S : ManagedIngestSource>(
        val streamId: UUID,
        val streamName: String,
        val cameraName: String,
        val micId: String,
        val sessionId: Long,
        val source: S,
    )

    internal class Session<S : ManagedIngestSource>(
        val generation: Long,
        val spec: IngestServerSpec,
        val server: ManagedRtmpServer,
        val sources: ConcurrentHashMap<UUID, ActiveEntry<S>>,
        val bytesReceived: AtomicLong,
        val endedSessionIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
    )

    private val generation = AtomicLong(0L)
    private val toastLimiter = ToastRateLimiter(ToastRateLimiter.DEFAULT_WINDOW_NANOS, clock)

    // Main-thread only.
    private var lastDesiredSpec: IngestServerSpec? = null
    private var pendingRetry: Runnable? = null
    private var bindErrorShownForGen: Long = -1L

    /** Active server session; written only on the control thread, read atomically anywhere. */
    @Volatile
    var activeSession: Session<S>? = null
        private set

    /** Main thread: updates desired server spec; rapid off->on always stops the old server first. */
    fun updateDesired(spec: IngestServerSpec?) {
        if (spec == lastDesiredSpec) {
            return
        }
        lastDesiredSpec = spec
        val gen = generation.incrementAndGet()
        cancelRetry()
        bindErrorShownForGen = -1L
        executeControl { applyState(gen, spec) }
    }

    /** Stops the server synchronously on the control thread (for tests). */
    fun stopSynchronously(await: (() -> Unit) -> Unit) {
        lastDesiredSpec = null
        generation.incrementAndGet()
        cancelRetry()
        await { stopActiveServer() }
    }

    fun isStreamConnected(streamId: UUID): Boolean {
        val active = activeSession?.sources?.get(streamId) ?: return false
        return !active.source.isEnded
    }

    fun isStreamReady(streamId: UUID): Boolean {
        val active = activeSession?.sources?.get(streamId) ?: return false
        return !active.source.isEnded && active.source.hasVideo
    }

    /** True while [streamId] is connected and has usable, recent video input to start or keep decoding. */
    fun isStreamVideoAvailable(streamId: UUID): Boolean {
        val active = activeSession?.sources?.get(streamId) ?: return false
        return !active.source.isEnded && active.source.hasUsableVideo
    }

    fun activeSource(streamId: UUID): S? = activeSession?.sources?.get(streamId)?.source?.takeIf { !it.isEnded }

    fun networkMics(): List<NetworkMic> {
        val session = activeSession ?: return emptyList()
        val active = session.sources
        return session.spec.streams.mapNotNull { stream ->
            val entry = active[stream.id]
            if (entry != null && !entry.source.isEnded) {
                NetworkMic(entry.streamId, entry.micId, entry.cameraName)
            } else {
                null
            }
        }
    }

    fun connectedIds(): Set<UUID> = activeSession?.let(::connectedIdsOf).orEmpty()

    fun bytesReceived(): Long = activeSession?.bytesReceived?.get() ?: 0L

    /** Test hook: triggers a simulated decoder failure on [streamId]'s active source. */
    fun failActiveSourceForTest(streamId: UUID, reason: String = "Simulated decoder failure"): Boolean {
        val active = activeSession?.sources?.get(streamId) ?: return false
        active.source.simulateFailureForTest(reason)
        return true
    }

    // Control thread.

    private fun applyState(gen: Long, spec: IngestServerSpec?) {
        // Always stop the previous server first (serializes rapid off->on).
        stopActiveServer()
        if (spec == null) {
            postMain { onServerStopped(gen, error = null) }
            return
        }
        if (generation.get() != gen) {
            return
        }
        if (spec.port !in 1024..65535) {
            val message = "Port ${spec.port} is not allowed on Android (use 1024–65535)"
            onLogWarning(message)
            postMain { onServerStopped(gen, error = message) }
            return
        }
        val sources = ConcurrentHashMap<UUID, ActiveEntry<S>>()
        val bytesReceived = AtomicLong()
        val streamsById = spec.streams.associateBy { it.id }
        lateinit var session: Session<S>
        val listener = object : RtmpServerListener {
            override fun onPublishStart(streamId: UUID) = onPublishStart(streamId, 0L)

            override fun onPublishStart(streamId: UUID, sessionId: Long) {
                val stream = streamsById[streamId] ?: return
                val cameraName = "${stream.name} (RTMP)"
                val micId = "${stream.id.toString().uppercase(Locale.ROOT)} 0"
                val source = createSource(stream, spec.outputChannels) { reason ->
                    postMain { handleSourceEnded(session, streamId, sessionId, cameraName, reason) }
                }
                val entry = ActiveEntry(streamId, stream.name, cameraName, micId, sessionId, source)
                sources.put(streamId, entry)?.let { previous ->
                    previous.source.close()
                }
                postMain { handlePublishStarted(session, entry) }
            }

            override fun onPublishStop(streamId: UUID, reason: String) = onPublishStop(streamId, 0L, reason)

            override fun onPublishStop(streamId: UUID, sessionId: Long, reason: String) {
                val current = sources[streamId]
                val removed = if (current != null && (sessionId == 0L || current.sessionId == sessionId)) {
                    if (sources.remove(streamId, current)) current else null
                } else {
                    null
                }
                removed?.source?.close()
                val stream = streamsById[streamId]
                val cameraName = removed?.cameraName ?: stream?.let { "${it.name} (RTMP)" } ?: "RTMP"
                postMain { handlePublishStopped(session, streamId, sessionId, cameraName, reason) }
            }

            override fun onMedia(streamId: UUID, media: RtmpIngestMedia) {
                val entry = sources[streamId] ?: return
                when (media) {
                    is RtmpIngestMedia.VideoConfig -> {
                        bytesReceived.addAndGet(media.config.size.toLong())
                        entry.source.setVideoConfig(media.codec, media.config)
                    }
                    is RtmpIngestMedia.VideoFrame -> {
                        bytesReceived.addAndGet(media.data.size.toLong())
                        entry.source.addVideo(
                            isKeyFrame = media.isKeyFrame,
                            ptsNanos = media.ptsMs * 1_000_000L,
                            dtsNanos = media.dtsMs * 1_000_000L,
                            data = media.data,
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
        var created: ManagedRtmpServer? = null
        try {
            val server = createServer(spec, listener)
            created = server
            session = Session(gen, spec, server, sources, bytesReceived)
            server.start()
        } catch (e: IOException) {
            shutDown(created, sources)
            val message = "Could not listen on port ${spec.port}: ${e.message ?: e.javaClass.simpleName}"
            onLogWarning(message)
            postMain { onBindFailed(gen, spec, message) }
            return
        } catch (e: Throwable) {
            // Not a busy port, such as no thread left: waiting does not help, so no retry. The
            // next settings change, or off and on, tries again.
            shutDown(created, sources)
            val message = "Could not start: ${e.message ?: e.javaClass.simpleName}"
            onLogWarning(message)
            postMain { onServerStopped(gen, error = message) }
            return
        }
        if (generation.get() != gen) {
            // Superseded while binding: shut down immediately without exposing it.
            shutDown(created, sources)
            return
        }
        activeSession = session
        postMain { onServerStarted(session) }
    }

    private fun stopActiveServer() {
        val current = activeSession ?: return
        activeSession = null
        shutDown(current.server, current.sources)
    }

    private fun shutDown(server: ManagedRtmpServer?, sources: ConcurrentHashMap<UUID, ActiveEntry<S>>) {
        try {
            server?.stop()
        } catch (e: Exception) {
            onLogWarning("Stopping the RTMP server failed: $e")
        }
        for (key in sources.keys.toList()) {
            sources.remove(key)?.source?.close()
        }
    }

    // Disconnect thread.

    private fun disconnect(session: Session<S>, streamId: UUID, sessionId: Long, reason: String) {
        try {
            session.server.disconnectPublisher(streamId, sessionId, reason)
        } catch (e: Exception) {
            onLogWarning("Disconnecting an RTMP publisher failed: $e")
        }
    }

    // Main-thread callbacks (all generation-guarded).

    private fun onServerStarted(session: Session<S>) {
        if (session.generation != generation.get() || activeSession !== session) {
            return
        }
        cancelRetry()
        bindErrorShownForGen = -1L
        val connected = connectedIdsOf(session)
        onState(true, session.server.port, connected, null)
        onServerListening(connected)
        onNotify()
    }

    private fun onServerStopped(gen: Long, error: String?) {
        if (gen != generation.get() || activeSession != null) {
            return
        }
        onState(false, 0, emptySet(), error)
        if (error != null) {
            onToast("RTMP server: $error")
        }
        onNotify()
    }

    private fun onBindFailed(gen: Long, spec: IngestServerSpec, error: String) {
        if (gen != generation.get() || activeSession != null) {
            return
        }
        onState(false, 0, emptySet(), error)
        if (bindErrorShownForGen != gen) {
            bindErrorShownForGen = gen
            onToast("RTMP server: $error")
            onNotify()
        }
        cancelRetry()
        val retry = Runnable {
            pendingRetry = null
            if (gen == generation.get() && activeSession == null) {
                executeControl { applyState(gen, spec) }
            }
        }
        pendingRetry = retry
        postMainDelayed(BIND_RETRY_MILLIS, retry)
    }

    private fun handlePublishStarted(session: Session<S>, entry: ActiveEntry<S>) {
        if (session.generation != generation.get() || activeSession !== session || session.sources[entry.streamId] !== entry) {
            return
        }
        // A camera that fails and reconnects every few seconds says so once, not each time.
        if (toastLimiter.allow("connected" to entry.streamId)) {
            onToast("${entry.cameraName} connected")
        }
        onState(true, session.server.port, connectedIdsOf(session), null)
        onPublishStarted(entry.streamId)
        onNotify()
    }

    private fun handlePublishStopped(session: Session<S>, streamId: UUID, sessionId: Long, cameraName: String, reason: String) {
        if (session.generation != generation.get() || activeSession !== session) {
            return
        }
        val alreadyEnded = session.endedSessionIds.remove(sessionId)
        if (!alreadyEnded && reason != SERVER_STOP) {
            val message = if (reason.isNotEmpty()) "$cameraName disconnected ($reason)" else "$cameraName disconnected"
            if (toastLimiter.allow(Triple("stop", streamId, reason))) {
                onToast(message)
            }
        }
        onState(true, session.server.port, connectedIdsOf(session), null)
        onPublishStopped(streamId, reason)
        onNotify()
    }

    private fun handleSourceEnded(session: Session<S>, streamId: UUID, sessionId: Long, cameraName: String, reason: String) {
        if (session.generation != generation.get() || activeSession !== session) {
            return
        }
        val current = session.sources[streamId]
        if (current?.sessionId != sessionId) {
            return
        }
        session.sources.remove(streamId, current)
        session.endedSessionIds.add(sessionId)
        // Disconnect this exact publisher session so the camera reconnects automatically.
        executeDisconnect { disconnect(session, streamId, sessionId, reason) }
        if (toastLimiter.allow(Triple("ended", streamId, reason))) {
            onToast("$cameraName: $reason")
        }
        onState(true, session.server.port, connectedIdsOf(session), null)
        onNotify()
    }

    private fun cancelRetry() {
        pendingRetry?.let(removeMainCallback)
        pendingRetry = null
    }

    private fun connectedIdsOf(session: Session<S>): Set<UUID> =
        session.sources.entries.filter { !it.value.source.isEnded }.map { it.key }.toSet()

    companion object {
        const val SERVER_STOP = "Server stop"
        const val BIND_RETRY_MILLIS = 3_000L
    }
}
