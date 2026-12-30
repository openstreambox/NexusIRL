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

/**
 * Android [TextToSpeech] implementation of [SpeechSpeaker] with transient ducking audio focus,
 * [AudioAttributes.ALLOW_CAPTURE_BY_NONE] (so TTS never enters shared phone audio capture), and
 * automatic Bluetooth/headset route tracking.
 */
class AndroidSpeechSpeaker(
    context: Context,
    private val onReady: () -> Unit,
    private val onStatusChanged: (SpeechEngineStatus, List<DeviceSpeechVoice>) -> Unit,
    private val onAudioOutputChanged: (isBluetoothOutput: Boolean) -> Unit,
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
    var isBluetoothOutput: Boolean = queryBluetoothOutput()
        private set

    private var hasAudioFocus = false
    private var activeUtteranceId: String? = null
    private var activeOnFinished: (() -> Unit)? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                val callback = synchronized(lock) {
                    val pending = activeOnFinished
                    activeUtteranceId = null
                    activeOnFinished = null
                    tts?.stop()
                    abandonFocusLocked()
                    pending
                }
                callback?.invoke()
            }
        }
    }

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AUDIO_ATTRIBUTES)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshAudioOutput()

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshAudioOutput()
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

    private fun refreshAudioOutput() {
        val bt = queryBluetoothOutput()
        isBluetoothOutput = bt
        onAudioOutputChanged(bt)
    }

    private fun queryBluetoothOutput(): Boolean {
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return false
        return devices.any { isBluetoothOutputType(it.type) }
    }

    private fun handleInit(initStatus: Int) {
        synchronized(lock) {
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
                onStatusChanged(SpeechEngineStatus.UNAVAILABLE, emptyList())
                return
            }
            try {
                engine.setAudioAttributes(AUDIO_ATTRIBUTES)
                engine.setOnUtteranceProgressListener(progressListener)
                val (mapped, objects) = loadVoices(engine)
                cachedVoices = mapped
                voiceObjects = objects
                status = if (mapped.isEmpty()) SpeechEngineStatus.NO_VOICES else SpeechEngineStatus.READY
            } catch (e: Exception) {
                android.util.Log.w(TAG, "TextToSpeech init setup failed: $e")
                cachedVoices = emptyList()
                voiceObjects = emptyMap()
                status = SpeechEngineStatus.UNAVAILABLE
            }
        }
        onStatusChanged(status, cachedVoices)
        if (status == SpeechEngineStatus.READY) {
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
            // Minimal engines may not expose getVoices() yet still speak the default locale.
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

        override fun onDone(utteranceId: String?) = completeUtterance(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = completeUtterance(utteranceId)

        override fun onError(utteranceId: String?, errorCode: Int) {
            android.util.Log.w(TAG, "TTS utterance error $errorCode")
            completeUtterance(utteranceId)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) = completeUtterance(utteranceId)
    }

    private fun completeUtterance(utteranceId: String?) {
        val callback = synchronized(lock) {
            if (utteranceId == null || utteranceId != activeUtteranceId) {
                return
            }
            activeUtteranceId = null
            activeOnFinished.also { activeOnFinished = null }
        }
        callback?.invoke()
    }

    override fun availableVoices(): List<DeviceSpeechVoice> = cachedVoices

    override fun speak(text: String, voiceId: String?, languageCode: String, rate: Float, volume: Float, onFinished: () -> Unit) {
        val failed = synchronized(lock) {
            val engine = tts
            if (isShutdown || engine == null || status != SpeechEngineStatus.READY) {
                true
            } else {
                if (!requestFocusLocked()) {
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
                            true
                        } else {
                            false
                        }
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "TTS speak failed: $e")
                        activeUtteranceId = null
                        activeOnFinished = null
                        true
                    }
                }
            }
        }
        if (failed) {
            onFinished()
        }
    }

    override fun stop() {
        synchronized(lock) {
            activeUtteranceId = null
            activeOnFinished = null
            runCatching { tts?.stop() }
            abandonFocusLocked()
        }
    }

    override fun onIdle() {
        synchronized(lock) {
            if (activeUtteranceId == null) {
                abandonFocusLocked()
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
            abandonFocusLocked()
            status = SpeechEngineStatus.IDLE
        }
        if (monitorsRegistered) {
            monitorsRegistered = false
            runCatching { audioManager?.unregisterAudioDeviceCallback(deviceCallback) }
            runCatching { appContext.unregisterReceiver(noisyReceiver) }
        }
        onStatusChanged(SpeechEngineStatus.IDLE, emptyList())
    }

    private fun requestFocusLocked(): Boolean {
        if (hasAudioFocus) {
            return true
        }
        val manager = audioManager ?: return true
        val granted = runCatching { manager.requestAudioFocus(focusRequest) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            hasAudioFocus = true
            return true
        }
        return false
    }

    private fun abandonFocusLocked() {
        if (!hasAudioFocus) {
            return
        }
        hasAudioFocus = false
        runCatching { audioManager?.abandonAudioFocusRequest(focusRequest) }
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

        internal fun isBluetoothOutputType(type: Int): Boolean {
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                type == AudioDeviceInfo.TYPE_HEARING_AID
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)
            ) {
                return true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && type == AudioDeviceInfo.TYPE_BLE_BROADCAST) {
                return true
            }
            return false
        }
    }
}
