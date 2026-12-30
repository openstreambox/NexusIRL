@file:Suppress("ktlint:standard:max-line-length")

package io.github.mesmerize08.nexusirl.chat.speech

import io.github.mesmerize08.nexusirl.chat.ChatListener
import io.github.mesmerize08.nexusirl.chat.ChatPost
import io.github.mesmerize08.nexusirl.chat.kick.KickChat
import io.github.mesmerize08.nexusirl.chat.twitch.TwitchChat
import io.github.mesmerize08.nexusirl.chat.youtube.YouTubeLiveChat
import io.github.mesmerize08.nexusirl.settings.SettingsChat
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * End-to-end parser-to-speech regression tests feeding raw Twitch IRC lines, Kick Pusher JSON,
 * and YouTube `get_live_chat` JSON through the real platform parsers into [ChatTextToSpeech].
 */
class ChatParserToSpeechTest {
    private class Harness(
        var settings: SettingsChat =
            SettingsChat(
                enabled = true,
                textToSpeechEnabled = true,
                textToSpeechSayUsername = false,
                textToSpeechPauseBetweenMessages = 0.5,
            ),
    ) {
        val spoken = mutableListOf<String>()
        private var currentFinish: (() -> Unit)? = null
        var nowNanos = 1_000_000_000L
        private val timers = mutableListOf<Pair<Long, () -> Unit>>()

        private val speaker = object : SpeechSpeaker {
            override fun availableVoices() = listOf(DeviceSpeechVoice("en-local", "en-US", "en", "English"))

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
        }

        private val scheduler = object : SpeechScheduler {
            override fun execute(task: () -> Unit) = task()

            override fun schedule(delayMillis: Long, task: () -> Unit): SpeechScheduler.Cancellable {
                val entry = (nowNanos + delayMillis * 1_000_000L) to task
                timers += entry
                return object : SpeechScheduler.Cancellable {
                    override fun cancel() {
                        timers.remove(entry)
                    }
                }
            }
        }

        val tts = ChatTextToSpeech(speaker, scheduler, clockNanos = { nowNanos }, defaultSystemLanguage = { "en" }).also {
            it.applySettings(settings, listOf("@streamer"))
        }

        val listener = object : ChatListener {
            override fun onPost(post: ChatPost) {
                if (!SpeechPolicy.isEnabledForMessage(settings, post, isBluetoothAudioOutput = true)) {
                    return
                }
                val message = SpeechPolicy.cleanMessageText(post, settings.textToSpeechSayEmotes)
                if (message.isNotEmpty()) {
                    tts.say(post.messageId, post.displayName.ifBlank { post.user }, post.userId, message, post.isRedemption())
                }
            }

            override fun onKickAlert(alert: io.github.mesmerize08.nexusirl.chat.KickAlert) {
                // Match ChatController default SettingsKickAlerts (bans do not post to chat by default).
                if (alert.type != io.github.mesmerize08.nexusirl.chat.KickAlertType.BAN) {
                    onPost(alert.post)
                }
            }

            override fun onDeleteMessage(messageId: String) = tts.deleteMessage(messageId)

            override fun onDeleteUser(userId: String) = tts.deleteUser(userId)
        }

        fun drain(steps: Int = 10) {
            repeat(steps) {
                val finish = currentFinish
                currentFinish = null
                finish?.invoke()
                nowNanos += 1_000_000_000L
                val due = timers.filter { it.first <= nowNanos }.sortedBy { it.first }
                timers.removeAll(due.toSet())
                due.forEach { it.second() }
            }
        }
    }

    @Test
    fun rawTwitchIrcMessagesSharedChatAndModerationFlowIntoSpeechQueue() {
        val harness = Harness(
            SettingsChat(
                enabled = true,
                textToSpeechEnabled = true,
                textToSpeechSayUsername = false,
                textToSpeechSharedChat = false,
                textToSpeechPauseBetweenMessages = 0.5,
            ),
        )
        val twitch = TwitchChat("streamer", harness.listener)

        twitch.handleLine(
            "@display-name=Alice;id=t1;user-id=u1;room-id=100 :alice!alice@alice.tmi.twitch.tv PRIVMSG #streamer :first twitch",
        )
        twitch.handleLine("@display-name=Bob;id=t2;user-id=u2;room-id=100 :bob!bob@bob.tmi.twitch.tv PRIVMSG #streamer :deleted message")
        twitch.handleLine("@display-name=Carl;id=t3;user-id=u3;room-id=100 :carl!carl@carl.tmi.twitch.tv PRIVMSG #streamer :timed out user")
        twitch.handleLine(
            "@display-name=Partner;id=t4;user-id=u4;room-id=100;source-room-id=200 :p!p@p.tmi.twitch.tv PRIVMSG #streamer :other channel",
        )
        twitch.handleLine("@display-name=Dana;id=t5;user-id=u5;room-id=100 :dana!dana@dana.tmi.twitch.tv PRIVMSG #streamer :final twitch")
        // Delete t2 by CLEARMSG and purge u3 by CLEARCHAT while t1 is still speaking.
        twitch.handleLine("@target-msg-id=t2 :tmi.twitch.tv CLEARMSG #streamer :deleted message")
        twitch.handleLine("@target-user-id=u3 :tmi.twitch.tv CLEARCHAT #streamer :carl")

        harness.drain()
        assertEquals(listOf("first twitch", "final twitch"), harness.spoken)
    }

    @Test
    fun rawKickPusherMessagesEmoteStrippingAndModerationFlowIntoSpeechQueue() {
        val harness = Harness()
        val kick = KickChat("streamer", harness.listener)

        fun chatEvent(id: String, userId: Long, user: String, content: String): String {
            val escaped = content.replace("\\", "\\\\").replace("\"", "\\\"")
            return """{"event":"App\\Events\\ChatMessageEvent","data":"{\"id\":\"$id\",\"content\":\"$escaped\",\"sender\":{\"id\":$userId,\"username\":\"$user\",\"identity\":{\"color\":\"#ffffff\",\"badges\":[]}}}"}"""
        }

        kick.handleMessage(chatEvent("k1", 10, "Alice", "hello [emote:123:KEKW] kick"))
        kick.handleMessage(chatEvent("k2", 11, "Bob", "delete me on kick"))
        kick.handleMessage(chatEvent("k3", 12, "Carl", "ban me on kick"))
        kick.handleMessage(chatEvent("k4", 13, "Dana", "survives on kick"))
        // Delete k2 and ban user 12 while k1 is speaking.
        kick.handleMessage("""{"event":"App\\Events\\MessageDeletedEvent","data":"{\"message\":{\"id\":\"k2\"}}"}""")
        kick.handleMessage(
            """{"event":"App\\Events\\UserBannedEvent","data":"{\"user\":{\"id\":12,\"username\":\"Carl\"},\"permanent\":false}"}""",
        )

        harness.drain()
        assertEquals(listOf("hello kick", "survives on kick"), harness.spoken)
    }

    @Test
    fun rawYouTubeLiveChatHistoryAndModerationFlowIntoSpeechQueue() {
        val harness = Harness()
        val yt = YouTubeLiveChat("video", harness.listener)

        fun batch(actions: List<String>) =
            """{"continuationContents":{"liveChatContinuation":{"continuations":[{"invalidationContinuationData":{"continuation":"next"}}],"actions":[${actions.joinToString(
                ",",
            )}]}}}"""

        fun msg(id: String, channelId: String, author: String, text: String) =
            """{"addChatItemAction":{"item":{"liveChatTextMessageRenderer":{"id":"$id","authorName":{"simpleText":"$author"},"authorExternalChannelId":"$channelId","message":{"runs":[{"text":"$text"}]}}}}}"""

        // Replay batch (live = false) must never be spoken.
        yt.handleGetLiveChat(batch(listOf(msg("y0", "UC0", "Old", "pre connect replay"))), live = false)
        // Live batch with three messages, followed by delete of y2 and author ban of UC3.
        yt.handleGetLiveChat(
            batch(
                listOf(
                    msg("y1", "UC1", "Alice", "first youtube"),
                    msg("y2", "UC2", "Bob", "deleted youtube"),
                    msg("y3", "UC3", "Carl", "banned youtube"),
                    msg("y4", "UC4", "Dana", "final youtube"),
                    """{"markChatItemAsDeletedAction":{"targetItemId":"y2"}}""",
                    """{"markChatItemsByAuthorAsDeletedAction":{"externalChannelId":"UC3"}}""",
                ),
            ),
            live = true,
        )

        harness.drain()
        assertEquals(listOf("first youtube", "final youtube"), harness.spoken)
    }
}
