package io.github.mesmerize08.nexusirl.chat.speech

import io.github.mesmerize08.nexusirl.chat.ChatEmote
import io.github.mesmerize08.nexusirl.chat.ChatHighlight
import io.github.mesmerize08.nexusirl.chat.ChatHighlightKind
import io.github.mesmerize08.nexusirl.chat.ChatPlatform
import io.github.mesmerize08.nexusirl.chat.ChatPost
import io.github.mesmerize08.nexusirl.chat.ChatPostSegment
import io.github.mesmerize08.nexusirl.chat.makeChatPostTextSegments
import io.github.mesmerize08.nexusirl.settings.SettingsChat
import io.github.mesmerize08.nexusirl.settings.SettingsChatFilter
import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceApple
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceElevenLabs
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceTtsMonster
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatTextToSpeechTest {
    private data class SpokenUtterance(
        val text: String,
        val voiceId: String?,
        val languageCode: String,
        val rate: Float,
        val volume: Float,
        val bluetoothOnly: Boolean = false,
    )

    private class FakeSpeaker(
        var voices: List<DeviceSpeechVoice> = DEFAULT_VOICES,
        var ready: Boolean = true,
        var bluetoothConfirmed: Boolean = true,
    ) : SpeechSpeaker {
        val spoken = mutableListOf<SpokenUtterance>()
        var stopCount = 0
        var idleCount = 0
        private var currentFinish: (() -> Unit)? = null

        override fun isReady(): Boolean = ready

        override fun isOutputBluetoothConfirmed(): Boolean = bluetoothConfirmed

        override fun availableVoices(): List<DeviceSpeechVoice> = voices

        override fun speak(
            text: String,
            voiceId: String,
            languageCode: String,
            rate: Float,
            volume: Float,
            bluetoothOnly: Boolean,
            onFinished: () -> Unit,
        ) {
            spoken += SpokenUtterance(text, voiceId, languageCode, rate, volume, bluetoothOnly)
            currentFinish = onFinished
        }

        override fun stop() {
            stopCount += 1
            currentFinish = null
        }

        override fun onIdle() {
            idleCount += 1
        }

        fun finishCurrent() {
            val callback = currentFinish ?: return
            currentFinish = null
            callback()
        }

        fun captureCurrentFinish(): (() -> Unit)? = currentFinish
    }

    private class FakeScheduler(var nowNanos: Long = 1_000_000_000L) : SpeechScheduler {
        private data class Scheduled(val runAtNanos: Long, val task: () -> Unit, var cancelled: Boolean = false)

        private val pending = mutableListOf<Scheduled>()

        override fun execute(task: () -> Unit) = task()

        override fun schedule(delayMillis: Long, task: () -> Unit): SpeechScheduler.Cancellable {
            val entry = Scheduled(nowNanos + delayMillis * 1_000_000L, task)
            pending += entry
            return object : SpeechScheduler.Cancellable {
                override fun cancel() {
                    entry.cancelled = true
                }
            }
        }

        fun advanceMillis(millis: Long) {
            nowNanos += millis * 1_000_000L
            while (true) {
                val next = pending
                    .filter { !it.cancelled && it.runAtNanos <= nowNanos }
                    .minByOrNull { it.runAtNanos }
                    ?: break
                pending.remove(next)
                next.task()
            }
        }
    }

    private fun post(
        platform: ChatPlatform = ChatPlatform.TWITCH,
        user: String = "Alice",
        segments: List<ChatPostSegment> = makeChatPostTextSegments("hello chat"),
        isSubscriber: Boolean = false,
        bits: String? = null,
        highlight: ChatHighlight? = null,
        live: Boolean = true,
        isFromOtherChannel: Boolean = false,
    ) = ChatPost(
        platform = platform,
        messageId = "m1",
        displayName = user,
        user = user,
        userId = "u1",
        userColor = null,
        userBadges = emptyList(),
        segments = segments,
        isAction = false,
        isSubscriber = isSubscriber,
        isModerator = false,
        bits = bits,
        highlight = highlight,
        live = live,
        isFromOtherChannel = isFromOtherChannel,
    )

    @Test
    fun textCleaningStripsEmotesInvisibleCharactersAndExtraSpaces() {
        val emote = ChatEmote(null, "https://example.com/e.png", "Kappa")
        val chatPost = post(
            segments = listOf(
                ChatPostSegment(0, text = "  hello\u034F\u200B  "),
                ChatPostSegment(1, url = emote),
                ChatPostSegment(2, text = "   world\t\n "),
            ),
        )
        assertEquals("hello world", SpeechPolicy.cleanMessageText(chatPost, sayEmotes = false))
        assertEquals("hello Kappa world", SpeechPolicy.cleanMessageText(chatPost, sayEmotes = true))

        val emoteOnly = post(segments = listOf(ChatPostSegment(0, url = emote)))
        assertEquals("", SpeechPolicy.cleanMessageText(emoteOnly, sayEmotes = false))
        assertEquals("Kappa", SpeechPolicy.cleanMessageText(emoteOnly, sayEmotes = true))
    }

    @Test
    fun filtersBlockCommandsLinksMentionsRepeatedTextAndLowConfidenceSpam() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val detector = LanguageDetector { text ->
            if (text.startsWith("xjwk")) LanguageDetection("en", 0.2f) else LanguageDetection("en", 0.95f)
        }
        val tts = ChatTextToSpeech(speaker, scheduler, detector, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setStreamerMentions(listOf("@MyChannel"))
        tts.setSayUsername(false)

        fun sendAndDrain(msg: String) {
            tts.say(null, "User", "u1", msg, isRedemption = false)
            speaker.finishCurrent()
            scheduler.advanceMillis(1_500)
        }

        // Blocked by default filter:
        sendAndDrain("!uptime")
        sendAndDrain("check https://example.com/test")
        sendAndDrain("check http://example.com/test")
        sendAndDrain("visit www.example.com now")
        sendAndDrain("xjwk qzpv mnbv lkjhg fdsap oiuytrewq zxcvb")
        sendAndDrain("noooooooo way")
        sendAndDrain("hahahahahahaha")
        sendAndDrain("spam spam spam spam")
        // Blocked by mention filter (not the streamer):
        sendAndDrain("@otheruser hello")
        sendAndDrain("hey @otheruser what's up")
        assertTrue(speaker.spoken.isEmpty(), "Expected all filtered messages to be skipped: ${speaker.spoken}")

        // Allowed: streamer mention & normal text:
        sendAndDrain("@MyChannel nice walk!")
        sendAndDrain("hey @mychannel, great view")
        // Duplicate back-to-back within window is filtered:
        sendAndDrain("hey @mychannel, great view")
        assertEquals(
            listOf("@MyChannel nice walk!", "hey @mychannel, great view"),
            speaker.spoken.map { it.text },
        )

        // With filterMentionsOnlyAtStart = true, mid-sentence mention is allowed:
        tts.setFilterMentionsOnlyAtStart(true)
        sendAndDrain("tell @otheruser hi")
        sendAndDrain("@otheruser still blocked at start")
        assertEquals(
            listOf("@MyChannel nice walk!", "hey @mychannel, great view", "tell @otheruser hi"),
            speaker.spoken.map { it.text },
        )

        // With filter = false and filterMentions = false, commands/links/repeats/mentions speak:
        tts.setFilter(false)
        tts.setFilterMentions(false)
        sendAndDrain("!command")
        sendAndDrain("https://example.com")
        sendAndDrain("https://example.com")
        sendAndDrain("@otheruser hi")
        assertEquals(
            listOf("!command", "https://example.com", "https://example.com", "@otheruser hi"),
            speaker.spoken.takeLast(4).map { it.text },
        )
    }

    @Test
    fun languageChoiceUsesDefaultDetectedVoiceAndFallsBackCleanly() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val detector = LanguageDetector { text ->
            when {
                text.contains("Hallo") -> LanguageDetection("de", 0.96f)
                text.contains("Konnichiwa") -> LanguageDetection("ja", 0.95f) // Not in DEFAULT_VOICES.
                else -> LanguageDetection("en", 0.95f)
            }
        }
        val tts = ChatTextToSpeech(speaker, scheduler, detector, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setVoices(
            mapOf(
                "en" to SettingsVoice(type = SettingsVoiceType.APPLE, apple = SettingsVoiceApple("en-us-alt")),
                // Imported paid voice should fall back to on-device German voice rather than dropping or crashing.
                "de" to SettingsVoice(
                    type = SettingsVoiceType.ELEVEN_LABS,
                    elevenLabs = SettingsVoiceElevenLabs("Hans", "el-1"),
                ),
            ),
        )

        // Detection off: German message uses default ("en") and custom English voice.
        tts.say("1", "Alice", "u1", "Hallo Welt", isRedemption = false)
        assertEquals("en-us-alt", speaker.spoken.last().voiceId)
        assertEquals("Alice says: Hallo Welt", speaker.spoken.last().text)
        speaker.finishCurrent()
        scheduler.advanceMillis(1_500)

        // Detection on: German message switches to German voice and "sagt".
        tts.setDetectLanguagePerMessage(true)
        tts.say("2", "Bob", "u2", "Hallo Freunde", isRedemption = false)
        assertEquals("de-de-local", speaker.spoken.last().voiceId)
        assertEquals("de", speaker.spoken.last().languageCode)
        assertEquals("Bob sagt: Hallo Freunde", speaker.spoken.last().text)
        speaker.finishCurrent()
        scheduler.advanceMillis(1_500)

        // Detected language with no installed voice falls back to default language ("en").
        tts.say("3", "Cara", "u3", "Konnichiwa minna", isRedemption = false)
        assertEquals("en-us-alt", speaker.spoken.last().voiceId)
        assertEquals("en", speaker.spoken.last().languageCode)
        speaker.finishCurrent()
        scheduler.advanceMillis(1_500)

        // Explicit default language ("sv") with Swedish voice.
        tts.setDetectLanguagePerMessage(false)
        tts.setDefaultLanguage("sv")
        tts.say("4", "Dan", "u4", "Hej alla", isRedemption = false)
        assertEquals("sv-se-local", speaker.spoken.last().voiceId)
        assertEquals("Dan säger: Hej alla", speaker.spoken.last().text)

        // No installed voices at all: no crash, nothing spoken.
        speaker.voices = emptyList()
        speaker.finishCurrent()
        scheduler.advanceMillis(1_500)
        val countBefore = speaker.spoken.size
        tts.say("5", "Eve", "u5", "Anyone home", isRedemption = false)
        assertEquals(countBefore, speaker.spoken.size)
    }

    @Test
    fun sameUserNameSuppressedForThirtySecondsAndRedemptionsFormatted() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })

        tts.say("1", "Alice", "u1", "first", isRedemption = false)
        speaker.finishCurrent()
        scheduler.advanceMillis(5_000)

        tts.say("2", "Alice", "u1", "second", isRedemption = false)
        speaker.finishCurrent()
        scheduler.advanceMillis(31_000)

        tts.say("3", "Alice", "u1", "third", isRedemption = false)
        speaker.finishCurrent()
        scheduler.advanceMillis(1_500)

        tts.say("4", "Bob", "u2", "redeemed Hydrate!", isRedemption = true)

        assertEquals(
            listOf("Alice says: first", "second", "Alice says: third", "Bob redeemed Hydrate!"),
            speaker.spoken.map { it.text },
        )
    }

    @Test
    fun queueOrderPrioritizedPauseSkipClearAndDeletesWork() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)

        tts.say("m1", "A", "u1", "one", isRedemption = false)
        tts.say("m2", "B", "u2", "two", isRedemption = false)
        tts.say("m3", "C", "u3", "three", isRedemption = false)
        tts.say("m4", "D", "u2", "four", isRedemption = false)
        tts.sayPrioritized("Mod", "priority")

        // Delete m3 by id and u2's queued messages (m2, m4) while m1 is speaking.
        tts.deleteMessage("m3")
        tts.deleteUser("u2")
        tts.say("m5", "E", "u5", "five", isRedemption = false)

        // Pause prevents next message from starting until play() is called.
        tts.pause()
        speaker.finishCurrent()
        scheduler.advanceMillis(2_000)
        assertEquals(listOf("one"), speaker.spoken.map { it.text })

        // Resume: prioritized message speaks ahead of m5.
        tts.play()
        assertEquals(listOf("one", "priority"), speaker.spoken.map { it.text })

        // Skip current ("priority"): stops speaker and ignores stale finish callback from skipped utterance.
        val staleFinish = speaker.captureCurrentFinish()!!
        tts.skipCurrentMessage()
        staleFinish()
        scheduler.advanceMillis(500)
        assertEquals(listOf("one", "priority", "five"), speaker.spoken.map { it.text })

        // Deleting currently playing message skips it immediately.
        tts.say("m6", "F", "u6", "six", isRedemption = false)
        tts.deleteMessage("m5")
        scheduler.advanceMillis(500)
        assertEquals(listOf("one", "priority", "five", "six"), speaker.spoken.map { it.text })

        // Clear/reset stops current and empties queued messages.
        tts.say("m7", "G", "u7", "seven", isRedemption = false)
        tts.reset(running = true)
        scheduler.advanceMillis(5_000)
        assertEquals(listOf("one", "priority", "five", "six"), speaker.spoken.map { it.text })
    }

    @Test
    fun burstOf200MessagesIsBoundedAndKeepsFreshestInOrder() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(
            speaker = speaker,
            scheduler = scheduler,
            clockNanos = { scheduler.nowNanos },
            defaultSystemLanguage = { "en" },
            maxQueueSize = 10,
        )
        tts.setSayUsername(false)

        for (i in 1..200) {
            tts.say("m$i", "User$i", "u$i", "message number $i", isRedemption = false)
        }
        // Drain every queued utterance with realistic speech duration (1 s) + 1 s pause.
        repeat(20) {
            speaker.finishCurrent()
            scheduler.advanceMillis(1_000)
        }

        // First message started immediately, then only the 10 freshest messages (191..200) remained.
        val expected = listOf("message number 1") + (191..200).map { "message number $it" }
        assertEquals(expected, speaker.spoken.map { it.text })
    }

    @Test
    fun staleQueuedMessagesAreDroppedAfterMaxAge() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(
            speaker = speaker,
            scheduler = scheduler,
            clockNanos = { scheduler.nowNanos },
            defaultSystemLanguage = { "en" },
            maxMessageAgeMillis = 60_000L,
        )
        tts.setSayUsername(false)

        tts.say("m1", "A", "u1", "first", isRedemption = false)
        tts.say("m2", "B", "u2", "stale message", isRedemption = false)
        // Paused for 65 s: m2 expires before resuming, fresh m3 arrives and speaks.
        tts.pause()
        speaker.finishCurrent()
        scheduler.advanceMillis(65_000)
        tts.say("m3", "C", "u3", "fresh message", isRedemption = false)
        tts.play()

        assertEquals(listOf("first", "fresh message"), speaker.spoken.map { it.text })
    }

    @Test
    fun speechPolicyEnforcesPlatformPreConnectSubscribersSharedChatBitsAndBluetooth() {
        val enabled = SettingsChat(textToSpeechEnabled = true)
        for (platform in ChatPlatform.entries) {
            assertTrue(SpeechPolicy.isEnabledForMessage(enabled, post(platform = platform), isBluetoothAudioOutput = false))
        }
        assertFalse(SpeechPolicy.isEnabledForMessage(SettingsChat(textToSpeechEnabled = false), post(), isBluetoothAudioOutput = true))
        // Pre-connect history is never read.
        assertFalse(SpeechPolicy.isEnabledForMessage(enabled, post(live = false), isBluetoothAudioOutput = true))
        // Subscribers only.
        val subsOnly = enabled.copy(textToSpeechSubscribersOnly = true)
        assertFalse(SpeechPolicy.isEnabledForMessage(subsOnly, post(isSubscriber = false), isBluetoothAudioOutput = true))
        assertTrue(SpeechPolicy.isEnabledForMessage(subsOnly, post(isSubscriber = true), isBluetoothAudioOutput = true))
        // Shared chat.
        assertTrue(SpeechPolicy.isEnabledForMessage(enabled, post(isFromOtherChannel = true), isBluetoothAudioOutput = true))
        assertFalse(
            SpeechPolicy.isEnabledForMessage(
                enabled.copy(textToSpeechSharedChat = false),
                post(isFromOtherChannel = true),
                isBluetoothAudioOutput = true,
            ),
        )
        // Bits are skipped (alerts handle cheers).
        assertFalse(SpeechPolicy.isEnabledForMessage(enabled, post(bits = "100"), isBluetoothAudioOutput = true))
        // Bluetooth speaker only.
        val btOnly = enabled.copy(textToSpeechBluetoothSpeakerOnly = true)
        assertFalse(SpeechPolicy.isEnabledForMessage(btOnly, post(), isBluetoothAudioOutput = false))
        assertTrue(SpeechPolicy.isEnabledForMessage(btOnly, post(), isBluetoothAudioOutput = true))
        // Redemption helper.
        assertTrue(post(highlight = ChatHighlight(ChatHighlightKind.REDEMPTION, "Reward")).isRedemption())
    }

    @Test
    fun voiceResolverPrefersOfflineVoicesAndHandlesTtsMonsterFallback() {
        val voices = listOf(
            DeviceSpeechVoice("en-net", "en-US", "en", "English (network)", isNetworkRequired = true),
            DeviceSpeechVoice("en-local", "en-US", "en", "English (local)", isNetworkRequired = false),
        )
        val imported = mapOf(
            "en" to SettingsVoice(type = SettingsVoiceType.TTS_MONSTER, ttsMonster = SettingsVoiceTtsMonster("Axel", "abc")),
        )
        assertEquals("en-local", TextToSpeechVoiceResolver.find(imported, voices, "en-US")?.voiceId)
        assertEquals(
            "en-net",
            TextToSpeechVoiceResolver.find(
                mapOf("en" to SettingsVoice(apple = SettingsVoiceApple("en-net"))),
                voices,
                "en",
            )?.voiceId,
        )
    }

    @Test
    fun voiceDisplayNameDistinguishesEngineVoicesCleanly() {
        val us = java.util.Locale.US
        assertEquals(
            "English (United States) · sfg",
            TextToSpeechVoiceResolver.formatVoiceDisplayName("en-us-x-sfg-local", us, isNetworkRequired = false),
        )
        assertEquals(
            "English (United States) · iob (network)",
            TextToSpeechVoiceResolver.formatVoiceDisplayName("en-us-x-iob-network", us, isNetworkRequired = true),
        )
        assertEquals(
            "English (United States)",
            TextToSpeechVoiceResolver.formatVoiceDisplayName("en-US-language", us, isNetworkRequired = false),
        )
    }

    @Test
    fun automaticVoiceSelectionOnlyPicksOfflineVoicesUnlessExplicitlyChosen() {
        val onlyNetwork = listOf(
            DeviceSpeechVoice("en-net", "en-US", "en", "English (network)", isNetworkRequired = true),
        )
        // Automatic choice must not pick a network voice.
        assertEquals(null, TextToSpeechVoiceResolver.find(emptyMap(), onlyNetwork, "en"))
        // Imported paid voice fallback also must not auto-pick a network voice.
        val imported = mapOf(
            "en" to SettingsVoice(type = SettingsVoiceType.TTS_MONSTER, ttsMonster = SettingsVoiceTtsMonster("Axel", "abc")),
        )
        assertEquals(null, TextToSpeechVoiceResolver.find(imported, onlyNetwork, "en"))
        // Explicit user selection of a network voice is honored.
        assertEquals(
            "en-net",
            TextToSpeechVoiceResolver.find(
                mapOf("en" to SettingsVoice(apple = SettingsVoiceApple("en-net"))),
                onlyNetwork,
                "en",
            )?.voiceId,
        )
    }

    @Test
    fun messagesWaitUntilVoicesAreLoadedBeforeDequeueing() {
        val speaker = FakeSpeaker(voices = emptyList(), ready = false)
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)

        tts.say("m1", "A", "u1", "waiting first", isRedemption = false)
        tts.say("m2", "B", "u2", "waiting second", isRedemption = false)
        assertTrue(speaker.spoken.isEmpty())

        // Engine finishes initializing with voices: both queued messages must speak in order.
        speaker.voices = DEFAULT_VOICES
        speaker.ready = true
        tts.onEngineReady()
        assertEquals(listOf("waiting first"), speaker.spoken.map { it.text })
        speaker.finishCurrent()
        scheduler.advanceMillis(1_000)
        assertEquals(listOf("waiting first", "waiting second"), speaker.spoken.map { it.text })
    }

    @Test
    fun pauseHoldsEvenWhenNextMessageArrivesRightAfterPreviousEnded() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)
        tts.setPauseBetweenMessages(1.0)

        tts.say("m1", "A", "u1", "first", isRedemption = false)
        assertEquals(listOf("first"), speaker.spoken.map { it.text })
        val idleBefore = speaker.idleCount
        // Finish m1 while queue is empty: focus is released immediately and pause starts.
        speaker.finishCurrent()
        assertTrue(speaker.idleCount > idleBefore, "Focus/onIdle must fire after every utterance")

        // m2 arrives 200 ms later: must wait the remaining 800 ms of the 1.0 s pause.
        scheduler.advanceMillis(200)
        tts.say("m2", "B", "u2", "second", isRedemption = false)
        assertEquals(listOf("first"), speaker.spoken.map { it.text })

        scheduler.advanceMillis(799)
        assertEquals(listOf("first"), speaker.spoken.map { it.text })

        scheduler.advanceMillis(1)
        assertEquals(listOf("first", "second"), speaker.spoken.map { it.text })
    }

    @Test
    fun voicePreviewRunsThroughQueueWithoutDroppingOrBlockingChat() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)
        tts.setPauseBetweenMessages(0.5)

        tts.say("m1", "A", "u1", "chat one", isRedemption = false)
        tts.say("m2", "B", "u2", "chat two", isRedemption = false)
        // Preview triggered while m1 is actively speaking: must NOT cancel m1 or wedge the queue.
        tts.sayVoicePreview("de", "de-de-local", 0.5f, 0.8f, "Hier sprechen Ihre Zuschauer!")
        assertEquals(0, speaker.stopCount)
        assertEquals(listOf("chat one"), speaker.spoken.map { it.text })

        // m1 completes -> preview speaks next with requested German voice -> m2 resumes afterwards.
        speaker.finishCurrent()
        scheduler.advanceMillis(500)
        assertEquals(listOf("chat one", "Hier sprechen Ihre Zuschauer!"), speaker.spoken.map { it.text })
        assertEquals("de-de-local", speaker.spoken[1].voiceId)
        assertEquals(0.5f, speaker.spoken[1].rate)
        assertEquals(0.8f, speaker.spoken[1].volume)

        speaker.finishCurrent()
        scheduler.advanceMillis(500)
        assertEquals(listOf("chat one", "Hier sprechen Ihre Zuschauer!", "chat two"), speaker.spoken.map { it.text })
    }

    @Test
    fun bluetoothRouteRecheckedRightBeforeSpeakingQueuedMessage() {
        val speaker = FakeSpeaker(bluetoothConfirmed = true)
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)
        tts.setBluetoothSpeakerOnly(true)
        tts.setPauseBetweenMessages(0.5)

        tts.say("m1", "A", "u1", "while on bt", isRedemption = false)
        tts.say("m2", "B", "u2", "must not leak to speaker", isRedemption = false)
        assertEquals(listOf("while on bt"), speaker.spoken.map { it.text })

        // Route switches to phone speaker while BT remains connected (no disconnect callback).
        speaker.bluetoothConfirmed = false
        speaker.finishCurrent()
        scheduler.advanceMillis(1_000)
        assertEquals(listOf("while on bt"), speaker.spoken.map { it.text })
    }

    @Test
    fun bluetoothOnlyAppliesToChatButNotToSamplesAndStopsAMessageStartedWithoutIt() {
        val speaker = FakeSpeaker()
        val scheduler = FakeScheduler()
        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { scheduler.nowNanos }, defaultSystemLanguage = { "en" })
        tts.setSayUsername(false)
        tts.setPauseBetweenMessages(0.5)

        tts.say("m1", "A", "u1", "before", isRedemption = false)
        tts.setBluetoothSpeakerOnly(true)
        assertEquals(1, speaker.stopCount)
        tts.say("m2", "B", "u2", "after", isRedemption = false)
        scheduler.advanceMillis(500)
        // Setting it again must not disturb the message that already follows it.
        tts.setBluetoothSpeakerOnly(true)
        assertEquals(1, speaker.stopCount)
        speaker.finishCurrent()
        tts.sayVoicePreview("en", "en-us-local", 0.4f, 0.6f, "sample")
        scheduler.advanceMillis(500)
        assertEquals(
            listOf("before" to false, "after" to true, "sample" to false),
            speaker.spoken.map { it.text to it.bluetoothOnly },
        )
    }

    @Test
    fun moblinChatFiltersAndChatEnabledGateSpeechInFirstMatchOrder() {
        // chat.enabled = false blocks even live messages (e.g. forwarded chat).
        val disabledChat = SettingsChat(enabled = false, textToSpeechEnabled = true)
        assertFalse(SpeechPolicy.isEnabledForMessage(disabledChat, post(), isBluetoothAudioOutput = true))

        // Upstream SettingsSuite filter vectors + first-match order.
        val allowVip = SettingsChatFilter(enabled = true, user = "Erik", textToSpeech = true)
        val blockErik = SettingsChatFilter(enabled = true, user = "erik", textToSpeech = false)
        val blockPrefix = SettingsChatFilter(enabled = true, user = "", messageStartWords = listOf("hell", "h"), textToSpeech = false)
        val disabledBlock = SettingsChatFilter(enabled = false, user = "Alice", textToSpeech = false)

        // First match wins: allowVip precedes blockErik -> spoken.
        val allowFirst = SettingsChat(textToSpeechEnabled = true, filters = listOf(allowVip, blockErik))
        assertTrue(SpeechPolicy.isEnabledForMessage(allowFirst, post(user = "ERIK"), isBluetoothAudioOutput = true))

        // Reversed order: blockErik precedes allowVip -> blocked.
        val blockFirst = SettingsChat(textToSpeechEnabled = true, filters = listOf(blockErik, allowVip))
        assertFalse(SpeechPolicy.isEnabledForMessage(blockFirst, post(user = "Erik"), isBluetoothAudioOutput = true))

        // Disabled filter is ignored.
        val withDisabled = SettingsChat(textToSpeechEnabled = true, filters = listOf(disabledBlock))
        assertTrue(SpeechPolicy.isEnabledForMessage(withDisabled, post(user = "Alice"), isBluetoothAudioOutput = true))

        // Multi-word prefix filter: exact match on earlier words, prefix match on last word.
        val withPrefix = SettingsChat(textToSpeechEnabled = true, filters = listOf(blockPrefix))
        assertFalse(
            SpeechPolicy.isEnabledForMessage(
                withPrefix,
                post(segments = makeChatPostTextSegments("hell hi ho")),
                isBluetoothAudioOutput = true,
            ),
        )
        assertTrue(
            SpeechPolicy.isEnabledForMessage(
                withPrefix,
                post(segments = makeChatPostTextSegments("hello hi ho")),
                isBluetoothAudioOutput = true,
            ),
        )
    }

    private companion object {
        val DEFAULT_VOICES = listOf(
            DeviceSpeechVoice("en-us-local", "en-US", "en", "English (US)"),
            DeviceSpeechVoice("en-us-alt", "en-US", "en", "English (US) Alt"),
            DeviceSpeechVoice("de-de-local", "de-DE", "de", "German (DE)"),
            DeviceSpeechVoice("sv-se-local", "sv-SE", "sv", "Swedish (SE)"),
        )
    }
}
