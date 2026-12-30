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
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechSpeaker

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
 * Pure, fail-closed Bluetooth route helpers.
 *
 * [isConfirmed] judges a route Android reports: it requires a non-empty list where every routed
 * device is a Bluetooth output (a mixed Bluetooth+speaker route fails closed). It decides whether
 * [BluetoothOnlyPlayback] may be heard, and on Android 13+ also whether a message is worth
 * preparing. On Android 10 to 12 (API 29–32) there is no route to ask for before playing, so
 * [isPossibleLegacy] only rules out what cannot work: it stays true while a headset is connected
 * and media plays on the phone.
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

    fun isConfirmed(routedDeviceTypes: List<Int>, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        routedDeviceTypes.isNotEmpty() && routedDeviceTypes.all { isBluetoothOutputType(it, sdkInt) }

    fun isPossibleLegacy(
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
 * never enters shared phone audio capture). [EngineSpeech] speaks the messages.
 */
class AndroidSpeechSpeaker internal constructor(
    context: Context,
    private val onReady: () -> Unit,
    private val onStatusChanged: (SpeechEngineStatus, List<DeviceSpeechVoice>) -> Unit,
    private val onAudioOutputChanged: (isBluetoothOutput: Boolean) -> Unit,
    internal val onUtteranceOutcome: ((UtteranceOutcome) -> Unit)? = null,
    private val openTrack: (SpeechAudioFormat, Float) -> SpeechTrack = { format, volume ->
        AndroidSpeechTrack(format, volume, AUDIO_ATTRIBUTES)
    },
) : SpeechSpeaker {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var tts: TextToSpeech? = null

    @Volatile
    private var isShutdown = false

    @Volatile
    var status: SpeechEngineStatus = SpeechEngineStatus.LOADING
        private set

    @Volatile
    var isBluetoothOutput: Boolean = queryBluetoothOutput(audioManager)
        private set

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                speech.interrupt()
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

    private val speech = EngineSpeech(
        audioDir = EngineSpeech.audioDir(appContext.cacheDir),
        focus = focus,
        openTrack = { format, volume -> openTrack(format, volume) },
        onOutcome = { outcome ->
            if (outcome == UtteranceOutcome.ERROR) {
                android.util.Log.w(TAG, "TTS message was not spoken to its end")
            }
            onUtteranceOutcome?.invoke(outcome)
        },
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
                // Sent shortly before Android moves to the phone speaker.
                speech.interrupt(bluetoothOnly = true)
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
                false
            } else {
                try {
                    engine.setAudioAttributes(AUDIO_ATTRIBUTES)
                    engine.setOnUtteranceProgressListener(progressListener)
                    speech.attach(AndroidSpeechEngine(engine))
                    // Automatic selection uses installed offline voices only; if none exist, report NO_VOICES.
                    status = if (speech.voices.any { !it.isNetworkRequired }) {
                        SpeechEngineStatus.READY
                    } else {
                        SpeechEngineStatus.NO_VOICES
                    }
                    speech.voices.isNotEmpty()
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "TextToSpeech init setup failed: $e")
                    speech.detach()
                    status = SpeechEngineStatus.UNAVAILABLE
                    false
                }
            }
        }
        onStatusChanged(status, speech.voices)
        if (wakeQueue) {
            onReady()
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) = speech.onEngineDone(utteranceId)

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) = speech.finish(utteranceId, UtteranceOutcome.ERROR)

        override fun onError(utteranceId: String?, errorCode: Int) {
            android.util.Log.w(TAG, "TTS utterance error $errorCode")
            speech.finish(utteranceId, UtteranceOutcome.ERROR)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) = speech.finish(utteranceId, UtteranceOutcome.STOPPED)
    }

    override fun isReady(): Boolean = status == SpeechEngineStatus.READY || status == SpeechEngineStatus.NO_VOICES

    override fun isOutputBluetoothConfirmed(): Boolean = refreshAudioOutput()

    override fun availableVoices(): List<DeviceSpeechVoice> = speech.voices

    override fun speak(
        text: String,
        voiceId: String,
        languageCode: String,
        rate: Float,
        volume: Float,
        bluetoothOnly: Boolean,
        onFinished: () -> Unit,
    ) = speech.speak(text, voiceId, rate, volume, bluetoothOnly, onFinished)

    override fun stop() = speech.stop()

    override fun onIdle() = speech.onIdle()

    fun shutdown() {
        synchronized(lock) {
            isShutdown = true
            speech.detach()
            runCatching { tts?.shutdown() }
            tts = null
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
                    BluetoothOutputRoute.isConfirmed(routed)
                } else {
                    val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
                    @Suppress("DEPRECATION")
                    BluetoothOutputRoute.isPossibleLegacy(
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
