// Port of the text-to-speech tests in MoblinTests/Moblin/Various/Settings/SettingsSuite.swift @6c649424f.
package io.github.mesmerize08.nexusirl.settings

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsTextToSpeechTest {
    @Test
    fun textToSpeechDefaultsMatchUpstream() {
        val chat = Database.fromJson("{}").chat
        assertFalse(chat.textToSpeechEnabled)
        assertNull(chat.textToSpeechDefaultLanguage)
        assertFalse(chat.textToSpeechDetectLanguagePerMessage)
        assertTrue(chat.textToSpeechSayUsername)
        assertFalse(chat.textToSpeechSayEmotes)
        assertEquals(0.4f, chat.textToSpeechRate)
        assertEquals(0.6f, chat.textToSpeechSayVolume)
        assertTrue(chat.textToSpeechLanguageVoices.isEmpty())
        assertFalse(chat.textToSpeechSubscribersOnly)
        assertTrue(chat.textToSpeechSharedChat)
        assertTrue(chat.textToSpeechFilter)
        assertTrue(chat.textToSpeechFilterMentions)
        assertFalse(chat.textToSpeechFilterMentionsOnlyAtStart)
        assertFalse(chat.textToSpeechBluetoothSpeakerOnly)
        assertEquals(1.0, chat.textToSpeechPauseBetweenMessages)
        assertEquals("", chat.ttsMonster.apiToken)
        assertEquals("", chat.elevenLabs.apiKey)
    }

    @Test
    fun textToSpeechVoicesWithoutElevenLabsDecode() {
        val json = """
            {"chat":{"textToSpeechLanguageVoices":{"en":{"type":"ttsMonster","apple":{"voice":""},
            "ttsMonster":{"name":"Axel","voiceId":"abc"}}}}}
        """.trimIndent()
        val chat = Database.fromJson(json).chat
        val voice = assertNotNull(chat.textToSpeechLanguageVoices["en"])
        assertEquals(SettingsVoiceType.TTS_MONSTER, voice.type)
        assertEquals("Axel", voice.ttsMonster.name)
        assertEquals("abc", voice.ttsMonster.voiceId)
        assertEquals("", voice.elevenLabs.voiceId)
    }

    @Test
    fun textToSpeechElevenLabsVoiceRoundTrips() {
        val voice = SettingsVoice(
            type = SettingsVoiceType.ELEVEN_LABS,
            elevenLabs = SettingsVoiceElevenLabs(name = "Rachel", voiceId = "21m00Tcm4TlvDq8ikWAM"),
        )
        val database = Database(
            chat = SettingsChat(
                elevenLabs = SettingsElevenLabs(apiKey = "key"),
                textToSpeechLanguageVoices = mapOf("en" to voice),
            ),
        )
        val decoded = Database.fromJson(database.toJson()).chat
        assertEquals("key", decoded.elevenLabs.apiKey)
        val decodedVoice = assertNotNull(decoded.textToSpeechLanguageVoices["en"])
        assertEquals(SettingsVoiceType.ELEVEN_LABS, decodedVoice.type)
        assertEquals("Rachel", decodedVoice.elevenLabs.name)
        assertEquals("21m00Tcm4TlvDq8ikWAM", decodedVoice.elevenLabs.voiceId)
    }

    @Test
    fun textToSpeechSayEmotesIsPersisted() {
        val database = Database(chat = SettingsChat(textToSpeechSayEmotes = true))
        val decoded = Database.fromJson(database.toJson()).chat
        assertTrue(decoded.textToSpeechSayEmotes)
    }

    @Test
    fun legacyLanguageVoiceStringMapDecodesAsAppleVoice() {
        val json = """{"chat":{"textToSpeechLanguageVoices":{"en":"com.apple.voice.compact.en-US.Samantha"}}}"""
        val voice = assertNotNull(Database.fromJson(json).chat.textToSpeechLanguageVoices["en"])
        assertEquals(SettingsVoiceType.APPLE, voice.type)
        assertEquals("com.apple.voice.compact.en-US.Samantha", voice.apple.voice)
    }

    @Test
    fun unknownVoiceTypeFallsBackToApple() {
        val json = """{"chat":{"textToSpeechLanguageVoices":{"de":{"type":"futureService","apple":{"voice":"anna"}}}}}"""
        val voice = assertNotNull(Database.fromJson(json).chat.textToSpeechLanguageVoices["de"])
        assertEquals(SettingsVoiceType.APPLE, voice.type)
        assertEquals("anna", voice.apple.voice)
    }

    @Test
    fun iosSettingsWithPaidVoiceServicesRoundTripIntact() {
        val ios = """
            {
              "chat": {
                "textToSpeechEnabled": true,
                "textToSpeechDefaultLanguage": "sv",
                "textToSpeechDetectLanguagePerMessage": true,
                "textToSpeechSayUsername": false,
                "textToSpeechSayEmotes": true,
                "textToSpeechRate": 0.52,
                "textToSpeechSayVolume": 0.85,
                "textToSpeechSubscribersOnly": true,
                "textToSpeechSharedChat": false,
                "textToSpeechFilter": false,
                "textToSpeechFilterMentions": true,
                "textToSpeechFilterMentionsOnlyAtStart": true,
                "textToSpeechBluetoothSpeakerOnly": true,
                "textToSpeechPauseBetweenMessages": 2.5,
                "ttsMonster": {"apiToken": "tok-123", "extraKey": 1},
                "elevenLabs": {"apiKey": "el-456", "model": "v2"},
                "textToSpeechLanguageVoices": {
                  "en": {
                    "type": "ttsMonster",
                    "apple": {"voice": ""},
                    "ttsMonster": {"name": "Axel", "voiceId": "abc"},
                    "elevenLabs": {"name": "", "voiceId": ""}
                  },
                  "sv": {
                    "type": "elevenLabs",
                    "apple": {"voice": "sv-voice"},
                    "ttsMonster": {"name": "", "voiceId": ""},
                    "elevenLabs": {"name": "Astrid", "voiceId": "el-id"}
                  }
                },
                "iosOnlyFutureFlag": true
              }
            }
        """.trimIndent()
        val decoded = Database.fromJson(ios)
        val chat = decoded.chat
        assertTrue(chat.textToSpeechEnabled)
        assertEquals("sv", chat.textToSpeechDefaultLanguage)
        assertTrue(chat.textToSpeechDetectLanguagePerMessage)
        assertFalse(chat.textToSpeechSayUsername)
        assertTrue(chat.textToSpeechSayEmotes)
        assertEquals(0.52f, chat.textToSpeechRate)
        assertEquals(0.85f, chat.textToSpeechSayVolume)
        assertTrue(chat.textToSpeechSubscribersOnly)
        assertFalse(chat.textToSpeechSharedChat)
        assertFalse(chat.textToSpeechFilter)
        assertTrue(chat.textToSpeechFilterMentions)
        assertTrue(chat.textToSpeechFilterMentionsOnlyAtStart)
        assertTrue(chat.textToSpeechBluetoothSpeakerOnly)
        assertEquals(2.5, chat.textToSpeechPauseBetweenMessages)
        assertEquals("tok-123", chat.ttsMonster.apiToken)
        assertEquals("el-456", chat.elevenLabs.apiKey)

        val reencoded = SwiftJson.parseToJsonElement(decoded.toJson()).jsonObject["chat"]!!.jsonObject
        assertEquals("true", reencoded["iosOnlyFutureFlag"].toString())
        assertEquals("1", reencoded["ttsMonster"]!!.jsonObject["extraKey"].toString())
        assertEquals("v2", reencoded["elevenLabs"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        assertEquals(
            "ttsMonster",
            reencoded["textToSpeechLanguageVoices"]!!.jsonObject["en"]!!.jsonObject["type"]!!.jsonPrimitive.content,
        )
        val svVoice = reencoded["textToSpeechLanguageVoices"]!!.jsonObject["sv"]!!.jsonObject
        assertEquals(
            "el-id",
            svVoice["elevenLabs"]!!.jsonObject["voiceId"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun paidTtsCredentialsAreRecognizedAsSecrets() {
        assertEquals(CredentialKind.WHOLE, SettingsCredentials.kind(listOf("chat", "ttsMonster"), "apiToken"))
        assertEquals(CredentialKind.WHOLE, SettingsCredentials.kind(listOf("chat", "elevenLabs"), "apiKey"))
    }

    @Test
    fun chatFiltersRoundTripWithUpstreamKeysDefaultsAndUnknownFields() {
        val ios = """
            {
              "chat": {
                "usernamesToIgnore": [
                  {
                    "id": "11111111-2222-3333-4444-555555555555",
                    "value": "Nightbot",
                    "messageWords": ["!song", "req"],
                    "showOnScreen": true,
                    "textToSpeech": false,
                    "futureFilterFlag": 42
                  },
                  {
                    "enabled": false,
                    "value": "VIP",
                    "textToSpeech": true
                  }
                ]
              }
            }
        """.trimIndent()
        val decoded = Database.fromJson(ios)
        assertEquals(2, decoded.chat.filters.size)
        val first = decoded.chat.filters[0]
        assertTrue(first.enabled, "Upstream decoder defaults missing enabled to true")
        assertEquals("Nightbot", first.user)
        assertEquals(listOf("!song", "req"), first.messageStartWords)
        assertTrue(first.showInChat)
        assertFalse(first.textToSpeech)
        assertFalse(decoded.chat.filters[1].enabled)

        val reencoded = SwiftJson.parseToJsonElement(decoded.toJson()).jsonObject["chat"]!!.jsonObject
        val filtersJson = reencoded["usernamesToIgnore"]!!
        assertTrue(filtersJson.toString().contains("\"futureFilterFlag\":42"))
        assertTrue(filtersJson.toString().contains("\"value\":\"Nightbot\""))
        assertTrue(filtersJson.toString().contains("\"messageWords\":[\"!song\",\"req\"]"))
        assertTrue(filtersJson.toString().contains("\"showOnScreen\":true"))
        assertTrue(filtersJson.toString().contains("\"textToSpeech\":false"))
    }
}
