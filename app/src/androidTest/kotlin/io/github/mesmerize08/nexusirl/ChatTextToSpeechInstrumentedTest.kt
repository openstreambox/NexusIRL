package io.github.mesmerize08.nexusirl

import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.mesmerize08.nexusirl.chat.AndroidLanguageDetector
import io.github.mesmerize08.nexusirl.chat.AndroidSpeechSpeaker
import io.github.mesmerize08.nexusirl.chat.AndroidSpeechTrack
import io.github.mesmerize08.nexusirl.chat.ChatController
import io.github.mesmerize08.nexusirl.chat.ChatPlatform
import io.github.mesmerize08.nexusirl.chat.ChatPost
import io.github.mesmerize08.nexusirl.chat.ChatSpeechController
import io.github.mesmerize08.nexusirl.chat.EngineSpeech
import io.github.mesmerize08.nexusirl.chat.SpeechEngineStatus
import io.github.mesmerize08.nexusirl.chat.SpeechTrack
import io.github.mesmerize08.nexusirl.chat.UtteranceOutcome
import io.github.mesmerize08.nexusirl.chat.makeChatPostTextSegments
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechSpeaker
import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import io.github.mesmerize08.nexusirl.settings.QuickButtonType
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceElevenLabs
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceType
import io.github.mesmerize08.nexusirl.stream.StreamController
import io.github.mesmerize08.nexusirl.ui.ChatTextToSpeechScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Exercises chat read aloud on Android: real TextToSpeech engine probing (and audio-capture
 * exclusion attributes), queue ordering, skip, pause, clear, delete while queued, settings
 * persistence across restart, iOS round trip, and the Text to speech settings UI.
 */
@RunWith(AndroidJUnit4::class)
class ChatTextToSpeechInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<TestHostActivity>()

    @After
    fun cleanUp() {
        ChatSpeechController.speakerOverride = null
        ChatSpeechController.languageDetectorOverride = null
        ChatSpeechController.teardownForTest()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        StreamController.settings(context).update { it.copy(chat = it.chat.copy(textToSpeechEnabled = false)) }
    }

    @Test
    fun realTextToSpeechEngineInitializesAndCompletesWithOnDone() {
        // Verify our audio attributes explicitly exclude shared phone audio (AudioPlaybackCapture).
        assertEquals(AudioAttributes.USAGE_ASSISTANT, AndroidSpeechSpeaker.AUDIO_ATTRIBUTES.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, AndroidSpeechSpeaker.AUDIO_ATTRIBUTES.contentType)
        assertEquals(AudioAttributes.ALLOW_CAPTURE_BY_NONE, AndroidSpeechSpeaker.AUDIO_ATTRIBUTES.allowedCapturePolicy)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engines = context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        val hasEngine = engines.isNotEmpty()
        val initLatch = CountDownLatch(1)
        var finalStatus = SpeechEngineStatus.IDLE
        var voicesCount = 0
        var lastOutcome: UtteranceOutcome? = null
        val speaker = AndroidSpeechSpeaker(
            context = context,
            onReady = {},
            onStatusChanged = { status, voices ->
                if (status != SpeechEngineStatus.LOADING && status != SpeechEngineStatus.IDLE) {
                    finalStatus = status
                    voicesCount = voices.size
                    initLatch.countDown()
                }
            },
            onAudioOutputChanged = {},
            onUtteranceOutcome = { outcome -> lastOutcome = outcome },
        )
        try {
            assertTrue("Android TextToSpeech initialization timed out", initLatch.await(8, TimeUnit.SECONDS))
            android.util.Log.i("ChatTtsTest", "Real Android TTS hasEngine=$hasEngine status=$finalStatus voices=$voicesCount")
            if (hasEngine) {
                assertEquals("Engine-equipped image must initialize READY", SpeechEngineStatus.READY, finalStatus)
                val offlineVoice = speaker.availableVoices().firstOrNull { !it.isNetworkRequired }
                assertTrue("Engine-equipped image must expose an installed offline voice", offlineVoice != null)
                val speakLatch = CountDownLatch(1)
                speaker.speak(
                    text = "Chat speech check",
                    voiceId = offlineVoice!!.id,
                    languageCode = offlineVoice.languageCode,
                    rate = 0.5f,
                    volume = 0.6f,
                    bluetoothOnly = false,
                    onFinished = { speakLatch.countDown() },
                )
                assertTrue("Real TTS utterance timed out", speakLatch.await(10, TimeUnit.SECONDS))
                assertEquals("Real TTS utterance must complete via onDone, not error or stop", UtteranceOutcome.DONE, lastOutcome)
            } else {
                assertTrue(finalStatus == SpeechEngineStatus.NO_VOICES || finalStatus == SpeechEngineStatus.UNAVAILABLE)
            }
            val detector = AndroidLanguageDetector(context)
            detector.probe()
            android.util.Log.i("ChatTtsTest", "Android TextClassifier language detection available=${detector.available.value}")
        } finally {
            speaker.shutdown()
        }
    }

    /** The emulator has no Bluetooth output, so a real track must stay silent; with a confirmed route it plays to the end. */
    @Test
    fun bluetoothOnlySpeechNeedsAConfirmedRouteForTheWholeMessage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audioDir = EngineSpeech.audioDir(context.cacheDir)
        val initLatch = CountDownLatch(1)
        val outcomes = LinkedBlockingQueue<UtteranceOutcome>()
        val tracks = CopyOnWriteArrayList<CountingTrack>()
        var route: (CountingTrack) -> Boolean = { it.real.isOnBluetooth() }
        val speaker = AndroidSpeechSpeaker(
            context = context,
            onReady = {},
            onStatusChanged = { status, _ -> if (status == SpeechEngineStatus.READY) initLatch.countDown() },
            onAudioOutputChanged = {},
            onUtteranceOutcome = { outcomes += it },
            openTrack = { format, volume ->
                CountingTrack(AndroidSpeechTrack(format, volume, AndroidSpeechSpeaker.AUDIO_ATTRIBUTES), route).also { tracks += it }
            },
        )
        try {
            assertTrue("Text to speech did not get ready", initLatch.await(8, TimeUnit.SECONDS))
            val voice = speaker.availableVoices().first { !it.isNetworkRequired }
            fun speak(): UtteranceOutcome? {
                speaker.speak("Bluetooth route check", voice.id, voice.languageCode, 0.5f, 0.6f, bluetoothOnly = true) {}
                return outcomes.poll(20, TimeUnit.SECONDS)
            }

            assertEquals(UtteranceOutcome.STOPPED, speak())
            assertEquals(0, tracks[0].speechBytes)

            route = { true }
            assertEquals(UtteranceOutcome.DONE, speak())
            val wholeMessage = tracks[1].speechBytes
            assertTrue("A confirmed route must play speech", wholeMessage > 0)

            route = { it.speechBytes < wholeMessage / 2 }
            assertEquals(UtteranceOutcome.STOPPED, speak())
            assertTrue(tracks[2].speechBytes in 1 until wholeMessage)

            assertEquals(emptyList<String>(), audioDir.list()?.toList().orEmpty())
        } finally {
            speaker.shutdown()
        }
    }

    @Test
    fun queueOrderSkipPauseClearDeleteRestartAndIosRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testSpeaker = ControllableSpeaker()
        ChatSpeechController.speakerOverride = testSpeaker
        ChatSpeechController.teardownForTest()
        ChatSpeechController.start(context)
        StreamController.ensureQuickButtons(context)

        val store = StreamController.settings(context)
        store.update { current ->
            current.copy(
                chat = current.chat.copy(
                    enabled = true,
                    textToSpeechEnabled = true,
                    textToSpeechSayUsername = false,
                    textToSpeechPauseBetweenMessages = 0.05,
                    textToSpeechBluetoothSpeakerOnly = false,
                    textToSpeechFilter = true,
                ),
            )
        }
        // Let the SettingsStore collector initialize the engine.
        waitUntil(5_000) { ChatSpeechController.engineStatus.value == SpeechEngineStatus.READY }

        fun send(platform: ChatPlatform, id: String, userId: String, text: String, live: Boolean = true) {
            ChatSpeechController.onPost(
                ChatPost(
                    platform = platform,
                    messageId = id,
                    displayName = "User$userId",
                    user = "User$userId",
                    userId = userId,
                    userColor = null,
                    userBadges = emptyList(),
                    segments = makeChatPostTextSegments(text),
                    isAction = false,
                    isSubscriber = true,
                    isModerator = false,
                    bits = null,
                    highlight = null,
                    live = live,
                ),
                live = live,
            )
        }

        // Pre-connect message must be ignored.
        send(ChatPlatform.YOUTUBE, "old", "u0", "history before connect", live = false)
        // Queue messages across Twitch, Kick and YouTube.
        send(ChatPlatform.TWITCH, "m1", "u1", "first message")
        send(ChatPlatform.KICK, "m2", "u2", "second message to delete")
        send(ChatPlatform.YOUTUBE, "m3", "u3", "third message")
        send(ChatPlatform.TWITCH, "m4", "u4", "fourth timed out user")
        send(ChatPlatform.KICK, "m5", "u5", "fifth message")

        waitUntil(5_000) { testSpeaker.spoken.size == 1 }
        assertEquals(listOf("first message"), testSpeaker.spoken.toList())

        // Delete m2 while queued and timeout user u4 (removes m4 while queued).
        ChatSpeechController.deleteMessage("m2")
        ChatSpeechController.deleteUser("u4")

        // Pause via the Pause TTS quick button: finishing m1 must not start m3 while paused.
        StreamController.setQuickButton(context, QuickButtonType.PAUSE_TTS, true)
        waitUntil(5_000) { ChatSpeechController.state.value.paused }
        testSpeaker.finishCurrent()
        Thread.sleep(200)
        assertEquals(listOf("first message"), testSpeaker.spoken.toList())

        // Resume via the Pause TTS quick button: m3 speaks next (m2 and m4 were deleted).
        StreamController.setQuickButton(context, QuickButtonType.PAUSE_TTS, false)
        waitUntil(5_000) { testSpeaker.spoken.size == 2 }
        assertEquals(listOf("first message", "third message"), testSpeaker.spoken.toList())

        // Skip m3: advances to m5 after the 500 ms skip pause.
        ChatSpeechController.skipCurrentMessage()
        waitUntil(5_000) { testSpeaker.spoken.size == 3 }
        assertEquals(listOf("first message", "third message", "fifth message"), testSpeaker.spoken.toList())

        // Queue one more, then clear: nothing further speaks.
        send(ChatPlatform.TWITCH, "m6", "u6", "sixth cleared message")
        ChatSpeechController.clearQueue()
        Thread.sleep(200)
        assertEquals(listOf("first message", "third message", "fifth message"), testSpeaker.spoken.toList())

        // Preview while chat is speaking goes through the queue without dropping or wedging waiting chat.
        send(ChatPlatform.TWITCH, "p1", "u10", "chat before preview")
        send(ChatPlatform.KICK, "p2", "u11", "chat after preview")
        waitUntil(5_000) { testSpeaker.spoken.size == 4 }
        ChatSpeechController.previewVoice(context, "en", "en-test-voice", 0.5f, 0.7f)
        testSpeaker.finishCurrent()
        waitUntil(5_000) { testSpeaker.spoken.size == 5 }
        assertTrue(testSpeaker.spoken[4].contains("This is your chat speaking"))
        testSpeaker.finishCurrent()
        waitUntil(5_000) { testSpeaker.spoken.size == 6 }
        assertEquals("chat after preview", testSpeaker.spoken[5])
        testSpeaker.finishCurrent()

        // Forwarded reconnect history with higher IDs must not be spoken (ID 10 live -> spoken, ID 11 history -> skipped).
        val forwardedLive = ChatPost(
            platform = ChatPlatform.TWITCH,
            messageId = "f10",
            displayName = "FwdUser",
            user = "FwdUser",
            userId = "uf1",
            userColor = null,
            userBadges = emptyList(),
            segments = makeChatPostTextSegments("forwarded live ten"),
            isAction = false,
            isSubscriber = true,
            isModerator = false,
            bits = null,
            highlight = null,
        )
        val forwardedReconnectHistory = forwardedLive.copy(
            messageId = "f11",
            segments = makeChatPostTextSegments("forwarded history eleven"),
        )
        compose.runOnUiThread {
            ChatController.appendForwarded(history = false, posts = listOf(10L to forwardedLive))
            ChatController.appendForwarded(history = true, posts = listOf(11L to forwardedReconnectHistory))
        }
        waitUntil(5_000) { testSpeaker.spoken.size == 7 }
        assertEquals("forwarded live ten", testSpeaker.spoken[6])
        testSpeaker.finishCurrent()
        Thread.sleep(200)
        assertEquals(7, testSpeaker.spoken.size)

        // Turning TTS off stops cleanly and releases the engine.
        send(ChatPlatform.TWITCH, "m7", "u7", "seventh message before off")
        waitUntil(5_000) { testSpeaker.spoken.size == 8 }
        store.update { it.copy(chat = it.chat.copy(textToSpeechEnabled = false)) }
        waitUntil(5_000) { ChatSpeechController.engineStatus.value == SpeechEngineStatus.IDLE }
        assertFalse(ChatSpeechController.state.value.isSpeaking)
        assertEquals(0, ChatSpeechController.state.value.queuedCount)

        // Settings survive a disk restart and an iOS settings file round trip.
        val tempFile = File(context.cacheDir, "tts-roundtrip-test.json").apply { delete() }
        val secrets = InMemorySecretStore()
        val diskStore = SettingsStore(tempFile, secrets)
        diskStore.update { current ->
            current.copy(
                chat = current.chat.copy(
                    textToSpeechEnabled = true,
                    textToSpeechRate = 0.52f,
                    textToSpeechSayVolume = 0.75f,
                    textToSpeechPauseBetweenMessages = 2.0,
                    textToSpeechDefaultLanguage = "en",
                    textToSpeechLanguageVoices = mapOf(
                        "en" to SettingsVoice(
                            type = SettingsVoiceType.ELEVEN_LABS,
                            elevenLabs = SettingsVoiceElevenLabs("Rachel", "el-voice-1"),
                        ),
                    ),
                ),
            )
        }
        val exported = diskStore.exportJson(includeSecrets = true)
        val restarted = SettingsStore(tempFile, secrets)
        assertTrue(restarted.current.chat.textToSpeechEnabled)
        assertEquals(0.52f, restarted.current.chat.textToSpeechRate, 0.001f)
        assertEquals(0.75f, restarted.current.chat.textToSpeechSayVolume, 0.001f)
        assertEquals(2.0, restarted.current.chat.textToSpeechPauseBetweenMessages, 0.001)
        assertEquals("el-voice-1", restarted.current.chat.textToSpeechLanguageVoices["en"]?.elevenLabs?.voiceId)
        val reimported = SettingsStore(File(context.cacheDir, "tts-reimport-test.json").apply { delete() }, InMemorySecretStore())
        reimported.import(exported)
        assertEquals("en", reimported.current.chat.textToSpeechDefaultLanguage)
        assertEquals(SettingsVoiceType.ELEVEN_LABS, reimported.current.chat.textToSpeechLanguageVoices["en"]?.type)
        assertFalse(tempFile.readText().isBlank())
    }

    @Test
    fun textToSpeechSettingsScreenRendersAllSections() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val saveScreenshots = InstrumentationRegistry.getArguments().getString("save_screenshots") == "1"
        val store = SettingsStore(File(context.cacheDir, "tts-ui-test.json").apply { delete() }, InMemorySecretStore())
        store.update { it.copy(chat = it.chat.copy(textToSpeechEnabled = true)) }
        if (!saveScreenshots) {
            ChatSpeechController.speakerOverride = ControllableSpeaker()
        } else {
            ChatSpeechController.speakerOverride = null
            ChatSpeechController.teardownForTest()
        }
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface {
                    ChatTextToSpeechScreen(store = store, onBack = {})
                }
            }
        }
        compose.waitForIdle()
        if (saveScreenshots) {
            waitUntil(8_000) { ChatSpeechController.engineStatus.value == SpeechEngineStatus.READY }
            compose.waitForIdle()
            saveScreenshot(context, "tts-settings-top-phone-dark.png")
        }
        compose.onNodeWithText("Text to speech").assertExists()
        compose.onNodeWithText("Voices").performScrollTo().assertExists()
        compose.onNodeWithText("Pause between messages").performScrollTo().assertExists()
        compose.onNodeWithText("Detect language per message").performScrollTo().assertExists()
        compose.onNodeWithText("Subscribers only").performScrollTo().assertExists()
        compose.onNodeWithText("Filter mentions").performScrollTo().assertExists()
        compose.onNodeWithText("Bluetooth speaker only").performScrollTo().assertExists()
        if (saveScreenshots) {
            compose.onNodeWithText("Speech is excluded from shared phone audio", substring = true).performScrollTo()
            compose.waitForIdle()
            saveScreenshot(context, "tts-settings-bottom-phone-dark.png")
            compose.onNodeWithText("Choose").performScrollTo().performClick()
            compose.waitForIdle()
            saveScreenshot(context, "tts-voices-phone-dark.png")
            compose.onNodeWithText("English").performScrollTo().performClick()
            compose.waitForIdle()
            saveScreenshot(context, "tts-voices-english-phone-dark.png")
        }
    }

    private fun saveScreenshot(context: android.content.Context, name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val dir = context.getExternalFilesDir("screenshots") ?: return
        dir.mkdirs()
        FileOutputStream(File(dir, name)).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    private fun waitUntil(timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (condition()) {
                return
            }
            Thread.sleep(25)
        }
        assertTrue("Condition timed out after ${timeoutMillis}ms", condition())
    }

    /** A real track with a route the test can decide. */
    private class CountingTrack(val real: SpeechTrack, private val route: (CountingTrack) -> Boolean) : SpeechTrack by real {
        @Volatile
        var speechBytes = 0

        override fun isOnBluetooth(): Boolean = route(this)

        override fun write(bytes: ByteArray, offset: Int, size: Int): Int {
            val written = real.write(bytes, offset, size)
            for (i in offset until offset + written) {
                if (bytes[i] != 0.toByte()) {
                    speechBytes += 1
                }
            }
            return written
        }
    }

    private class ControllableSpeaker : SpeechSpeaker {
        val spoken = CopyOnWriteArrayList<String>()

        @Volatile
        private var currentFinish: (() -> Unit)? = null

        override fun availableVoices(): List<DeviceSpeechVoice> = listOf(
            DeviceSpeechVoice("en-test-voice", "en-US", "en", "English (Test)"),
        )

        override fun speak(
            text: String,
            voiceId: String,
            languageCode: String,
            rate: Float,
            volume: Float,
            bluetoothOnly: Boolean,
            onFinished: () -> Unit,
        ) {
            spoken += text
            currentFinish = onFinished
        }

        override fun stop() {
            currentFinish = null
        }

        fun finishCurrent() {
            val cb = currentFinish
            currentFinish = null
            cb?.invoke()
        }
    }
}
