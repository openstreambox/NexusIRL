package io.github.mesmerize08.nexusirl.stream

import android.content.Context
import android.media.AudioDeviceInfo
import io.github.mesmerize08.nexusirl.ingest.IngestController
import io.github.mesmerize08.nexusirl.ingest.IngestMicSelector
import io.github.mesmerize08.nexusirl.media.pipeline.Microphone
import io.github.mesmerize08.nexusirl.media.pipeline.MicrophoneManager
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * One selectable microphone: either an Android hardware input ([device]) or a connected network
 * camera's audio ([ingestStreamId]).
 */
data class AppMic(
    val id: String,
    val name: String,
    val device: AudioDeviceInfo? = null,
    val ingestStreamId: UUID? = null,
    internal val priority: Int = 10,
) {
    override fun toString(): String = name
}

/**
 * The connected microphones (network mics at the top, then hardware mics) and the one in use
 * (upstream `ModelAudio` mic state), for the whole app: capture follows it, and the mic picker,
 * scenes (`overrideMic`/`micId`) and remote control show and change it, also while not live.
 * Call from the main thread.
 */
object Microphones {
    private const val NETWORK_MIC_PRIORITY = 100

    private var manager: MicrophoneManager? = null
    private var store: SettingsStore? = null
    private var hardwareMics: List<Microphone> = emptyList()
    private var previousIds: Set<String> = emptySet()
    private var defaultMicId: String? = null
    private var autoSwitch = true
    private var sceneOverrideMicId: String? = null
    private var initialized = false
    private val listeners = mutableListOf<(AppMic?) -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val mutableMics = MutableStateFlow<List<AppMic>>(emptyList())
    val mics: StateFlow<List<AppMic>> = mutableMics

    private val mutableSelected = MutableStateFlow<AppMic?>(null)
    val selected: StateFlow<AppMic?> = mutableSelected

    fun start(context: Context) {
        if (manager != null) {
            return
        }
        val settingsStore = StreamController.settings(context)
        store = settingsStore
        defaultMicId = settingsStore.current.mics.defaultMic.takeIf { it.isNotEmpty() }
        manager = MicrophoneManager(context.applicationContext).also { microphones ->
            configure(microphones, settingsStore.current)
            microphones.preferred = settingsStore.current.mics.defaultMic
            microphones.start { mics, _ ->
                hardwareMics = mics
                recompute(if (initialized) IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED else IngestMicSelector.Reason.INIT)
                initialized = true
            }
        }
        // Follows the Bluetooth output only and auto switch settings.
        scope.launch { settingsStore.database.collect { database -> manager?.let { configure(it, database) } } }
    }

    private fun configure(microphones: MicrophoneManager, database: Database) {
        autoSwitch = database.mics.autoSwitch
        microphones.autoSwitch = database.mics.autoSwitch
        microphones.includeBluetooth = !database.debug.bluetoothOutputOnly
    }

    /** Upstream `manualSelectMicById`: picks [id] and remembers it. */
    fun select(id: String) {
        recompute(IngestMicSelector.Reason.MANUAL, manualId = id)
    }

    /** Upstream `switchMicIfNeededAfterNetworkCameraChange`: network mics connected or disconnected. */
    fun onIngestChanged() {
        if (manager == null) {
            return
        }
        recompute(IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED)
    }

    /** Upstream `switchMicIfNeededAfterSceneSwitch`: applies or clears the scene's mic override. */
    fun onSceneChanged(scene: SettingsScene?) {
        sceneOverrideMicId = scene?.takeIf { it.overrideMic && it.micId.isNotEmpty() }?.micId
        if (manager == null) {
            return
        }
        recompute(IngestMicSelector.Reason.SCENE_CHANGED)
    }

    fun addListener(listener: (AppMic?) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (AppMic?) -> Unit) {
        listeners -= listener
    }

    private fun recompute(reason: IngestMicSelector.Reason, manualId: String? = null) {
        val network = IngestController.networkMics().map { mic ->
            AppMic(id = mic.id, name = mic.name, ingestStreamId = mic.streamId, priority = NETWORK_MIC_PRIORITY)
        }
        val hardware = hardwareMics.map { mic ->
            AppMic(id = mic.id, name = mic.name, device = mic.device, priority = hardwarePriority(mic.type))
        }
        val combined = network + hardware
        val result = IngestMicSelector.choose(
            mics = combined,
            id = { it.id },
            priority = { it.priority },
            currentId = mutableSelected.value?.id,
            previousIds = previousIds,
            defaultMicId = defaultMicId,
            autoSwitch = autoSwitch,
            sceneOverrideMicId = sceneOverrideMicId,
            reason = reason,
            manualId = manualId,
        )
        previousIds = combined.map { it.id }.toSet()
        defaultMicId = result.defaultMicId
        mutableMics.value = combined
        mutableSelected.value = result.selected
        listeners.forEach { it(result.selected) }
        val settingsStore = store ?: return
        val selected = result.selected
        // Upstream `defaultMic` follows hardware selections; avoid persisting a transient network
        // mic id as defaultMic when a scene override is active.
        val toPersist = result.defaultMicId ?: selected?.id
        if (!toPersist.isNullOrEmpty() && toPersist != settingsStore.current.mics.defaultMic) {
            settingsStore.update { it.copy(mics = it.mics.copy(defaultMic = toPersist)) }
        }
    }

    private fun hardwarePriority(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> 40
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> 30
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> 20
        else -> 10
    }
}
