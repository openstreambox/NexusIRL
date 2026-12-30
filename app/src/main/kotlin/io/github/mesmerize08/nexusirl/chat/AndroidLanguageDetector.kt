package io.github.mesmerize08.nexusirl.chat

import android.content.Context
import android.view.textclassifier.TextClassificationManager
import android.view.textclassifier.TextLanguage
import io.github.mesmerize08.nexusirl.chat.speech.LanguageDetection
import io.github.mesmerize08.nexusirl.chat.speech.LanguageDetector
import io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechVoiceResolver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Per-message language detection using Android 10+'s built-in [TextClassificationManager]
 * (no Google Play Services). On minimal AOSP images without a TextClassifier model, `detectLanguage`
 * returns zero hypotheses; [available] reflects that so the settings screen can inform the user.
 *
 * Call [detect] off the main thread.
 */
class AndroidLanguageDetector(context: Context) : LanguageDetector {
    private val appContext = context.applicationContext
    private val mutableAvailable = MutableStateFlow<Boolean?>(null)

    /** Whether this device's TextClassifier can identify languages; null until first probed. */
    val available: StateFlow<Boolean?> = mutableAvailable

    @Volatile
    private var probed = false

    fun probe() {
        if (probed) {
            return
        }
        probed = true
        val sample = detectInternal("This is a normal chat message in English.")
        mutableAvailable.value = sample != null
    }

    override fun detect(text: String): LanguageDetection? {
        if (!probed) {
            probe()
        }
        if (mutableAvailable.value == false) {
            return null
        }
        return detectInternal(text)
    }

    private fun detectInternal(text: String): LanguageDetection? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return null
        }
        return try {
            val manager = appContext.getSystemService(TextClassificationManager::class.java) ?: return null
            val result = manager.textClassifier.detectLanguage(TextLanguage.Request.Builder(trimmed).build())
            if (result.localeHypothesisCount <= 0) {
                return null
            }
            val locale = result.getLocale(0)
            val code = TextToSpeechVoiceResolver.normalizeLanguageCode(locale.language)
            if (code.isEmpty()) {
                return null
            }
            LanguageDetection(code, result.getConfidenceScore(locale))
        } catch (e: Exception) {
            null
        }
    }
}
