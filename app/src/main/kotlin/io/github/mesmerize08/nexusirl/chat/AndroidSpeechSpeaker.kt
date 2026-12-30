package io.github.mesmerize08.nexusirl.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.ContextCompat
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechPolicy
import io.github.mesmerize08.nexusirl.chat.speech.SpeechSpeaker
import io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechVoiceResolver
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Lifecycle state of Android's on-device [TextToSpeech] engine. */
enum class SpeechEngineStatus {
    IDLE,
    LOADING,
    READY,
    NO_VOICES,
    UNAVAILABLE,
}

/** Terminal callback outcome for one Android [TextToSpeech] utterance. */
enum class UtteranceOutcome {
    DONE,
    ERROR,
    STOPPED,
}

/**
 * Pure, fail-closed Bluetooth route confirmation helpers.
 *
 * On Android 13+ (API 33+), `AudioManager.getAudioDevicesForAttributes(AUDIO_ATTRIBUTES)` reports
 * the exact route Android selects for our speech attributes; we require a non-empty list where
 * every routed device is a Bluetooth output (a mixed Bluetooth+speaker route fails closed).
 * On Android 10 to 12 (API 29–32), `getAudioDevicesForAttributes` is unavailable, so we require a
 * connected Bluetooth output with A2DP or SCO active, speakerphone off, and no competing wired/USB
 * output that could silently take precedence.
 */
internal object BluetoothOutputRoute {
    fun isBluetoothOutputType(type: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID
        ) {
            return true
        }
        if (sdkInt >= Build.VERSION_CODES.S &&
            (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
        ) {
            return true
        }
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU && type == AudioDeviceInfo.TYPE_BLE_BROADCAST) {
            return true
        }
        return false
    }

    private fun isCompetingExternalOutputType(type: Int, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
            type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
            type == AudioDeviceInfo.TYPE_HDMI ||
            type == AudioDeviceInfo.TYPE_HDMI_ARC
        ) {
            return true
        }
        return sdkInt >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_HDMI_EARC
    }

    fun isConfirmedApi33(routedDeviceTypes: List<Int>, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        routedDeviceTypes.isNotEmpty() && routedDeviceTypes.all { isBluetoothOutputType(it, sdkInt) }

    fun isConfirmedLegacy(
        connectedOutputTypes: List<Int>,
        bluetoothA2dpOn: Boolean,
        bluetoothScoOn: Boolean,
        speakerphoneOn: Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (speakerphoneOn || (!bluetoothA2dpOn && !bluetoothScoOn)) {
            return false
        }
        if (connectedOutputTypes.any { isCompetingExternalOutputType(it, sdkInt) }) {
            return false
        }
        return connectedOutputTypes.any { isBluetoothOutputType(it, sdkInt) }
    }
}

/**
 * Fail-closed transient audio focus guard: exceptions and missing audio services are treated as
 * refusals, and focus is released after every utterance.
 */
internal class TransientAudioFocus(private val request: () -> Int, private val abandon: () -> Unit) {
    private var held = false

    val isHeld: Boolean
        get() = held

    fun acquire(): Boolean {
        if (held) {
            return true
        }
        val granted = try {
            request() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (e: Throwable) {
            false
        }
        if (granted) {
            held = true
        }
        return granted
    }

    fun release() {
        if (!held) {
            return
        }
        held = false
        runCatching { abandon() }
    }
}

/**
 * Android [TextToSpeech] implementation of [SpeechSpeaker] with fail-closed transient ducking
 * audio focus (released after every utterance), [AudioAttributes.ALLOW_CAPTURE_BY_NONE] (so TTS
 * never enters shared phone audio capture), and active Bluetooth route confirmation.
 */
class AndroidSpeechSpeaker(
    context: Context,
    private val onReady: () -> Unit,
    private val onStatusChanged: (SpeechEngineStatus, List<DeviceSpeechVoice>) -> Unit,
    private val onAudioOutputChanged: (isBluetoothOutput: Boolean) -> Unit,
    internal val onUtteranceOutcome: ((UtteranceOutcome) -> Unit)? = null,
) : SpeechSpeaker {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val utteranceCounter = AtomicLong(0)

    private var tts: TextToSpeech? = null
    private var voiceObjects: Map<String, Voice> = emptyMap()

    @Volatile
    private var cachedVoices: List<DeviceSpeechVoice> = emptyList()

    @Volatile
    private var isShutdown = false

    @Volatile
    var status: SpeechEngineStatus = SpeechEngineStatus.LOADING
        private set

    @Volatile
    var isBluetoothOutput: Boolean = queryBluetoothOutput(audioManager)
        private set

    private var activeUtteranceId: String? = null
    private var activeOnFinished: (() -> Unit)? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val callback = synchronized(lock) {
                    val pending = activeOnFinished
                    activeUtteranceId = null
                    activeOnFinished = null
                    runCatching { tts?.stop() }
                    focus.release()
                    pending
                }
                if (callback != null) {
                    onUtteranceOutcome?.invoke(UtteranceOutcome.STOPPED)
                    callback.invoke()
                }
            }
        }
    }

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AUDIO_ATTRIBUTES)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

    private val focus = TransientAudioFocus(
        request = {
            val manager = audioManager ?: return@TransientAudioFocus AudioManager.AUDIOFOCUS_REQUEST_FAILED
            manager.requestAudioFocus(focusRequest)
        },
        abandon = { audioManager?.abandonAudioFocusRequest(focusRequest) },
    )

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioOutput()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshAudioOutput()
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                refreshAudioOutput()
            }
        }
    }

    private var monitorsRegistered = false

    init {
        onStatusChanged(SpeechEngineStatus.LOADING, emptyList())
        registerRouteMonitors()
        onAudioOutputChanged(isBluetoothOutput)
        try {
            tts = TextToSpeech(appContext) { initStatus -> handleInit(initStatus) }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to create TextToSpeech engine: $e")
            status = SpeechEngineStatus.UNAVAILABLE
            onStatusChanged(SpeechEngineStatus.UNAVAILABLE, emptyList())
        }
    }

    private fun registerRouteMonitors() {
        if (monitorsRegistered) {
            return
        }
        try {
            audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            monitorsRegistered = true
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Failed to register audio route monitors: $e")
        }
    }

    private fun refreshAudioOutput(): Boolean {
        val bt = queryBluetoothOutput(audioManager)
        isBluetoothOutput = bt
        onAudioOutputChanged(bt)
        return bt
    }

    private fun handleInit(initStatus: Int) {
        val wakeQueue = synchronized(lock) {
            if (isShutdown) {
                tts?.shutdown()
                tts = null
                return
            }
            val engine = tts
            if (initStatus != TextToSpeech.SUCCESS || engine == null) {
                status = SpeechEngineStatus.UNAVAILABLE
                cachedVoices = emptyList()
                voiceObjects = emptyMap()
                false
            } else {
                try {
                    engine.setAudioAttributes(AUDIO_ATTRIBUTES)
                    engine.setOnUtteranceProgressListener(progressListener)
                    val (mapped, objects) = loadVoices(engine)
                    cachedVoices = mapped
                    voiceObjects = objects
                    // Automatic selection uses installed offline voices only; if none exist, report NO_VOICES.
                    status = if (mapped.any { !it.isNetworkRequired }) SpeechEngineStatus.READY else SpeechEngineStatus.NO_VOICES
                    mapped.isNotEmpty()
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "TextToSpeech init setup failed: $e")
                    cachedVoices = emptyList()
                    voiceObjects = emptyMap()
                    status = SpeechEngineStatus.UNAVAILABLE
                    false
                }
            }
        }
        onStatusChanged(status, cachedVoices)
        if (wakeQueue) {
            onReady()
        }
    }

    private fun loadVoices(engine: TextToSpeech): Pair<List<DeviceSpeechVoice>, Map<String, Voice>> {
        val rawVoices = runCatching { engine.voices }.getOrNull().orEmpty()
        val objects = LinkedHashMap<String, Voice>()
        val mapped = mutableListOf<DeviceSpeechVoice>()
        for (voice in rawVoices) {
            val locale = voice.locale ?: continue
            val code = TextToSpeechVoiceResolver.normalizeLanguageCode(locale.language)
            if (code.isEmpty()) {
                continue
            }
            val features = runCatching { voice.features }.getOrNull().orEmpty()
            if (TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in features) {
                continue
            }
            objects[voice.name] = voice
            mapped += DeviceSpeechVoice(
                id = voice.name,
                languageTag = locale.toLanguageTag(),
                languageCode = code,
                displayName = TextToSpeechVoiceResolver.formatVoiceDisplayName(voice.name, locale, voice.isNetworkConnectionRequired),
                isNetworkRequired = voice.isNetworkConnectionRequired,
            )
        }
        if (mapped.isEmpty()) {
            // Minimal engines may not expose getVoices() yet still speak the default locale offline.
            val fallbackLocale = runCatching { engine.defaultVoice?.locale }.getOrNull() ?: Locale.getDefault()
            val availability = runCatching { engine.isLanguageAvailable(fallbackLocale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (availability >= TextToSpeech.LANG_AVAILABLE) {
                val code = TextToSpeechVoiceResolver.normalizeLanguageCode(fallbackLocale.language)
                if (code.isNotEmpty()) {
                    mapped += DeviceSpeechVoice(
                        id = "",
                        languageTag = fallbackLocale.toLanguageTag(),
                        languageCode = code,
                        displayName = fallbackLocale.displayName.ifBlank { code },
                        isNetworkRequired = false,
                    )
                }
            }
        }
        mapped.sortWith(compareBy<DeviceSpeechVoice> { it.isNetworkRequired }.thenBy { it.displayName.lowercase(Locale.ROOT) })
        return mapped to objects
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) = completeUtterance(utteranceId, UtteranceOutcome.DONE)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = completeUtterance(utteranceId, UtteranceOutcome.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) {
            android.util.Log.w(TAG, "TTS utterance error $errorCode")
            completeUtterance(utteranceId, UtteranceOutcome.ERROR)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) = completeUtterance(utteranceId, UtteranceOutcome.STOPPED)
    }

    private fun completeUtterance(utteranceId: String?, outcome: UtteranceOutcome) {
        val callback = synchronized(lock) {
            if (utteranceId == null || utteranceId != activeUtteranceId) {
                return
            }
            activeUtteranceId = null
            // Release transient audio focus after every utterance.
            focus.release()
            activeOnFinished.also { activeOnFinished = null }
        }
        onUtteranceOutcome?.invoke(outcome)
        callback?.invoke()
    }

    override fun isReady(): Boolean = status == SpeechEngineStatus.READY || status == SpeechEngineStatus.NO_VOICES

    override fun isOutputBluetoothConfirmed(): Boolean = refreshAudioOutput()

    override fun availableVoices(): List<DeviceSpeechVoice> = cachedVoices

    override fun speak(text: String, voiceId: String?, languageCode: String, rate: Float, volume: Float, onFinished: () -> Unit) {
        val failed = synchronized(lock) {
            val engine = tts
            val canSpeak = status == SpeechEngineStatus.READY ||
                (status == SpeechEngineStatus.NO_VOICES && !voiceId.isNullOrEmpty() && voiceObjects.containsKey(voiceId))
            if (isShutdown || engine == null || !canSpeak) {
                true
            } else if (!focus.acquire()) {
                true
            } else {
                val id = "tts-${utteranceCounter.incrementAndGet()}"
                activeUtteranceId = id
                activeOnFinished = onFinished
                try {
                    engine.setAudioAttributes(AUDIO_ATTRIBUTES)
                    val selectedVoice = voiceId?.takeIf { it.isNotEmpty() }?.let { voiceObjects[it] }
                    if (selectedVoice != null) {
                        engine.voice = selectedVoice
                    } else {
                        engine.language = Locale.forLanguageTag(languageCode)
                    }
                    engine.setSpeechRate(SpeechPolicy.moblinRateToAndroidSpeechRate(rate))
                    val params = Bundle().apply {
                        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.3f, 1.0f))
                    }
                    val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, id)
                    if (result != TextToSpeech.SUCCESS) {
                        activeUtteranceId = null
                        activeOnFinished = null
                        focus.release()
                        true
                    } else {
                        false
                    }
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "TTS speak failed: $e")
                    activeUtteranceId = null
                    activeOnFinished = null
                    focus.release()
                    true
                }
            }
        }
        if (failed) {
            onUtteranceOutcome?.invoke(UtteranceOutcome.ERROR)
            onFinished()
        }
    }

    override fun stop() {
        synchronized(lock) {
            activeUtteranceId = null
            activeOnFinished = null
            runCatching { tts?.stop() }
            focus.release()
        }
    }

    override fun onIdle() {
        synchronized(lock) {
            if (activeUtteranceId == null) {
                focus.release()
            }
        }
    }

    fun shutdown() {
        synchronized(lock) {
            isShutdown = true
            activeUtteranceId = null
            activeOnFinished = null
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            cachedVoices = emptyList()
            voiceObjects = emptyMap()
            focus.release()
            status = SpeechEngineStatus.IDLE
        }
        if (monitorsRegistered) {
            monitorsRegistered = false
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
        }
        onStatusChanged(SpeechEngineStatus.IDLE, emptyList())
    }

    companion object {
        private const val TAG = "AndroidSpeechSpeaker"

        /**
         * Speech audio attributes: `USAGE_ASSISTANT` + `CONTENT_TYPE_SPEECH` routes through the
         * active headset/earpiece/Bluetooth output without forcing low-quality call mode, and
         * `ALLOW_CAPTURE_BY_NONE` excludes TTS playback from Android's shared-audio
         * (`AudioPlaybackCapture`) path.
         */
        val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()

        fun isBluetoothOutputConfirmed(context: Context): Boolean =
            queryBluetoothOutput(context.applicationContext.getSystemService(AudioManager::class.java))

        private fun queryBluetoothOutput(manager: AudioManager?): Boolean {
            if (manager == null) {
                return false
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val routed = manager.getAudioDevicesForAttributes(AUDIO_ATTRIBUTES).map { it.type }
                    BluetoothOutputRoute.isConfirmedApi33(routed)
                } else {
                    val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
                    @Suppress("DEPRECATION")
                    BluetoothOutputRoute.isConfirmedLegacy(
                        connectedOutputTypes = outputs,
                        bluetoothA2dpOn = manager.isBluetoothA2dpOn,
                        bluetoothScoOn = manager.isBluetoothScoOn,
                        speakerphoneOn = manager.isSpeakerphoneOn,
                    )
                }
            } catch (e: Exception) {
                false
            }
        }
    }
}
