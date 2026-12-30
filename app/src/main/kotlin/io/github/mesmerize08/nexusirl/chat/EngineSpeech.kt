package io.github.mesmerize08.nexusirl.chat

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechPolicy
import io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechVoiceResolver
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** One voice as the speech engine reports it. */
internal data class EngineVoice(val name: String, val locale: Locale?, val isNetworkRequired: Boolean, val features: Set<String>)

/** The parts of [TextToSpeech] speech needs. Calls that can fail return false. */
internal interface SpeechEngine {
    fun voices(): List<EngineVoice>

    fun selectVoice(name: String): Boolean

    fun setRate(rate: Float)

    /** Lets the engine play [text] itself. */
    fun speak(text: String, volume: Float, utteranceId: String): Boolean

    /** Lets the engine render [text] into [file] without playing it. */
    fun synthesize(text: String, file: File, utteranceId: String): Boolean

    fun stop()
}

internal class AndroidSpeechEngine(private val tts: TextToSpeech) : SpeechEngine {
    private var voicesByName: Map<String, Voice> = emptyMap()

    override fun voices(): List<EngineVoice> {
        val voices = runCatching { tts.voices }.getOrNull().orEmpty()
        voicesByName = voices.associateBy { it.name }
        return voices.map {
            EngineVoice(it.name, it.locale, it.isNetworkConnectionRequired, runCatching { it.features }.getOrNull().orEmpty())
        }
    }

    override fun selectVoice(name: String): Boolean {
        val voice = voicesByName[name] ?: return false
        return tts.setVoice(voice) == TextToSpeech.SUCCESS
    }

    override fun setRate(rate: Float) {
        tts.setSpeechRate(rate)
    }

    override fun speak(text: String, volume: Float, utteranceId: String): Boolean {
        tts.setAudioAttributes(AndroidSpeechSpeaker.AUDIO_ATTRIBUTES)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume) }
        return tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId) == TextToSpeech.SUCCESS
    }

    override fun synthesize(text: String, file: File, utteranceId: String): Boolean =
        tts.synthesizeToFile(text, Bundle(), file, utteranceId) == TextToSpeech.SUCCESS

    override fun stop() {
        tts.stop()
    }
}

/**
 * Speaks one message at a time with a voice the engine has really accepted.
 *
 * Normally the engine plays the message itself. For Bluetooth-only speech it renders the message
 * into [audioDir], and [BluetoothOnlyPlayback] plays it.
 */
internal class EngineSpeech(
    private val audioDir: File,
    private val focus: TransientAudioFocus,
    private val openTrack: (format: SpeechAudioFormat, volume: Float) -> SpeechTrack,
    private val onOutcome: (UtteranceOutcome) -> Unit = {},
) {
    private class Utterance(val id: String, val volume: Float, val file: File?, val onFinished: () -> Unit) {
        var playback: BluetoothOnlyPlayback? = null
    }

    private val lock = Any()
    private val utteranceCounter = AtomicLong(0)
    private var engine: SpeechEngine? = null
    private var active: Utterance? = null

    @Volatile
    var voices: List<DeviceSpeechVoice> = emptyList()
        private set

    /** Starts using [engine] with the installed voices it reports. */
    fun attach(engine: SpeechEngine) {
        synchronized(lock) {
            this.engine = engine
            voices = loadVoices(engine)
        }
    }

    fun detach() {
        synchronized(lock) {
            stop()
            engine = null
            voices = emptyList()
        }
    }

    fun speak(text: String, voiceId: String, rate: Float, volume: Float, bluetoothOnly: Boolean, onFinished: () -> Unit) {
        val started = synchronized(lock) {
            if (active != null) {
                stop()
            }
            val file = if (bluetoothOnly) File(audioDir, "speech-${utteranceCounter.incrementAndGet()}.wav") else null
            val id = "tts-${utteranceCounter.incrementAndGet()}"
            active = Utterance(id, volume.coerceIn(0.3f, 1.0f), file, onFinished)
            val accepted = runCatching { start(text, voiceId, rate) }.getOrDefault(false)
            if (!accepted) {
                clear()
            }
            accepted
        }
        if (!started) {
            onOutcome(UtteranceOutcome.ERROR)
            onFinished()
        }
    }

    private fun start(text: String, voiceId: String, rate: Float): Boolean {
        val engine = engine ?: return false
        val utterance = active ?: return false
        // A refused choice leaves the engine on its previous voice, which may be a network voice.
        if (voices.none { it.id == voiceId } || !engine.selectVoice(voiceId)) {
            return false
        }
        engine.setRate(SpeechPolicy.moblinRateToAndroidSpeechRate(rate))
        if (utterance.file != null) {
            audioDir.mkdirs()
            return engine.synthesize(text, utterance.file, utterance.id)
        }
        return focus.acquire() && engine.speak(text, utterance.volume, utterance.id)
    }

    /** The engine has finished playing or rendering [utteranceId]. */
    fun onEngineDone(utteranceId: String?) {
        synchronized(lock) {
            val utterance = active?.takeIf { it.id == utteranceId } ?: return
            if (utterance.file != null) {
                if (utterance.playback == null) {
                    play(utterance, utterance.file)
                }
                return
            }
        }
        finish(utteranceId, UtteranceOutcome.DONE)
    }

    private fun play(utterance: Utterance, file: File) {
        val playback = BluetoothOnlyPlayback(openTrack)
        utterance.playback = playback
        thread(name = "chat-tts-bluetooth") {
            val outcome = playback.play(file, utterance.volume) {
                synchronized(lock) { active === utterance && focus.acquire() }
            }
            finish(utterance.id, outcome)
        }
    }

    /** Ends [utteranceId], if it is still the current one, and reports it as finished. */
    fun finish(utteranceId: String?, outcome: UtteranceOutcome) {
        val utterance = synchronized(lock) {
            active?.takeIf { it.id == utteranceId }?.also { clear() } ?: return
        }
        onOutcome(outcome)
        utterance.onFinished()
    }

    /** Stops the current message and reports it as finished, so the next one can follow. */
    fun interrupt(bluetoothOnly: Boolean = false) {
        val utterance = synchronized(lock) {
            val current = active ?: return
            if (bluetoothOnly && current.file == null) {
                return
            }
            stop()
            current
        }
        onOutcome(UtteranceOutcome.STOPPED)
        utterance.onFinished()
    }

    /** Stops the current message without reporting it. */
    fun stop() {
        synchronized(lock) {
            clear()
            runCatching { engine?.stop() }
        }
    }

    fun onIdle() {
        synchronized(lock) {
            if (active == null) {
                focus.release()
            }
        }
    }

    /** Must be called with [lock] held. Releases audio focus and removes any audio after every message. */
    private fun clear() {
        val utterance = active
        active = null
        utterance?.playback?.cancel()
        utterance?.file?.delete()
        focus.release()
    }

    private fun loadVoices(engine: SpeechEngine): List<DeviceSpeechVoice> = engine.voices().mapNotNull { voice ->
        val locale = voice.locale ?: return@mapNotNull null
        val code = TextToSpeechVoiceResolver.normalizeLanguageCode(locale.language)
        if (code.isEmpty() || TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in voice.features) {
            return@mapNotNull null
        }
        val isNetworkRequired = voice.isNetworkRequired || isNetworkOnly(voice.features)
        DeviceSpeechVoice(
            id = voice.name,
            languageTag = locale.toLanguageTag(),
            languageCode = code,
            displayName = TextToSpeechVoiceResolver.formatVoiceDisplayName(voice.name, locale, isNetworkRequired),
            isNetworkRequired = isNetworkRequired,
        )
    }.sortedWith(compareBy<DeviceSpeechVoice> { it.isNetworkRequired }.thenBy { it.displayName.lowercase(Locale.ROOT) })

    /** Engines without a voice list of their own report every voice as offline and tell the difference only here. */
    @Suppress("DEPRECATION")
    private fun isNetworkOnly(features: Set<String>): Boolean = TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS in features &&
        TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS !in features

    companion object {
        /** App-private directory for rendered messages; empty except while one is being spoken. */
        fun audioDir(cacheDir: File): File = File(cacheDir, "chat-speech")
    }
}
