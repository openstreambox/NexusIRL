package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsStoreTextToSpeechTest {
    @TempDir
    lateinit var directory: File

    // Low-entropy fake values so secret scanners do not flag test fixtures.
    private val fakeTtsMonsterToken = "faketoken-aaaaaaaaaaaa"
    private val fakeElevenLabsKey = "fakeapikey-bbbbbbbbbbbb"

    @Test
    fun textToSpeechSettingsSurviveRestartAndIosRoundTripWithPaidSecretsProtected() {
        val secrets = InMemorySecretStore()
        val file = File(directory, "settings.json")
        val store = SettingsStore(file, secrets)
        val iosJson = """
            {
              "chat": {
                "textToSpeechEnabled": true,
                "textToSpeechDefaultLanguage": "de",
                "textToSpeechDetectLanguagePerMessage": true,
                "textToSpeechSayUsername": false,
                "textToSpeechSayEmotes": true,
                "textToSpeechRate": 0.55,
                "textToSpeechSayVolume": 0.8,
                "textToSpeechSubscribersOnly": true,
                "textToSpeechSharedChat": false,
                "textToSpeechFilter": true,
                "textToSpeechFilterMentions": true,
                "textToSpeechFilterMentionsOnlyAtStart": true,
                "textToSpeechBluetoothSpeakerOnly": true,
                "textToSpeechPauseBetweenMessages": 2.0,
                "ttsMonster": {"apiToken": "$fakeTtsMonsterToken"},
                "elevenLabs": {"apiKey": "$fakeElevenLabsKey"},
                "textToSpeechLanguageVoices": {
                  "en": {
                    "type": "ttsMonster",
                    "apple": {"voice": ""},
                    "ttsMonster": {"name": "Axel", "voiceId": "abc"},
                    "elevenLabs": {"name": "", "voiceId": ""}
                  },
                  "de": {
                    "type": "elevenLabs",
                    "apple": {"voice": ""},
                    "ttsMonster": {"name": "", "voiceId": ""},
                    "elevenLabs": {"name": "Hans", "voiceId": "el-99"}
                  }
                },
                "futureIosSpeechKey": "keep-me"
              }
            }
        """.trimIndent()
        store.import(iosJson)

        val onDisk = file.readText()
        assertFalse(fakeTtsMonsterToken in onDisk, "TTS.Monster token must stay in secret store")
        assertFalse(fakeElevenLabsKey in onDisk, "ElevenLabs key must stay in secret store")

        // Simulate app restart by opening a fresh SettingsStore on the same file + secret store.
        val reloaded = SettingsStore(file, secrets)
        val chat = reloaded.current.chat
        assertTrue(chat.textToSpeechEnabled)
        assertEquals("de", chat.textToSpeechDefaultLanguage)
        assertTrue(chat.textToSpeechDetectLanguagePerMessage)
        assertFalse(chat.textToSpeechSayUsername)
        assertTrue(chat.textToSpeechSayEmotes)
        assertEquals(0.55f, chat.textToSpeechRate)
        assertEquals(0.8f, chat.textToSpeechSayVolume)
        assertTrue(chat.textToSpeechSubscribersOnly)
        assertFalse(chat.textToSpeechSharedChat)
        assertTrue(chat.textToSpeechFilterMentionsOnlyAtStart)
        assertTrue(chat.textToSpeechBluetoothSpeakerOnly)
        assertEquals(2.0, chat.textToSpeechPauseBetweenMessages)
        assertEquals(fakeTtsMonsterToken, reloaded.resolve(chat.ttsMonster.apiToken))
        assertEquals(fakeElevenLabsKey, reloaded.resolve(chat.elevenLabs.apiKey))

        // Export without secrets blanks paid API keys while keeping voice selections and unknown keys.
        val exportedSafe = reloaded.exportJson(includeSecrets = false)
        assertFalse(fakeTtsMonsterToken in exportedSafe)
        assertFalse(fakeElevenLabsKey in exportedSafe)
        val safeChat = SwiftJson.parseToJsonElement(exportedSafe).jsonObject["chat"]!!.jsonObject
        assertEquals("keep-me", safeChat["futureIosSpeechKey"]!!.jsonPrimitive.content)
        val deVoice = safeChat["textToSpeechLanguageVoices"]!!.jsonObject["de"]!!.jsonObject
        assertEquals(
            "el-99",
            deVoice["elevenLabs"]!!.jsonObject["voiceId"]!!.jsonPrimitive.content,
        )

        // Export with secrets restores paid API tokens for iOS Moblin round trips.
        val exportedWithSecrets = reloaded.exportJson(includeSecrets = true)
        assertTrue(fakeTtsMonsterToken in exportedWithSecrets)
        assertTrue(fakeElevenLabsKey in exportedWithSecrets)
    }
}
