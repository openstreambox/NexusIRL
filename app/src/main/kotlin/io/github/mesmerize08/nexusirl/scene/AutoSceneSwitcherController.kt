// Port of Moblin/Various/Model/ModelAutoSceneSwitcher.swift and
// Moblin/Various/Model/ModelScene.swift (`isSceneVideoSourceActive`) @6c649424f.
package io.github.mesmerize08.nexusirl.scene

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.mesmerize08.nexusirl.core.clock.HostClock
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.SceneCamera
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.stream.StreamController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Thin Android controller connecting [AutoSceneSwitcher] to [StreamController], [IngestController],
 * [SettingsStore] and a once-per-second main-thread tick.
 *
 * Lifecycle: ticks while a switcher is selected AND the app is visible, live or recording (so
 * background streaming keeps switching scenes and leaving disconnected RTMP cameras, while an
 * idle backgrounded app does not spin a timer).
 *
 * Call from the main thread.
 */
object AutoSceneSwitcherController {
    private const val TAG = "AutoSceneSwitcher"
    private const val TICK_MILLIS = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    @SuppressLint("StaticFieldLeak") // Application context only.
    private var appContext: Context? = null
    private var store: SettingsStore? = null
    private var switcher: AutoSceneSwitcher? = null
    private var started = false

    private var uiVisible = false
    private var live = false
    private var recording = false
    private var ticking = false

    private val mutableCurrentSwitcherId = MutableStateFlow<UUID?>(null)
    val currentSwitcherId: StateFlow<UUID?> = mutableCurrentSwitcherId

    private val mutableActiveSwitcherName = MutableStateFlow<String?>(null)

    /** Name of the active switcher for the status row, or null when off or missing. */
    val activeSwitcherName: StateFlow<String?> = mutableActiveSwitcherName

    private val isRunningAllowed: Boolean
        get() = uiVisible || live || recording

    fun start(context: Context) {
        if (started) {
            return
        }
        started = true
        val app = context.applicationContext
        appContext = app
        val settingsStore = StreamController.settings(app)
        store = settingsStore
        val engine = AutoSceneSwitcher(
            clock = HostClock.system,
            readSwitchers = { settingsStore.current.autoSceneSwitchers },
            readScenes = { settingsStore.current.scenes },
            isSceneVideoSourceActive = { sceneId -> isSceneVideoSourceActive(settingsStore.current.scenes, sceneId) },
            selectScene = { sceneId -> StreamController.selectScene(app, sceneId) },
            selectedSceneId = { StreamController.selectedSceneId.value },
            log = { message -> Log.i(TAG, message) },
        )
        switcher = engine
        syncState(settingsStore.current)
        scope.launch {
            settingsStore.database.collect { database ->
                engine.onSettingsChanged()
                syncState(database)
            }
        }
        scope.launch {
            StreamController.selectedSceneId.collect { sceneId ->
                engine.onSelectedSceneChanged(sceneId)
            }
        }
    }

    /**
     * Selects [id] as the active switcher (or null to turn off) and persists it.
     * Returns false without modifying settings or state when [id] does not match any switcher.
     */
    fun setSwitcher(context: Context, id: UUID?): Boolean {
        start(context)
        val settingsStore = store ?: return false
        val engine = switcher ?: return false
        if (!engine.setSwitcher(id)) {
            return false
        }
        settingsStore.update { db ->
            if (db.autoSceneSwitchers.switcherId == id) {
                db
            } else {
                db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switcherId = id))
            }
        }
        syncState(settingsStore.current)
        return true
    }

    /** Deletes switcher [id], turning auto switching off if it was the selected one. */
    fun deleteSwitcher(context: Context, id: UUID) {
        start(context)
        val settingsStore = store ?: return
        settingsStore.update { db ->
            val remaining = db.autoSceneSwitchers.switchers.filterNot { it.id == id }
            val nextId = if (db.autoSceneSwitchers.switcherId == id) null else db.autoSceneSwitchers.switcherId
            db.copy(autoSceneSwitchers = db.autoSceneSwitchers.copy(switcherId = nextId, switchers = remaining))
        }
        syncState(settingsStore.current)
    }

    /** Updates app visibility / capture state (main thread). */
    fun updateLifecycle(context: Context, uiVisible: Boolean, live: Boolean, recording: Boolean) {
        start(context)
        this.uiVisible = uiVisible
        this.live = live
        this.recording = recording
        updateTicker()
    }

    /** Called after settings are replaced by an import (main thread). */
    fun onSettingsImported(context: Context) {
        start(context)
        switcher?.onSettingsChanged(reset = true)
        store?.current?.let(::syncState)
    }

    /** Called by [StreamController.selectScene], also when [sceneId] is already on air (main thread). */
    fun onSceneSelected(sceneId: UUID) {
        switcher?.onSceneSelected(sceneId)
    }

    /** Called by [StreamController.onIngestChanged] when an RTMP publisher starts, stops or ends. */
    fun onIngestChanged(context: Context) {
        start(context)
        if (isRunningAllowed) {
            switcher?.onVideoSourceDisconnected()
        }
    }

    /**
     * Matches Moblin's `isSceneVideoSourceActive`: phone cameras and "None" count as active.
     *
     * For RTMP scenes we query [IngestController.isStreamVideoAvailable] (video config, no
     * gap since a key frame that a decoder can start or go on from, and video within 5 s):
     * `isStreamReady` stays false off-air because decoding is lazy, while `isStreamConnected`
     * alone would accept an audio-only or stalled publisher.
     */
    internal fun isSceneVideoSourceActive(scenes: List<SettingsScene>, sceneId: UUID): Boolean {
        val scene = scenes.firstOrNull { it.enabled && it.id == sceneId } ?: return false
        return when (scene.camera) {
            SceneCamera.BACK, SceneCamera.FRONT, SceneCamera.NONE -> true
            SceneCamera.RTMP -> IngestController.isStreamVideoAvailable(scene.rtmpCameraId)
        }
    }

    private fun syncState(database: Database) {
        val id = switcher?.currentSwitcherId
        mutableCurrentSwitcherId.value = id
        mutableActiveSwitcherName.value = id?.let { selectedId ->
            database.autoSceneSwitchers.switchers.firstOrNull { it.id == selectedId }?.name
        }
        updateTicker()
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!AutoSceneSwitcher.shouldTick(switcher?.currentSwitcherId, uiVisible, live, recording)) {
                ticking = false
                return
            }
            switcher?.update()
            if (ticking && AutoSceneSwitcher.shouldTick(switcher?.currentSwitcherId, uiVisible, live, recording)) {
                mainHandler.postDelayed(this, TICK_MILLIS)
            } else {
                ticking = false
            }
        }
    }

    private fun updateTicker() {
        val shouldTick = AutoSceneSwitcher.shouldTick(switcher?.currentSwitcherId, uiVisible, live, recording)
        if (shouldTick && !ticking) {
            ticking = true
            mainHandler.postDelayed(tickRunnable, TICK_MILLIS)
        } else if (!shouldTick && ticking) {
            ticking = false
            mainHandler.removeCallbacks(tickRunnable)
        }
    }
}
