// Port of Moblin/View/Settings/Chat/ChatTextToSpeechSettingsView.swift and
// Moblin/View/Utils/VoicesView.swift @6c649424f (Android on-device voices; paid outside services
// are omitted from the UI while their settings stay preserved for iOS round trips).
package io.github.mesmerize08.nexusirl.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.chat.ChatSpeechController
import io.github.mesmerize08.nexusirl.chat.SpeechEngineStatus
import io.github.mesmerize08.nexusirl.chat.speech.DeviceSpeechVoice
import io.github.mesmerize08.nexusirl.chat.speech.SpeechPolicy
import io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechVoiceResolver
import io.github.mesmerize08.nexusirl.settings.QuickButtonType
import io.github.mesmerize08.nexusirl.settings.SettingsChat
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.SettingsVoice
import io.github.mesmerize08.nexusirl.settings.SettingsVoiceType
import io.github.mesmerize08.nexusirl.stream.StreamController
import java.util.Locale
import kotlin.math.roundToInt

/** Settings for reading chat aloud through Android's Text-to-Speech engine. */
@Composable
fun ChatTextToSpeechScreen(store: SettingsStore, onBack: () -> Unit) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        ChatSpeechController.openSettingsScreen(context)
        onDispose { ChatSpeechController.closeSettingsScreen() }
    }
    val database by store.database.collectAsState()
    val chat = database.chat
    val speechState by ChatSpeechController.state.collectAsState()
    val engineStatus by ChatSpeechController.engineStatus.collectAsState()
    val availableVoices by ChatSpeechController.availableVoices.collectAsState()
    val languageDetectionAvailable by ChatSpeechController.languageDetectionAvailable.collectAsState()
    val pausedButton = database.quickButtons.firstOrNull { it.type == QuickButtonType.PAUSE_TTS }?.isOn == true

    var showingVoices by remember { mutableStateOf(false) }
    var selectedLanguage by remember { mutableStateOf<String?>(null) }

    fun update(transform: (SettingsChat) -> SettingsChat) = store.update { it.copy(chat = transform(it.chat)) }

    BackHandler(enabled = showingVoices || selectedLanguage != null) {
        if (selectedLanguage != null) {
            selectedLanguage = null
        } else {
            showingVoices = false
        }
    }

    val activeLanguage = selectedLanguage
    if (activeLanguage != null) {
        LanguageVoicesScreen(
            languageCode = activeLanguage,
            availableVoices = availableVoices.filter { it.languageCode == activeLanguage },
            selectedVoice = chat.textToSpeechLanguageVoices[activeLanguage],
            rate = chat.textToSpeechRate,
            volume = chat.textToSpeechSayVolume,
            onSelect = { voiceId ->
                update { current ->
                    val updated = current.textToSpeechLanguageVoices.toMutableMap()
                    if (voiceId == null) {
                        updated.remove(activeLanguage)
                    } else {
                        val existing = updated[activeLanguage] ?: SettingsVoice()
                        updated[activeLanguage] = existing.copy(
                            type = SettingsVoiceType.APPLE,
                            apple = existing.apple.copy(voice = voiceId),
                        )
                    }
                    current.copy(textToSpeechLanguageVoices = updated)
                }
            },
            onBack = { selectedLanguage = null },
        )
        return
    }

    if (showingVoices) {
        VoicesListScreen(
            availableVoices = availableVoices,
            configuredVoices = chat.textToSpeechLanguageVoices,
            engineStatus = engineStatus,
            onOpenLanguage = { selectedLanguage = it },
            onBack = { showingVoices = false },
        )
        return
    }

    val languages = remember(availableVoices, chat.textToSpeechDefaultLanguage) {
        val list = TextToSpeechVoiceResolver.languages(availableVoices).toMutableList()
        val configured = chat.textToSpeechDefaultLanguage?.takeIf { it.isNotBlank() }
        if (configured != null && list.none { it.code == configured }) {
            list.add(
                0,
                io.github.mesmerize08.nexusirl.chat.speech.TextToSpeechLanguage(
                    TextToSpeechVoiceResolver.localizeLanguage(configured),
                    configured,
                ),
            )
        }
        list
    }

    Page(title = stringResource(R.string.text_to_speech), onBack = onBack) {
        SwitchRow(stringResource(R.string.enabled), chat.textToSpeechEnabled) { on ->
            update { it.copy(textToSpeechEnabled = on) }
            if (!on) {
                ChatSpeechController.clearQueue()
            }
        }

        if (engineStatus == SpeechEngineStatus.NO_VOICES || engineStatus == SpeechEngineStatus.UNAVAILABLE) {
            NoVoicesBanner(engineStatus)
        }

        if (chat.textToSpeechEnabled || speechState.isSpeaking || speechState.queuedCount > 0) {
            SpeechQueueControls(
                paused = pausedButton || speechState.paused,
                isSpeaking = speechState.isSpeaking,
                queuedCount = speechState.queuedCount,
                onTogglePause = { StreamController.setQuickButton(context, QuickButtonType.PAUSE_TTS, !pausedButton) },
                onSkip = ChatSpeechController::skipCurrentMessage,
                onClear = ChatSpeechController::clearQueue,
            )
        }

        Text(stringResource(R.string.tts_voice_section), style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.tts_voices), modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { showingVoices = true }) {
                Text(stringResource(R.string.tts_choose_voices))
            }
        }
        SliderRow(
            label = stringResource(R.string.tts_volume),
            value = chat.textToSpeechSayVolume,
            range = 0.3f..1.0f,
            valueText = "${(chat.textToSpeechSayVolume * 100).roundToInt()} %",
        ) { value ->
            val stepped = (value * 100f).roundToInt() / 100f
            update { it.copy(textToSpeechSayVolume = stepped.coerceIn(0.3f, 1.0f)) }
        }
        SliderRow(
            label = stringResource(R.string.tts_rate),
            value = chat.textToSpeechRate,
            range = 0.3f..0.6f,
            valueText = "%.2fx".format(Locale.US, SpeechPolicy.moblinRateToAndroidSpeechRate(chat.textToSpeechRate)),
        ) { value ->
            val stepped = (value * 100f).roundToInt() / 100f
            update { it.copy(textToSpeechRate = stepped.coerceIn(0.3f, 0.6f)) }
        }

        SliderRow(
            label = stringResource(R.string.tts_pause_between_messages),
            value = chat.textToSpeechPauseBetweenMessages.toFloat(),
            range = 0.5f..15.0f,
            valueText = "%.1f s".format(Locale.US, chat.textToSpeechPauseBetweenMessages),
        ) { value ->
            val stepped = (value * 2f).roundToInt() / 2.0
            update { it.copy(textToSpeechPauseBetweenMessages = stepped.coerceIn(0.5, 15.0)) }
        }

        val appLanguageLabel = stringResource(R.string.tts_app_language)
        val languageOptions: List<String?> = listOf(null) + languages.map { it.code }
        ChoiceField(
            label = stringResource(R.string.tts_default_language),
            value = chat.textToSpeechDefaultLanguage,
            options = languageOptions,
            display = { code ->
                if (code == null) {
                    appLanguageLabel
                } else {
                    languages.firstOrNull { it.code == code }?.name ?: TextToSpeechVoiceResolver.localizeLanguage(code)
                }
            },
            onChange = { code -> update { it.copy(textToSpeechDefaultLanguage = code) } },
        )

        SwitchRow(stringResource(R.string.tts_detect_language), chat.textToSpeechDetectLanguagePerMessage) { on ->
            update { it.copy(textToSpeechDetectLanguagePerMessage = on) }
        }
        if (languageDetectionAvailable == false) {
            Text(stringResource(R.string.tts_detect_language_unavailable), style = MaterialTheme.typography.bodySmall)
        }

        SwitchRow(stringResource(R.string.tts_say_username), chat.textToSpeechSayUsername) { on ->
            update { it.copy(textToSpeechSayUsername = on) }
        }
        SwitchRow(stringResource(R.string.tts_say_emotes), chat.textToSpeechSayEmotes) { on ->
            update { it.copy(textToSpeechSayEmotes = on) }
        }
        SwitchRow(stringResource(R.string.tts_subscribers_only), chat.textToSpeechSubscribersOnly) { on ->
            update { it.copy(textToSpeechSubscribersOnly = on) }
        }
        Text(stringResource(R.string.tts_subscribers_only_help), style = MaterialTheme.typography.bodySmall)

        SwitchRow(stringResource(R.string.tts_shared_chat), chat.textToSpeechSharedChat) { on ->
            update { it.copy(textToSpeechSharedChat = on) }
        }
        Text(stringResource(R.string.tts_shared_chat_help), style = MaterialTheme.typography.bodySmall)

        SwitchRow(stringResource(R.string.tts_filter), chat.textToSpeechFilter) { on ->
            update { it.copy(textToSpeechFilter = on) }
        }
        Text(stringResource(R.string.tts_filter_help), style = MaterialTheme.typography.bodySmall)

        SwitchRow(stringResource(R.string.tts_filter_mentions), chat.textToSpeechFilterMentions) { on ->
            update { it.copy(textToSpeechFilterMentions = on) }
        }
        if (chat.textToSpeechFilterMentions) {
            SwitchRow(stringResource(R.string.tts_filter_mentions_start_only), chat.textToSpeechFilterMentionsOnlyAtStart) { on ->
                update { it.copy(textToSpeechFilterMentionsOnlyAtStart = on) }
            }
        }
        Text(stringResource(R.string.tts_filter_mentions_help), style = MaterialTheme.typography.bodySmall)

        SwitchRow(stringResource(R.string.tts_bluetooth_speaker_only), chat.textToSpeechBluetoothSpeakerOnly) { on ->
            update { it.copy(textToSpeechBluetoothSpeakerOnly = on) }
        }
        Text(stringResource(R.string.tts_bluetooth_speaker_only_help), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.tts_audio_isolation_help), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NoVoicesBanner(status: SpeechEngineStatus) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            stringResource(
                if (status == SpeechEngineStatus.NO_VOICES) R.string.tts_no_voices_help else R.string.tts_engine_unavailable_help,
            ),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = {
            runCatching {
                context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }) {
            Text(stringResource(R.string.tts_open_system_settings))
        }
    }
}

@Composable
internal fun SpeechQueueControls(
    paused: Boolean,
    isSpeaking: Boolean,
    queuedCount: Int,
    onTogglePause: () -> Unit,
    onSkip: () -> Unit,
    onClear: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        val statusText = when {
            paused -> stringResource(R.string.tts_status_paused, queuedCount)
            isSpeaking -> stringResource(R.string.tts_status_speaking, queuedCount)
            queuedCount > 0 -> stringResource(R.string.tts_status_queued, queuedCount)
            else -> stringResource(R.string.tts_status_ready)
        }
        Text(statusText, style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = onTogglePause) {
                Text(stringResource(if (paused) R.string.tts_resume else R.string.tts_pause))
            }
            OutlinedButton(onClick = onSkip, enabled = isSpeaking) {
                Text(stringResource(R.string.tts_skip))
            }
            OutlinedButton(onClick = onClear, enabled = isSpeaking || queuedCount > 0) {
                Text(stringResource(R.string.tts_clear))
            }
        }
    }
}

@Composable
private fun VoicesListScreen(
    availableVoices: List<DeviceSpeechVoice>,
    configuredVoices: Map<String, SettingsVoice>,
    engineStatus: SpeechEngineStatus,
    onOpenLanguage: (String) -> Unit,
    onBack: () -> Unit,
) {
    val languages = remember(availableVoices) { TextToSpeechVoiceResolver.languages(availableVoices) }
    Page(title = stringResource(R.string.tts_voices), onBack = onBack) {
        if (languages.isEmpty()) {
            NoVoicesBanner(
                if (engineStatus == SpeechEngineStatus.UNAVAILABLE) SpeechEngineStatus.UNAVAILABLE else SpeechEngineStatus.NO_VOICES,
            )
            return@Page
        }
        for (language in languages) {
            val selected = configuredVoices[language.code]
            val summary = when {
                selected == null -> stringResource(R.string.tts_system_default)
                selected.type == SettingsVoiceType.APPLE && selected.apple.voice.isNotEmpty() ->
                    availableVoices.firstOrNull { it.id == selected.apple.voice }?.displayName
                        ?: stringResource(R.string.tts_system_default)
                else -> stringResource(R.string.tts_system_default)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onOpenLanguage(language.code) },
            ) {
                Text(language.name, modifier = Modifier.weight(1f))
                Text(summary, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun LanguageVoicesScreen(
    languageCode: String,
    availableVoices: List<DeviceSpeechVoice>,
    selectedVoice: SettingsVoice?,
    rate: Float,
    volume: Float,
    onSelect: (String?) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val selectedId = if (selectedVoice?.type == SettingsVoiceType.APPLE) {
        selectedVoice.apple.voice.takeIf { id -> id.isNotEmpty() && availableVoices.any { it.id == id } }
    } else {
        null
    }
    Page(title = TextToSpeechVoiceResolver.localizeLanguage(languageCode), onBack = onBack) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().clickable { onSelect(null) },
        ) {
            RadioButton(selected = selectedId == null, onClick = { onSelect(null) })
            Text(stringResource(R.string.tts_system_default), modifier = Modifier.weight(1f))
            TextButton(onClick = { ChatSpeechController.previewVoice(context, languageCode, null, rate, volume) }) {
                Text(stringResource(R.string.tts_test))
            }
        }
        for (voice in availableVoices) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { onSelect(voice.id) },
            ) {
                RadioButton(selected = selectedId == voice.id, onClick = { onSelect(voice.id) })
                Text(voice.displayName, modifier = Modifier.weight(1f))
                TextButton(onClick = { ChatSpeechController.previewVoice(context, languageCode, voice.id, rate, volume) }) {
                    Text(stringResource(R.string.tts_test))
                }
            }
        }
    }
}
