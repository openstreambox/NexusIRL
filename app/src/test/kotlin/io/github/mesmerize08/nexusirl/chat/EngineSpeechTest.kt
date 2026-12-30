package io.github.mesmerize08.nexusirl.chat

import android.media.AudioManager
import io.github.mesmerize08.nexusirl.chat.speech.ChatTextToSpeech
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechScheduler
import io.github.mesmerize08.nexusirl.chat.speech.SpeechSpeaker
import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceApple
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs the real chat queue, [EngineSpeech] and [BluetoothOnlyPlayback] on a fake engine and audio track. */
class EngineSpeechTest {
    @TempDir
    lateinit var directory: File

    /** Like Android's engine, keeps its previous voice when a new one is refused. */
    private class FakeEngine(val offered: List<EngineVoice>) : SpeechEngine {
        val refusedVoices = mutableSetOf<String>()
        val heard = mutableListOf<Pair<String, String?>>()
        val rendered = mutableListOf<String>()
        var voice: String? = null
        var utteranceId: String? = null
        var renders = true

        override fun voices() = offered

        override fun selectVoice(name: String): Boolean {
            if (name in refusedVoices) {
                return false
            }
            voice = name
            return true
        }

        override fun setRate(rate: Float) = Unit

        override fun speak(text: String, volume: Float, utteranceId: String): Boolean {
            heard += text to voice
            this.utteranceId = utteranceId
            return true
        }

        override fun synthesize(text: String, file: File, utteranceId: String): Boolean {
            rendered += text
            this.utteranceId = utteranceId
            if (renders) {
                file.writeBytes(wav(SPEECH))
            }
            return true
        }

        override fun stop() = Unit
    }

    /** Plays everything it takes at once, except for the last [BUFFER] bytes. */
    private class FakeTrack(private val isOnBluetooth: (speechBytes: Int) -> Boolean) : SpeechTrack {
        private val taken = Collections.synchronizedList(mutableListOf<Byte>())

        @Volatile
        var isSilenced = false

        @Volatile
        var isReleased = false

        val speech: List<Byte>
            get() = synchronized(taken) { taken.filter { it != 0.toByte() } }

        override fun isOnBluetooth() = isOnBluetooth(speech.size)

        override fun start() = Unit

        override fun write(bytes: ByteArray, offset: Int, size: Int): Int {
            val accepted = if (isSilenced) 0 else minOf(size, 300)
            for (i in offset until offset + accepted) {
                taken += bytes[i]
            }
            return accepted
        }

        override fun playedFrames(): Long = ((taken.size - BUFFER).coerceAtLeast(0) / 2).toLong()

        override fun silence() {
            isSilenced = true
        }

        override fun release() {
            isReleased = true
        }
    }

    private object ImmediateScheduler : SpeechScheduler {
        @Synchronized
        override fun execute(task: () -> Unit) = task()

        override fun schedule(delayMillis: Long, task: () -> Unit): SpeechScheduler.Cancellable = object : SpeechScheduler.Cancellable {
            override fun cancel() = Unit
        }
    }

    private inner class Setup(
        voices: List<EngineVoice> = listOf(OFFLINE),
        private val isOnBluetooth: (speechBytes: Int) -> Boolean = { true },
    ) {
        val engine = FakeEngine(voices)
        val tracks: MutableList<FakeTrack> = Collections.synchronizedList(mutableListOf())
        val outcomes: MutableList<UtteranceOutcome> = Collections.synchronizedList(mutableListOf())
        var focusRequests = 0
        val focus = TransientAudioFocus(
            request = {
                focusRequests += 1
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            },
            abandon = {},
        )
        val speech = EngineSpeech(
            audioDir = directory,
            focus = focus,
            openTrack = { _, _ -> FakeTrack(isOnBluetooth).also { tracks += it } },
            onOutcome = { outcomes += it },
        ).also { it.attach(engine) }

        val speaker = object : SpeechSpeaker {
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
        }
        val chat = ChatTextToSpeech(speaker, ImmediateScheduler, defaultSystemLanguage = { "en" }).apply {
            setSayUsername(false)
            setPauseBetweenMessages(0.0)
        }

        fun say(text: String) = chat.say(text, "Alice", "u1", text, isRedemption = false)

        fun engineDone() = speech.onEngineDone(engine.utteranceId)

        fun awaitOutcomes(count: Int) = awaitTrue { outcomes.size == count && tracks.all { it.isReleased } }

        fun assertNothingLeft() {
            assertTrue(tracks.all { it.isSilenced && it.isReleased })
            assertEquals(emptyList(), directory.list()?.toList().orEmpty())
            assertFalse(focus.isHeld)
        }
    }

    @Test
    fun bluetoothOnlyMessageIsPlayedCompletelyOnOurOwnTrack() {
        val setup = Setup()
        setup.chat.setBluetoothSpeakerOnly(true)
        setup.say("over bluetooth")
        setup.engineDone()
        setup.awaitOutcomes(1)

        assertEquals(listOf(UtteranceOutcome.DONE), setup.outcomes.toList())
        assertEquals(listOf("over bluetooth"), setup.engine.rendered)
        assertContentEquals(SPEECH.toList(), setup.tracks.single().speech)
        // The engine must not play it from its own process as well.
        assertEquals(emptyList(), setup.engine.heard)
        assertEquals(1, setup.focusRequests)
        setup.assertNothingLeft()
    }

    @Test
    fun routeLostInTheMiddleOfAMessageStopsItAndTheQueueGoesOn() {
        val setup = Setup(isOnBluetooth = { speechBytes -> speechBytes < 2_000 })
        setup.chat.setBluetoothSpeakerOnly(true)
        setup.say("cut off")
        setup.say("next message")
        setup.engineDone()
        awaitTrue { setup.engine.rendered.size == 2 }

        assertEquals(listOf(UtteranceOutcome.STOPPED), setup.outcomes.toList())
        assertTrue(setup.tracks.single().speech.size in 2_000 until 2_400, "Only the piece in flight may follow a lost route")
        assertEquals(emptyList(), setup.engine.heard)
        setup.chat.reset(running = false)
        awaitTrue { setup.tracks.all { it.isReleased } }
        setup.assertNothingLeft()
    }

    @Test
    fun unclearRouteKeepsTheMessageSilent() {
        // Headset connected, but Android does not confirm it for the track.
        val setup = Setup(isOnBluetooth = { false })
        setup.chat.setBluetoothSpeakerOnly(true)
        setup.say("must not be heard")
        setup.engineDone()
        setup.awaitOutcomes(1)

        assertEquals(listOf(UtteranceOutcome.STOPPED), setup.outcomes.toList())
        assertEquals(emptyList(), setup.tracks.single().speech)
        assertEquals(emptyList(), setup.engine.heard)
        assertEquals(0, setup.focusRequests, "Other audio must not be lowered for a silent message")
        setup.assertNothingLeft()
    }

    @Test
    fun turningTheOptionOnStopsAMessageTheEngineIsPlaying() {
        val setup = Setup()
        setup.say("from the engine")
        assertEquals(listOf<Pair<String, String?>>("from the engine" to "offline"), setup.engine.heard)
        assertTrue(setup.focus.isHeld)

        setup.chat.setBluetoothSpeakerOnly(true)
        assertFalse(setup.focus.isHeld)
        assertFalse(setup.tracks.any())
        // The engine's late callback changes nothing.
        setup.engineDone()
        assertEquals(emptyList(), setup.outcomes.toList())
    }

    @Test
    fun outputAboutToChangeStopsBluetoothOnlySpeechAndNothingElse() {
        val setup = Setup()
        setup.say("from the engine")
        setup.speech.interrupt(bluetoothOnly = true)
        assertEquals(emptyList(), setup.outcomes.toList())
        setup.engineDone()

        setup.chat.setBluetoothSpeakerOnly(true)
        setup.engine.renders = false
        setup.say("over bluetooth")
        setup.speech.interrupt(bluetoothOnly = true)
        assertEquals(listOf(UtteranceOutcome.DONE, UtteranceOutcome.STOPPED), setup.outcomes.toList())
    }

    @Test
    fun failedRenderingIsNotSpoken() {
        val setup = Setup()
        setup.engine.renders = false
        setup.chat.setBluetoothSpeakerOnly(true)
        setup.say("no audio")
        setup.engineDone()
        setup.awaitOutcomes(1)
        assertEquals(listOf(UtteranceOutcome.ERROR), setup.outcomes.toList())
        assertEquals(emptyList(), setup.engine.heard)
    }

    @Test
    fun voiceSampleIsPlayedByTheEngineEvenWithTheOptionOn() {
        val setup = Setup()
        setup.chat.setBluetoothSpeakerOnly(true)
        setup.chat.sayVoicePreview("en", "offline", 0.4f, 0.6f, "sample")
        assertEquals(listOf<Pair<String, String?>>("sample" to "offline"), setup.engine.heard)
        assertEquals(emptyList(), setup.engine.rendered)
    }

    @Test
    fun refusedOfflineVoiceAfterANetworkSampleIsNotSpokenWithTheNetworkVoice() {
        val setup = Setup(voices = listOf(OFFLINE, NETWORK))
        setup.chat.sayVoicePreview("en", "network", 0.4f, 0.6f, "sample")
        setup.engineDone()
        assertEquals(listOf<Pair<String, String?>>("sample" to "network"), setup.engine.heard)

        setup.engine.refusedVoices += "offline"
        setup.say("private chat")
        assertEquals(1, setup.engine.heard.size)
        assertEquals(listOf(UtteranceOutcome.DONE, UtteranceOutcome.ERROR), setup.outcomes.toList())
        assertFalse(setup.focus.isHeld)

        setup.engine.refusedVoices.clear()
        setup.say("works again")
        assertEquals("works again" to "offline", setup.engine.heard.last())
    }

    @Test
    fun networkVoiceIsUsedForChatOnlyWhenPicked() {
        val setup = Setup(voices = listOf(NETWORK))
        setup.say("not picked")
        assertEquals(emptyList(), setup.engine.heard)

        setup.chat.setVoices(mapOf("en" to SettingsVoice(apple = SettingsVoiceApple("network"))))
        setup.say("picked now")
        assertEquals(listOf<Pair<String, String?>>("picked now" to "network"), setup.engine.heard)
    }

    @Test
    fun engineWithoutVoicesOffersNoneAndStaysSilent() {
        val setup = Setup(voices = emptyList())
        assertEquals(emptyList(), setup.speech.voices)
        setup.say("nobody can say this")
        // Even when asked directly, the engine must not fall back to a voice of its own choice.
        setup.speech.speak("direct", "", 0.4f, 0.6f, bluetoothOnly = false) {}
        assertEquals(emptyList(), setup.engine.heard)
        assertEquals(listOf(UtteranceOutcome.ERROR), setup.outcomes.toList())
    }

    @Test
    fun voiceListKeepsInstalledVoicesAndRecognizesNetworkOnlyOnes() {
        val setup = Setup(
            voices = listOf(
                EngineVoice("network-by-feature", Locale.US, false, setOf("networkTts")),
                EngineVoice("both", Locale.US, false, setOf("networkTts", "embeddedTts")),
                EngineVoice("missing", Locale.US, false, setOf("notInstalled")),
                EngineVoice("no-locale", null, false, emptySet()),
                OFFLINE,
            ),
        )
        assertEquals(setOf("both", "offline", "network-by-feature"), setup.speech.voices.map { it.id }.toSet())
        assertEquals(listOf("network-by-feature"), setup.speech.voices.filter { it.isNetworkRequired }.map { it.id })
    }

    private companion object {
        const val BUFFER = 1_000
        val OFFLINE = EngineVoice("offline", Locale.US, false, emptySet())
        val NETWORK = EngineVoice("network", Locale.US, true, emptySet())

        /** A quarter of a second of 16-bit mono speech without a single silent byte. */
        val SPEECH = ByteArray(8_000) { (it % 100 + 1).toByte() }

        fun wav(data: ByteArray): ByteArray = ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(data.size).put(data)
        }.array()

        fun awaitTrue(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 10_000_000_000L
            while (!condition()) {
                assertTrue(System.nanoTime() < deadline, "Timed out")
                Thread.sleep(5)
            }
        }
    }
}
