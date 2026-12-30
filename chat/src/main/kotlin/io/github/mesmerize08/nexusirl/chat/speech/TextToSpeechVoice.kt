// Port of Moblin/Various/TextToSpeechVoice.swift, saysByLanguage in ChatTextToSpeech.swift,
// and testMessageByLanguage/textToSpeechLanguages in VoicesView.swift / ChatTextToSpeechSettingsView.swift
// @6c649424f.
package io.github.mesmerize08.nexusirl.chat.speech

import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceType
import java.util.Locale

/** One on-device Android TTS voice exposed to the picker and resolver. */
data class DeviceSpeechVoice(
    /** Engine voice identifier (Android `Voice.name`). */
    val id: String,
    /** Full BCP-47 tag (e.g. `en-US`). */
    val languageTag: String,
    /** Two-letter (or primary) lowercase language code (e.g. `en`). */
    val languageCode: String,
    /** Human-readable name shown in the voice picker. */
    val displayName: String,
    val isNetworkRequired: Boolean = false,
)

/** One language offered by the installed voices (upstream `TextToSpeechLanguage`). */
data class TextToSpeechLanguage(val name: String, val code: String)

/** Voice chosen for an utterance: [voiceId] is null when falling back to the engine's locale default. */
data class ResolvedSpeechVoice(val voiceId: String?, val languageCode: String)

object TextToSpeechVoiceResolver {
    /** Upstream `saysByLanguage` (Moblin/Various/ChatTextToSpeech.swift @6c649424f). */
    val saysByLanguage: Map<String, String> = mapOf(
        "ar" to "يقول",
        "bg" to "казва",
        "ca" to "diu",
        "cs" to "říká",
        "da" to "siger",
        "de" to "sagt",
        "en" to "says",
        "el" to "λέει",
        "es" to "dice",
        "fi" to "sanoo",
        "fr" to "dit",
        "he" to "אומר",
        "hi" to "कहते हैं",
        "hr" to "kaže",
        "hu" to "mondja",
        "id" to "mengatakan",
        "it" to "dice",
        "ja" to "言う",
        "ko" to "라고",
        "ms" to "berkata",
        "nb" to "sier",
        "nl" to "zegt",
        "no" to "sier",
        "pl" to "mówi",
        "pt" to "diz",
        "ro" to "spune",
        "ru" to "говорит",
        "sk" to "hovorí",
        "sl" to "pravi",
        "sv" to "säger",
        "ta" to "என்கிறார்",
        "th" to "พูดว่า",
        "tr" to "diyor",
        "uk" to "каже",
        "vi" to "nói",
        "zh" to "说",
    )

    /** Upstream `testMessageByLanguage` (Moblin/View/Utils/VoicesView.swift @6c649424f). */
    val testMessageByLanguage: Map<String, String> = mapOf(
        "ar" to "هذا ما يتحدث عنه جمهورك! استمع بعناية!",
        "bg" to "Това говорят вашите зрители! Слушайте внимателно!",
        "ca" to "Això són els teus espectadors! Escolta atentament!",
        "cs" to "Tohle mluví vaši diváci! Poslouchejte pozorně!",
        "da" to "Det er dine seere, der taler! Lyt godt efter!",
        "de" to "Hier sprechen Ihre Zuschauer! Hören Sie gut zu!",
        "en" to "This is your chat speaking! Listen carefully!",
        "el" to "Αυτοί είναι οι θεατές σας που μιλάνε! Ακούστε προσεκτικά!",
        "es" to "¡Les habla la audiencia! ¡Escuchen atentamente!",
        "fi" to "Katsojasi puhuvat! Kuuntele tarkkaan!",
        "fr" to "Ce sont vos spectateurs qui parlent! Écoutez attentivement!",
        "he" to "אלו הצופים שלכם שמדברים! תקשיבו היטב!",
        "hi" to "ये आपके दर्शक बोल रहे हैं! ध्यान से सुनिए!",
        "hr" to "Ovo govore vaši gledatelji! Slušajte pažljivo!",
        "hu" to "Itt a nézőid beszélnek! Figyeljetek jól!",
        "id" to "Ini pemirsa Anda yang berbicara! Dengarkan baik-baik!",
        "it" to "Sono i tuoi spettatori a parlare! Ascolta attentamente!",
        "ja" to "視聴者の声です！よく聞いてください！",
        "ko" to "시청자 여러분의 이야기입니다! 잘 들어보세요!",
        "ms" to "Ini adalah penonton anda bercakap! Dengar baik-baik!",
        "nb" to "Dette er seerne dine som snakker! Lytt nøye!",
        "nl" to "Dit zijn je kijkers die praten! Luister goed!",
        "no" to "Dette er seerne dine som snakker! Lytt nøye!",
        "pl" to "To mówią Twoi widzowie! Słuchaj uważnie!",
        "pt" to "Quem fala aqui são os seus espectadores! Ouçam com atenção!",
        "ro" to "Aici vorbesc spectatorii tăi! Ascultați cu atenție!",
        "ru" to "Это говорят ваши зрители! Слушайте внимательно!",
        "sk" to "Toto hovoria vaši diváci! Počúvajte pozorne!",
        "sl" to "To govorijo vaši gledalci! Poslušajte pozorno!",
        "sv" to "Det här är dina tittare som pratar! Lyssna noga!",
        "ta" to "இது உங்கள் பார்வையாளர்கள் பேசுவது! கவனமாகக் கேளுங்கள்!",
        "th" to "นี่คือเสียงผู้ชมของคุณ! ฟังอย่างตั้งใจ!",
        "tr" to "İzleyicileriniz konuşuyor! Dikkatlice dinleyin!",
        "uk" to "Це говорять ваші глядачі! Слухайте уважно!",
        "vi" to "Đây là lời của khán giả! Hãy lắng nghe thật kỹ!",
        "zh" to "這是觀眾的發言！仔細聽！",
    )

    fun normalizeLanguageCode(language: String): String = language.trim().substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)

    fun says(language: String): String = saysByLanguage[normalizeLanguageCode(language)].orEmpty()

    fun testMessage(language: String): String =
        testMessageByLanguage[normalizeLanguageCode(language)] ?: testMessageByLanguage.getValue("en")

    fun localizeLanguage(languageCode: String, displayLocale: Locale = Locale.getDefault()): String {
        val code = normalizeLanguageCode(languageCode)
        val name = Locale.forLanguageTag(code).getDisplayLanguage(displayLocale)
        return name.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
            ?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(displayLocale) else it.toString() }
            ?: code
    }

    /** Upstream `textToSpeechLanguages`: distinct languages from installed on-device voices, sorted by name. */
    fun languages(availableVoices: List<DeviceSpeechVoice>, displayLocale: Locale = Locale.getDefault()): List<TextToSpeechLanguage> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<TextToSpeechLanguage>()
        for (voice in availableVoices) {
            val code = normalizeLanguageCode(voice.languageCode)
            if (code.isNotEmpty() && seen.add(code)) {
                result += TextToSpeechLanguage(localizeLanguage(code, displayLocale), code)
            }
        }
        return result.sortedBy { it.name.lowercase(displayLocale) }
    }

    /**
     * Upstream `TextToSpeechVoice.find(voices:language:)`, adapted for Android's on-device voices.
     * Paid external voices (`ttsMonster`, `elevenLabs`) and unknown iOS voice identifiers are kept
     * in settings for round trips, and fall back here to an installed offline voice for [language].
     * Network-required voices are only used when explicitly selected by the user.
     */
    fun find(voices: Map<String, SettingsVoice>, availableVoices: List<DeviceSpeechVoice>, language: String): ResolvedSpeechVoice? {
        val code = normalizeLanguageCode(language)
        if (code.isEmpty()) {
            return null
        }
        val configured = voices[code] ?: voices[language]
        if (configured != null && configured.type == SettingsVoiceType.APPLE) {
            val requestedId = configured.apple.voice
            if (requestedId.isNotEmpty()) {
                val matched = availableVoices.firstOrNull { it.id == requestedId }
                if (matched != null) {
                    return ResolvedSpeechVoice(matched.id, code)
                }
            }
        }
        val fallback = availableVoices
            .firstOrNull { normalizeLanguageCode(it.languageCode) == code && !it.isNetworkRequired }
        return fallback?.let { ResolvedSpeechVoice(it.id, code) }
    }

    /**
     * Turns an Android `Voice.name` (such as `en-us-x-sfg-local`, `en-us-x-iob-network`,
     * `en-US-language`, or `en-US-SMTf00`) into a distinct, readable label for the voice picker.
     */
    fun formatVoiceDisplayName(voiceName: String, locale: Locale, isNetworkRequired: Boolean): String {
        val country = locale.displayCountry.takeIf { it.isNotBlank() }
        val base = buildString {
            append(locale.displayLanguage.ifBlank { locale.language })
            if (country != null) {
                append(" (")
                append(country)
                append(")")
            }
        }
        val tag = locale.toLanguageTag().lowercase(Locale.ROOT)
        val lang = locale.language.lowercase(Locale.ROOT)
        var detail = voiceName.trim().substringBefore('#')
        val lower = detail.lowercase(Locale.ROOT)
        detail = when {
            lower.startsWith("$tag-") || lower.startsWith("${tag}_") -> detail.substring(tag.length + 1)
            lower.startsWith("${tag.replace('-', '_')}-") || lower.startsWith("${tag.replace('-', '_')}_") ->
                detail.substring(tag.length + 1)
            lower.startsWith("$lang-") || lower.startsWith("${lang}_") -> detail.substring(lang.length + 1)
            else -> detail
        }
        detail = detail
            .removeSuffix("-local")
            .removeSuffix("_local")
            .removeSuffix("-network")
            .removeSuffix("_network")
            .removeSuffix("-language")
            .removeSuffix("_language")
            .removePrefix("x-")
            .removePrefix("x_")
            .trim('-', '_', ' ')
        if (detail.equals("local", ignoreCase = true) ||
            detail.equals("network", ignoreCase = true) ||
            detail.equals("language", ignoreCase = true) ||
            detail.equals(tag, ignoreCase = true) ||
            detail.equals(lang, ignoreCase = true)
        ) {
            detail = ""
        }
        val label = if (detail.isNotEmpty()) "$base · $detail" else base
        return if (isNetworkRequired) "$label (network)" else label
    }
}
