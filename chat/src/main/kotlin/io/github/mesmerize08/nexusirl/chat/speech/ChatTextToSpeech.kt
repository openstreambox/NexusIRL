// Port of Moblin/Various/ChatTextToSpeech.swift and Moblin/Various/Model/ModelTextToSpeech.swift
// @6c649424f. Queue, text cleaning, filters and language selection live here in pure JVM Kotlin;
// Android's TextToSpeech engine, audio focus and output route monitoring sit behind [SpeechSpeaker].
package io.github.mesmerize08.nexusirl.chat.speech

import io.github.mesmerize08.nexusirl.chat.ChatPost
import io.github.mesmerize08.nexusirl.chat.ChatPostSegment
import io.github.mesmerize08.nexusirl.settings.SettingsChat
import io.github.mesmerize08.nexusirl.settings.SettingsChatFilter
import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import java.util.Locale

/** Language detected for one chat message, with confidence in `0f..1f`. */
data class LanguageDetection(val languageCode: String, val confidence: Float)

/** Detects the dominant language of a message (null when unavailable or undetermined). */
fun interface LanguageDetector {
    fun detect(text: String): LanguageDetection?
}

/** Platform speech synthesizer (Android `TextToSpeech` in `:app`, fake in JVM tests). */
interface SpeechSpeaker {
    /** False while the platform speech engine is still initializing asynchronously. */
    fun isReady(): Boolean = true

    /**
     * Whether speech would be played over Bluetooth, as far as this can be told before playing. A
     * message is only heard over Bluetooth if it is also spoken with `bluetoothOnly`.
     */
    fun isOutputBluetoothConfirmed(): Boolean = true

    fun availableVoices(): List<DeviceSpeechVoice>

    /**
     * Speaks [text] with [voiceId], one of [availableVoices], in [languageCode], at Moblin [rate]
     * (`0.3..0.6`) and [volume] (`0.3..1.0`). Stays silent if that voice cannot be used, and with
     * [bluetoothOnly] from the moment the output is not confirmed to be Bluetooth. Always invokes
     * [onFinished] when done, stopped early or on error, unless [stop] was called first.
     */
    fun speak(
        text: String,
        voiceId: String,
        languageCode: String,
        rate: Float,
        volume: Float,
        bluetoothOnly: Boolean,
        onFinished: () -> Unit,
    )

    /** Immediately stops any current speech. */
    fun stop()

    /** Called when the queue goes idle or pauses so the implementation can release audio focus. */
    fun onIdle() {}
}

/** Serial execution and single-shot timers for [ChatTextToSpeech] (fakeable for deterministic tests). */
interface SpeechScheduler {
    fun execute(task: () -> Unit)

    fun schedule(delayMillis: Long, task: () -> Unit): Cancellable

    interface Cancellable {
        fun cancel()
    }
}

/** Snapshot of queue/playback state for UI and tests. */
data class ChatSpeechState(val isSpeaking: Boolean = false, val paused: Boolean = false, val queuedCount: Int = 0)

/**
 * Upstream `ModelTextToSpeech.swift` gating and message text cleaning helpers.
 */
object SpeechPolicy {
    /** Upstream `isTextToSpeechOutputAllowed()`. */
    fun isOutputAllowed(chat: SettingsChat, isBluetoothAudioOutput: Boolean): Boolean =
        !chat.textToSpeechBluetoothSpeakerOnly || isBluetoothAudioOutput

    /**
     * Upstream `SettingsChatFilter.isMatching(user:segments:)` (`SettingsChat.swift` @6c649424f).
     *
     * Difference from upstream: text segments are trimmed before they are compared with
     * [SettingsChatFilter.messageStartWords]. In both apps each word segment of a message carries a
     * trailing space. Upstream compares it untrimmed, so there a rule of several words never matches
     * a message, as only its last word is compared as a prefix. Here such a rule matches.
     */
    fun matchesChatFilter(filter: SettingsChatFilter, user: String?, segments: List<ChatPostSegment>): Boolean {
        if (!filter.enabled) {
            return false
        }
        if (filter.user.isNotEmpty() && (user == null || !user.equals(filter.user, ignoreCase = true))) {
            return false
        }
        val iterator = segments.iterator()
        for ((index, word) in filter.messageStartWords.withIndex()) {
            val text = nextNonEmptyText(iterator) ?: return false
            if (index == filter.messageStartWords.lastIndex) {
                if (!text.startsWith(word)) {
                    return false
                }
            } else if (text != word) {
                return false
            }
        }
        return true
    }

    /** Upstream `ModelChat.evaluateFilters`: first matching filter in list order wins. */
    fun evaluateChatFilter(filters: List<SettingsChatFilter>, user: String?, segments: List<ChatPostSegment>): SettingsChatFilter? =
        filters.firstOrNull { matchesChatFilter(it, user, segments) }

    private fun nextNonEmptyText(iterator: Iterator<ChatPostSegment>): String? {
        while (iterator.hasNext()) {
            val text = iterator.next().text?.trim()
            if (!text.isNullOrEmpty()) {
                return text
            }
        }
        return null
    }

    /** Upstream `isTextToSpeechEnabledForMessage(post:)`, plus `chat.enabled` and `usernamesToIgnore`. */
    fun isEnabledForMessage(chat: SettingsChat, post: ChatPost, isBluetoothAudioOutput: Boolean): Boolean {
        if (!chat.enabled || !chat.textToSpeechEnabled || !post.live) {
            return false
        }
        if (evaluateChatFilter(chat.filters, post.user, post.segments)?.textToSpeech == false) {
            return false
        }
        if (!chat.textToSpeechSharedChat && post.isFromOtherChannel) {
            return false
        }
        if (!isOutputAllowed(chat, isBluetoothAudioOutput)) {
            return false
        }
        if (chat.textToSpeechSubscribersOnly && !post.isSubscriber) {
            return false
        }
        if (post.bits != null) {
            return false
        }
        return post.user.isNotBlank()
    }

    /** Upstream `setTextToSpeechStreamerMentions()`. */
    fun streamerMentions(twitchChannelName: String, kickChannelName: String): List<String> = buildList {
        val twitch = twitchChannelName.trim()
        if (twitch.isNotEmpty()) {
            add("@$twitch")
        }
        val kick = kickChannelName.trim()
        if (kick.isNotEmpty()) {
            add("@$kick")
        }
    }

    /**
     * Extracts readable text from [post] (skipping emotes when [sayEmotes] is false), strips
     * invisible spam/tag characters and control codes, and collapses whitespace.
     */
    fun cleanMessageText(post: ChatPost, sayEmotes: Boolean): String = cleanText(post.text(emoteNames = sayEmotes))

    fun cleanText(raw: String): String {
        if (raw.isEmpty()) {
            return ""
        }
        val cleaned = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            val charCount = Character.charCount(cp)
            val invisible = cp == 0x034F ||
                cp in 0x200B..0x200F ||
                cp == 0x2060 ||
                cp == 0xFEFF ||
                cp in 0xE0000..0xE007F ||
                (Character.isISOControl(cp) && !Character.isWhitespace(cp))
            if (!invisible) {
                if (Character.isWhitespace(cp)) {
                    cleaned.append(' ')
                } else {
                    cleaned.appendCodePoint(cp)
                }
            }
            i += charCount
        }
        return WHITESPACE.replace(cleaned.toString(), " ").trim()
    }

    /**
     * Maps Moblin's `AVSpeechUtterance.rate` (`0.3..0.6`, default `0.4`, where iOS normal speech
     * rate is `0.5`) to Android `TextToSpeech.setSpeechRate` (`1.0` = normal).
     */
    fun moblinRateToAndroidSpeechRate(rate: Float): Float = (rate * 2.0f).coerceIn(0.5f, 1.5f)

    private val WHITESPACE = Regex("\\s+")
}

/**
 * Upstream `ChatTextToSpeech`: serial queue, filters, language selection and pause timing.
 *
 * Difference from upstream: [messageQueue] and [prioritizedMessageQueue] are bounded (dropping
 * the oldest queued entries past [maxQueueSize]) and drop messages older than [maxMessageAgeMillis]
 * when dequeued, so a busy chat burst never builds up minutes of speech.
 */
class ChatTextToSpeech(
    private val speaker: SpeechSpeaker,
    private val scheduler: SpeechScheduler,
    private val languageDetector: LanguageDetector = LanguageDetector { null },
    private val clockNanos: () -> Long = System::nanoTime,
    private val defaultSystemLanguage: () -> String = { Locale.getDefault().language },
    private val maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    private val maxMessageAgeMillis: Long = DEFAULT_MAX_MESSAGE_AGE_MILLIS,
    private val duplicateWindowMillis: Long = DEFAULT_DUPLICATE_WINDOW_MILLIS,
    private val onStateChanged: (ChatSpeechState) -> Unit = {},
) {
    private data class QueuedMessage(
        val messageId: String?,
        val userId: String?,
        val user: String,
        val message: String,
        val isRedemption: Boolean,
        val isPreview: Boolean,
        val enqueuedAtNanos: Long,
        val plainTextPreview: Boolean = false,
        val previewLanguageCode: String? = null,
        val previewVoiceId: String? = null,
        val previewRate: Float? = null,
        val previewVolume: Float? = null,
    )

    private data class RecentMessage(val normalizedText: String, val timestampNanos: Long)

    private var rate: Float = 0.4f
    private var volume: Float = 0.6f
    private var sayUsername: Boolean = true
    private var defaultLanguage: String? = null
    private var detectLanguagePerMessage: Boolean = false
    private var pauseBetweenMessages: Double = 1.0
    private var voices: Map<String, SettingsVoice> = emptyMap()
    private val messageQueue = ArrayDeque<QueuedMessage>()
    private val prioritizedMessageQueue = ArrayDeque<QueuedMessage>()
    private val recentMessages = ArrayDeque<RecentMessage>()
    private var latestUserThatSaidSomething: String? = null
    private var sayLatestUserAgainNanos: Long = 0L
    private var filterEnabled: Boolean = true
    private var filterMentionsEnabled: Boolean = true
    private var filterMentionsOnlyAtStart: Boolean = false
    private var bluetoothSpeakerOnly: Boolean = false
    private var streamerMentions: List<String> = emptyList()
    private var running: Boolean = true
    private var paused: Boolean = false
    private var currentlyPlayingMessage: QueuedMessage? = null
    private var isSpeaking: Boolean = false
    private var isPausingBetweenMessages: Boolean = false
    private var pauseTimer: SpeechScheduler.Cancellable? = null
    private var utteranceGeneration: Long = 0L

    fun applySettings(chat: SettingsChat, streamerMentions: List<String>) {
        scheduler.execute {
            rate = chat.textToSpeechRate
            volume = chat.textToSpeechSayVolume
            sayUsername = chat.textToSpeechSayUsername
            defaultLanguage = chat.textToSpeechDefaultLanguage
            detectLanguagePerMessage = chat.textToSpeechDetectLanguagePerMessage
            pauseBetweenMessages = chat.textToSpeechPauseBetweenMessages
            voices = chat.textToSpeechLanguageVoices
            filterEnabled = chat.textToSpeechFilter
            filterMentionsEnabled = chat.textToSpeechFilterMentions
            filterMentionsOnlyAtStart = chat.textToSpeechFilterMentionsOnlyAtStart
            updateBluetoothSpeakerOnly(chat.textToSpeechBluetoothSpeakerOnly)
            this.streamerMentions = streamerMentions.map { it.lowercase(Locale.ROOT) }
        }
    }

    fun say(messageId: String?, user: String, userId: String?, message: String, isRedemption: Boolean) {
        val cleaned = SpeechPolicy.cleanText(message)
        if (cleaned.isEmpty()) {
            return
        }
        scheduler.execute {
            if (!running) {
                return@execute
            }
            enqueueBounded(
                messageQueue,
                QueuedMessage(
                    messageId = messageId,
                    userId = userId,
                    user = user,
                    message = cleaned,
                    isRedemption = isRedemption,
                    isPreview = false,
                    enqueuedAtNanos = clockNanos(),
                ),
            )
            publishState()
            trySayNextMessage()
        }
    }

    fun sayPrioritized(user: String, message: String) {
        val cleaned = SpeechPolicy.cleanText(message)
        if (cleaned.isEmpty()) {
            return
        }
        scheduler.execute {
            if (!running) {
                return@execute
            }
            enqueueBounded(
                prioritizedMessageQueue,
                QueuedMessage(
                    messageId = null,
                    userId = null,
                    user = user,
                    message = cleaned,
                    isRedemption = false,
                    isPreview = false,
                    enqueuedAtNanos = clockNanos(),
                ),
            )
            publishState()
            trySayNextMessage()
        }
    }

    fun sayPreview(user: String, message: String) {
        val cleaned = SpeechPolicy.cleanText(message)
        if (cleaned.isEmpty()) {
            return
        }
        scheduler.execute {
            if (!running) {
                return@execute
            }
            enqueueBounded(
                messageQueue,
                QueuedMessage(
                    messageId = null,
                    userId = null,
                    user = user,
                    message = cleaned,
                    isRedemption = false,
                    isPreview = true,
                    enqueuedAtNanos = clockNanos(),
                ),
            )
            publishState()
            trySayNextMessage()
        }
    }

    /**
     * Queues a voice-picker test sample through the prioritized queue so active chat finishes
     * cleanly and waiting chat resumes afterwards without losing messages or wedging playback.
     */
    fun sayVoicePreview(languageCode: String, voiceId: String?, rate: Float, volume: Float, text: String) {
        val cleaned = SpeechPolicy.cleanText(text)
        if (cleaned.isEmpty()) {
            return
        }
        scheduler.execute {
            if (!running) {
                return@execute
            }
            enqueueBounded(
                prioritizedMessageQueue,
                QueuedMessage(
                    messageId = null,
                    userId = null,
                    user = "",
                    message = cleaned,
                    isRedemption = false,
                    isPreview = true,
                    enqueuedAtNanos = clockNanos(),
                    plainTextPreview = true,
                    previewLanguageCode = languageCode,
                    previewVoiceId = voiceId,
                    previewRate = rate,
                    previewVolume = volume,
                ),
            )
            publishState()
            trySayNextMessage()
        }
    }

    fun deleteMessage(messageId: String) {
        scheduler.execute {
            messageQueue.removeAll { it.messageId == messageId }
            prioritizedMessageQueue.removeAll { it.messageId == messageId }
            if (currentlyPlayingMessage?.messageId == messageId) {
                skipCurrentMessageInternal()
            } else {
                publishState()
            }
        }
    }

    fun deleteUser(userId: String) {
        scheduler.execute {
            messageQueue.removeAll { it.userId == userId }
            prioritizedMessageQueue.removeAll { it.userId == userId }
            if (currentlyPlayingMessage?.userId == userId) {
                skipCurrentMessageInternal()
            } else {
                publishState()
            }
        }
    }

    fun setRate(rate: Float) = scheduler.execute { this.rate = rate }

    fun setVolume(volume: Float) = scheduler.execute { this.volume = volume }

    fun setVoices(voices: Map<String, SettingsVoice>) = scheduler.execute { this.voices = voices }

    fun setSayUsername(value: Boolean) = scheduler.execute { this.sayUsername = value }

    fun setFilter(value: Boolean) = scheduler.execute { this.filterEnabled = value }

    fun setFilterMentions(value: Boolean) = scheduler.execute { this.filterMentionsEnabled = value }

    fun setFilterMentionsOnlyAtStart(value: Boolean) = scheduler.execute { this.filterMentionsOnlyAtStart = value }

    fun setStreamerMentions(mentions: List<String>) = scheduler.execute {
        this.streamerMentions = mentions.map { it.lowercase(Locale.ROOT) }
    }

    fun setDefaultLanguage(value: String?) = scheduler.execute { this.defaultLanguage = value }

    fun setDetectLanguagePerMessage(value: Boolean) = scheduler.execute { this.detectLanguagePerMessage = value }

    fun setPauseBetweenMessages(value: Double) = scheduler.execute { this.pauseBetweenMessages = value }

    fun setBluetoothSpeakerOnly(value: Boolean) = scheduler.execute { updateBluetoothSpeakerOnly(value) }

    fun reset(running: Boolean) {
        scheduler.execute {
            this.running = running
            utteranceGeneration += 1
            speaker.stop()
            speaker.onIdle()
            isSpeaking = false
            stopPauseBetweenMessages()
            currentlyPlayingMessage = null
            latestUserThatSaidSomething = null
            messageQueue.clear()
            prioritizedMessageQueue.clear()
            recentMessages.clear()
            publishState()
        }
    }

    fun skipCurrentMessage() {
        scheduler.execute { skipCurrentMessageInternal() }
    }

    fun play() {
        scheduler.execute {
            paused = false
            publishState()
            trySayNextMessage()
        }
    }

    fun pause() {
        scheduler.execute {
            paused = true
            publishState()
            if (!isSpeaking) {
                speaker.onIdle()
            }
        }
    }

    /** Wakes the queue after the speech engine finishes initializing asynchronously. */
    fun onEngineReady() {
        scheduler.execute { trySayNextMessage() }
    }

    private fun enqueueBounded(queue: ArrayDeque<QueuedMessage>, item: QueuedMessage) {
        while (queue.size >= maxQueueSize && queue.isNotEmpty()) {
            queue.removeFirst()
        }
        queue.addLast(item)
    }

    private fun updateBluetoothSpeakerOnly(value: Boolean) {
        val isTurnedOn = value && !bluetoothSpeakerOnly
        bluetoothSpeakerOnly = value
        if (isTurnedOn && currentlyPlayingMessage?.isPreview == false) {
            // The current message was started without keeping it on Bluetooth.
            skipCurrentMessageInternal()
        }
    }

    private fun skipCurrentMessageInternal() {
        if (!isSpeaking && currentlyPlayingMessage == null) {
            return
        }
        utteranceGeneration += 1
        speaker.stop()
        isSpeaking = false
        currentlyPlayingMessage = null
        publishState()
        if (running) {
            sayNextMessageAfterPause(SKIP_PAUSE_SECONDS)
        } else {
            speaker.onIdle()
        }
    }

    private fun stopPauseBetweenMessages() {
        pauseTimer?.cancel()
        pauseTimer = null
        isPausingBetweenMessages = false
    }

    private fun hasQueuedMessages(): Boolean = prioritizedMessageQueue.isNotEmpty() || messageQueue.isNotEmpty()

    private fun isFilteredOut(message: String, detection: LanguageDetection?, nowNanos: Long, isPreview: Boolean): Boolean {
        if (isPreview) {
            return false
        }
        if (isFilteredOutFilter(message, detection, nowNanos)) {
            return true
        }
        if (isFilteredOutFilterMentions(message)) {
            return true
        }
        return false
    }

    private fun isFilteredOutFilter(message: String, detection: LanguageDetection?, nowNanos: Long): Boolean {
        if (!filterEnabled) {
            return false
        }
        if (detection != null && detection.confidence < 0.7f && message.length > 30) {
            return true
        }
        if (message.startsWith("!")) {
            return true
        }
        if (containsLink(message)) {
            return true
        }
        if (isRepeatedText(message, nowNanos)) {
            return true
        }
        return false
    }

    private fun containsLink(message: String): Boolean = message.contains("https", ignoreCase = true) ||
        message.contains("http://", ignoreCase = true) ||
        WWW_LINK.containsMatchIn(message)

    private fun isRepeatedText(message: String, nowNanos: Long): Boolean {
        if (REPEATED_CHAR.containsMatchIn(message) ||
            REPEATED_SHORT_PATTERN.containsMatchIn(message) ||
            REPEATED_WORD_OR_PHRASE.containsMatchIn(message)
        ) {
            return true
        }
        pruneRecentMessages(nowNanos)
        val normalized = message.lowercase(Locale.ROOT)
        return recentMessages.any { it.normalizedText == normalized }
    }

    private fun recordSpokenText(message: String, nowNanos: Long) {
        pruneRecentMessages(nowNanos)
        recentMessages.addLast(RecentMessage(message.lowercase(Locale.ROOT), nowNanos))
        while (recentMessages.size > MAX_RECENT_MESSAGES) {
            recentMessages.removeFirst()
        }
    }

    private fun pruneRecentMessages(nowNanos: Long) {
        val cutoff = nowNanos - duplicateWindowMillis * 1_000_000L
        while (recentMessages.isNotEmpty() && recentMessages.first().timestampNanos < cutoff) {
            recentMessages.removeFirst()
        }
    }

    private fun isFilteredOutFilterMentions(message: String): Boolean {
        if (!hasMentionToFilter(message)) {
            return false
        }
        return !isStreamerMentioned(message)
    }

    private fun hasMentionToFilter(message: String): Boolean {
        if (!filterMentionsEnabled) {
            return false
        }
        if (message.startsWith("@")) {
            return true
        }
        if (filterMentionsOnlyAtStart) {
            return false
        }
        return message.contains(" @")
    }

    private fun isStreamerMentioned(message: String): Boolean {
        if (streamerMentions.isEmpty()) {
            return false
        }
        val words = message.lowercase(Locale.ROOT).split(" ")
        for (mention in streamerMentions) {
            if (words.any { it == mention || it.trimEnd(',', '.', ':', ';', '!', '?') == mention }) {
                return true
            }
        }
        return false
    }

    private fun resolveVoice(message: QueuedMessage, nowNanos: Long): Pair<ResolvedSpeechVoice, String>? {
        if (message.plainTextPreview) {
            val lang = TextToSpeechVoiceResolver.normalizeLanguageCode(
                message.previewLanguageCode ?: defaultLanguage ?: defaultSystemLanguage(),
            )
            val availableVoices = speaker.availableVoices()
            val explicit = message.previewVoiceId?.takeIf { it.isNotEmpty() }
            val resolved = if (explicit != null && availableVoices.any { it.id == explicit }) {
                ResolvedSpeechVoice(explicit, lang)
            } else {
                TextToSpeechVoiceResolver.find(emptyMap(), availableVoices, lang)
            } ?: return null
            return resolved to ""
        }
        val detection = if (detectLanguagePerMessage || filterEnabled) {
            languageDetector.detect(message.message)
        } else {
            null
        }
        if (isFilteredOut(message.message, detection, nowNanos, message.isPreview)) {
            return null
        }
        val availableVoices = speaker.availableVoices()
        val fallbackLanguage = defaultLanguage?.takeIf { it.isNotBlank() } ?: defaultSystemLanguage()
        val detectedLanguage = if (detectLanguagePerMessage) detection?.languageCode?.takeIf { it.isNotBlank() } else null
        val language = detectedLanguage ?: fallbackLanguage
        val voice = TextToSpeechVoiceResolver.find(voices, availableVoices, language)
            ?: if (detectedLanguage != null && detectedLanguage != fallbackLanguage) {
                TextToSpeechVoiceResolver.find(voices, availableVoices, fallbackLanguage)
            } else {
                null
            }
            ?: return null
        return voice to TextToSpeechVoiceResolver.says(voice.languageCode)
    }

    private fun trySayNextMessage() {
        if (!running || isSpeaking || isPausingBetweenMessages || !speaker.isReady()) {
            return
        }
        val now = clockNanos()
        val next = findNextMessageToSay(now)
        if (next == null) {
            publishState()
            speaker.onIdle()
            return
        }
        val (message, voice, says) = next
        if (!message.isPreview && bluetoothSpeakerOnly && !speaker.isOutputBluetoothConfirmed()) {
            // Active audio route is not confirmed Bluetooth: drop waiting chat without speaking.
            messageQueue.removeAll { !it.isPreview }
            prioritizedMessageQueue.removeAll { !it.isPreview }
            publishState()
            speaker.onIdle()
            return
        }
        currentlyPlayingMessage = message
        val text = when {
            message.plainTextPreview -> message.message
            message.isRedemption -> "${message.user} ${message.message}"
            (sayUsername && shouldSayUser(message.user, now)) || message.isPreview -> {
                if (says.isNotEmpty()) "${message.user} $says: ${message.message}" else "${message.user}: ${message.message}"
            }
            else -> message.message
        }
        if (!message.isPreview) {
            recordSpokenText(message.message, now)
            latestUserThatSaidSomething = message.user
            sayLatestUserAgainNanos = now + SAY_USER_AGAIN_NANOS
        }
        isSpeaking = true
        val generation = ++utteranceGeneration
        publishState()
        speaker.speak(
            text = text,
            voiceId = voice.voiceId,
            languageCode = voice.languageCode,
            rate = message.previewRate ?: rate,
            volume = message.previewVolume ?: volume,
            bluetoothOnly = bluetoothSpeakerOnly && !message.isPreview,
            onFinished = { sayFinished(generation) },
        )
    }

    private fun findNextMessageToSay(nowNanos: Long): Triple<QueuedMessage, ResolvedSpeechVoice, String>? {
        val maxAgeNanos = maxMessageAgeMillis * 1_000_000L
        while (true) {
            val message = if (paused) {
                if (prioritizedMessageQueue.firstOrNull()?.isPreview == true) {
                    prioritizedMessageQueue.removeFirst()
                } else {
                    return null
                }
            } else {
                prioritizedMessageQueue.removeFirstOrNull() ?: messageQueue.removeFirstOrNull() ?: return null
            }
            if (!message.isPreview && maxAgeNanos > 0L && (nowNanos - message.enqueuedAtNanos) > maxAgeNanos) {
                continue
            }
            val (voice, says) = resolveVoice(message, nowNanos) ?: continue
            return Triple(message, voice, says)
        }
    }

    private fun shouldSayUser(user: String, nowNanos: Long): Boolean {
        if (user != latestUserThatSaidSomething) {
            return true
        }
        return nowNanos > sayLatestUserAgainNanos
    }

    private fun sayFinished(generation: Long) {
        scheduler.execute {
            if (generation != utteranceGeneration) {
                return@execute
            }
            isSpeaking = false
            currentlyPlayingMessage = null
            // Always release transient audio focus between utterances.
            speaker.onIdle()
            publishState()
            if (running) {
                sayNextMessageAfterPause(pauseBetweenMessages)
            }
        }
    }

    private fun sayNextMessageAfterPause(pauseSeconds: Double) {
        stopPauseBetweenMessages()
        val delayMillis = (pauseSeconds * 1000.0).toLong().coerceAtLeast(0L)
        if (delayMillis == 0L) {
            trySayNextMessage()
            return
        }
        isPausingBetweenMessages = true
        pauseTimer = scheduler.schedule(delayMillis) {
            isPausingBetweenMessages = false
            pauseTimer = null
            trySayNextMessage()
        }
    }

    private fun publishState() {
        onStateChanged(
            ChatSpeechState(
                isSpeaking = isSpeaking,
                paused = paused,
                queuedCount = prioritizedMessageQueue.size + messageQueue.size,
            ),
        )
    }

    companion object {
        const val DEFAULT_MAX_QUEUE_SIZE = 10
        const val DEFAULT_MAX_MESSAGE_AGE_MILLIS = 60_000L
        const val DEFAULT_DUPLICATE_WINDOW_MILLIS = 15_000L
        private const val SKIP_PAUSE_SECONDS = 0.5
        private const val SAY_USER_AGAIN_NANOS = 30_000_000_000L
        private const val MAX_RECENT_MESSAGES = 16

        private val WWW_LINK = Regex("""(?i)(?:^|\s)www\.\S+""")
        private val REPEATED_CHAR = Regex("""(.)\1{5,}""")
        private val REPEATED_SHORT_PATTERN = Regex("""(?i)(.{2,4})\1{4,}""")
        private val REPEATED_WORD_OR_PHRASE = Regex("""(?i)\b(\S+(?:\s+\S+)?)(\s+\1){3,}\b""")
    }
}
