// Port of Moblin/Various/Model/ModelTextToSpeech.swift @6c649424f.
package io.github.mesmerize08.nexusirl.chat

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import io.github.mesmerize08.nexusirl.chat.speech.ChatSpeechState
import io.github.mesmerize08.nexusirl.chat.speech.ChatTextToSpeech
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.LanguageDetector
import io.github.mesmerize08.nexusirl.chat.speech.SpeechPolicy
import io.github.mesmerize08.nexusirl.chat.speech.SpeechScheduler
import io.github.mesmerize08.nexusirl.chat.speech.SpeechSpeaker
import io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechVoiceResolver
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.QuickButtonType
import io.github.mesmerize08.nexusirl.settings.SettingsChat
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.stream.StreamController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Process-wide controller for reading chat aloud through Android's `TextToSpeech` engine.
 *
 * Uses the application context and its own background handler thread so speech continues while
 * live with the screen off (kept alive by `StreamingService`). When chat text-to-speech is off
 * and the settings screen is closed, no TTS engine or audio callbacks are held.
 */
@SuppressLint("StaticFieldLeak") // Holds only the application context.
object ChatSpeechController {
    private val mutableState = MutableStateFlow(ChatSpeechState())
    val state: StateFlow<ChatSpeechState> = mutableState

    private val mutableEngineStatus = MutableStateFlow(SpeechEngineStatus.IDLE)
    val engineStatus: StateFlow<SpeechEngineStatus> = mutableEngineStatus

    private val mutableAvailableVoices = MutableStateFlow<List<DeviceSpeechVoice>>(emptyList())
    val availableVoices: StateFlow<List<DeviceSpeechVoice>> = mutableAvailableVoices

    private val mutableBluetoothOutput = MutableStateFlow(false)
    val isBluetoothOutput: StateFlow<Boolean> = mutableBluetoothOutput

    private val mutableLanguageDetectionAvailable = MutableStateFlow<Boolean?>(null)
    val languageDetectionAvailable: StateFlow<Boolean?> = mutableLanguageDetectionAvailable

    private var appContext: Context? = null
    private var store: SettingsStore? = null
    private var scope: CoroutineScope? = null
    private var handlerThread: HandlerThread? = null
    private var scheduler: SpeechScheduler? = null
    private var languageDetector: LanguageDetector? = null
    private var androidSpeaker: AndroidSpeechSpeaker? = null
    private var speaker: SpeechSpeaker? = null
    private var engine: ChatTextToSpeech? = null
    private var settingsScreenOpenCount = 0

    /** Debug/test override for injecting a deterministic speaker in instrumentation tests. */
    @Volatile
    internal var speakerOverride: SpeechSpeaker? = null

    /** Debug/test override for injecting a deterministic language detector in tests. */
    @Volatile
    internal var languageDetectorOverride: LanguageDetector? = null

    fun start(context: Context) {
        if (scope != null) {
            return
        }
        val app = context.applicationContext
        appContext = app
        // Nothing is being spoken yet, so any rendered message was left by a killed process.
        EngineSpeech.audioDir(app.cacheDir).deleteRecursively()
        val settings = StreamController.settings(app)
        store = settings
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope
        newScope.launch {
            settings.database.collect(::onDatabaseChanged)
        }
    }

    /** Keeps the TTS engine alive while the user is browsing or previewing voices in settings. */
    fun openSettingsScreen(context: Context) {
        start(context)
        settingsScreenOpenCount += 1
        ensureEngine()
        store?.current?.let(::applyConfig)
        probeLanguageDetector()
    }

    fun closeSettingsScreen() {
        settingsScreenOpenCount = (settingsScreenOpenCount - 1).coerceAtLeast(0)
        val database = store?.current ?: return
        if (!shouldHoldEngine(database)) {
            teardownEngine()
        }
    }

    fun onPost(post: ChatPost, live: Boolean) {
        val database = store?.current ?: return
        val effectivePost = if (post.live == live) post else post.copy(live = live)
        val bluetoothConfirmed = if (database.chat.textToSpeechBluetoothSpeakerOnly) {
            speaker?.isOutputBluetoothConfirmed() ?: appContext?.let(AndroidSpeechSpeaker::isBluetoothOutputConfirmed) ?: false
        } else {
            mutableBluetoothOutput.value
        }
        if (!SpeechPolicy.isEnabledForMessage(database.chat, effectivePost, bluetoothConfirmed)) {
            return
        }
        val message = SpeechPolicy.cleanMessageText(effectivePost, sayEmotes = database.chat.textToSpeechSayEmotes)
        if (message.isEmpty()) {
            return
        }
        ensureEngine()
        applyConfig(database)
        engine?.say(
            messageId = effectivePost.messageId,
            user = effectivePost.displayName.ifBlank { effectivePost.user },
            userId = effectivePost.userId,
            message = message,
            isRedemption = effectivePost.isRedemption(),
        )
    }

    fun deleteMessage(messageId: String) {
        engine?.deleteMessage(messageId)
    }

    fun deleteUser(userId: String) {
        engine?.deleteUser(userId)
    }

    fun skipCurrentMessage() {
        engine?.skipCurrentMessage()
    }

    fun clearQueue() {
        engine?.reset(running = true)
    }

    fun reset() {
        engine?.reset(running = true)
    }

    fun setPaused(paused: Boolean) {
        if (paused) {
            engine?.pause()
        } else {
            engine?.play()
        }
    }

    /** Queues Moblin's localized sample phrase through [ChatTextToSpeech] without dropping or blocking chat. */
    fun previewVoice(context: Context, languageCode: String, voiceId: String?, rate: Float, volume: Float) {
        start(context)
        ensureEngine()
        val text = TextToSpeechVoiceResolver.testMessage(languageCode)
        engine?.sayVoicePreview(
            languageCode = languageCode,
            voiceId = voiceId,
            rate = rate,
            volume = volume,
            text = text,
        )
    }

    /** Stops and releases everything (used in tests and when turning TTS off). */
    internal fun teardownForTest() {
        settingsScreenOpenCount = 0
        teardownEngine()
    }

    private fun shouldHoldEngine(database: Database): Boolean =
        (database.chat.enabled && database.chat.textToSpeechEnabled) || settingsScreenOpenCount > 0

    private fun onDatabaseChanged(database: Database) {
        val pausedButton = database.quickButtons.firstOrNull { it.type == QuickButtonType.PAUSE_TTS }?.isOn == true
        if (!shouldHoldEngine(database)) {
            teardownEngine()
            return
        }
        val wasHolding = engine != null
        ensureEngine()
        applyConfig(database)
        if (!wasHolding || mutableState.value.paused != pausedButton) {
            setPaused(pausedButton)
        }
        if (!database.chat.textToSpeechEnabled || !SpeechPolicy.isOutputAllowed(database.chat, mutableBluetoothOutput.value)) {
            engine?.reset(running = true)
        }
    }

    private fun applyConfig(database: Database) {
        val stream = database.selectedStream
        val mentions = SpeechPolicy.streamerMentions(
            twitchChannelName = stream?.twitchChannelName.orEmpty(),
            kickChannelName = stream?.kickChannelName.orEmpty(),
        )
        engine?.applySettings(database.chat, mentions)
    }

    private fun ensureEngine() {
        if (engine != null) {
            return
        }
        val context = appContext ?: return
        val thread = HandlerThread("chat-tts").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)
        val threadScheduler = object : SpeechScheduler {
            override fun execute(task: () -> Unit) {
                if (Thread.currentThread() === thread) {
                    task()
                } else {
                    handler.post(task)
                }
            }

            override fun schedule(delayMillis: Long, task: () -> Unit): SpeechScheduler.Cancellable {
                val runnable = Runnable(task)
                handler.postDelayed(runnable, delayMillis)
                return object : SpeechScheduler.Cancellable {
                    override fun cancel() {
                        handler.removeCallbacks(runnable)
                    }
                }
            }
        }
        scheduler = threadScheduler

        val detector = languageDetectorOverride ?: AndroidLanguageDetector(context)
        languageDetector = detector

        val override = speakerOverride
        val activeSpeaker: SpeechSpeaker = if (override != null) {
            val voices = override.availableVoices()
            mutableAvailableVoices.value = voices
            mutableEngineStatus.value = if (voices.any { !it.isNetworkRequired }) {
                SpeechEngineStatus.READY
            } else {
                SpeechEngineStatus.NO_VOICES
            }
            override
        } else {
            AndroidSpeechSpeaker(
                context = context,
                onReady = { engine?.onEngineReady() },
                onStatusChanged = { status, voices ->
                    mutableEngineStatus.value = status
                    mutableAvailableVoices.value = voices
                },
                onAudioOutputChanged = { isBt ->
                    mutableBluetoothOutput.value = isBt
                    val chat = store?.current?.chat ?: SettingsChat()
                    if (chat.textToSpeechEnabled && !SpeechPolicy.isOutputAllowed(chat, isBt)) {
                        engine?.reset(running = true)
                    }
                },
            ).also { androidSpeaker = it }
        }
        speaker = activeSpeaker

        engine = ChatTextToSpeech(
            speaker = activeSpeaker,
            scheduler = threadScheduler,
            languageDetector = detector,
            onStateChanged = { mutableState.value = it },
        )
        store?.current?.let(::applyConfig)
        probeLanguageDetector()
    }

    private fun probeLanguageDetector() {
        val detector = languageDetector as? AndroidLanguageDetector ?: return
        val threadScheduler = scheduler ?: return
        threadScheduler.execute {
            detector.probe()
            mutableLanguageDetectionAvailable.value = detector.available.value
        }
    }

    private fun teardownEngine() {
        engine?.reset(running = false)
        engine = null
        androidSpeaker?.shutdown()
        androidSpeaker = null
        speaker?.stop()
        speaker = null
        scheduler = null
        handlerThread?.quitSafely()
        handlerThread = null
        languageDetector = null
        mutableState.value = ChatSpeechState()
        mutableEngineStatus.value = SpeechEngineStatus.IDLE
        mutableAvailableVoices.value = emptyList()
    }
}
