// Port of the confirmation flow in Moblin/Various/Model/ModelSettingsUrl.swift @97e26d2, with the
// untrusted-input guardrails of docs/PORT_PLAN.md §9.7 (threat T7).
package io.github.mesmerize08.nexusirl.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.mesmerize08.nexusirl.R
import io.github.mesmerize08.nexusirl.settings.Database
import io.github.mesmerize08.nexusirl.settings.MoblinSettingsUrl
import io.github.mesmerize08.nexusirl.settings.RemoteControlLinkImport
import io.github.mesmerize08.nexusirl.settings.RemoteControlLinkProblem
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.StreamUrlSecrets
import io.github.mesmerize08.nexusirl.settings.WebSocketUrlProblem
import io.github.mesmerize08.nexusirl.settings.webSocketUrlProblem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Why a link's `remoteControl` section will not be imported by the app. */
enum class LinkRemoteControlSkipReason {
    MALFORMED,
    INCOMPLETE,
    INVALID_URL,
    NOT_LOCAL_CLEARTEXT,
    ASSISTANT_ONLY,
}

/**
 * App-level view of a `moblin://` link's remote control section. Never carries the password, so
 * the confirmation dialog cannot display or log it.
 */
sealed interface LinkRemoteControlAction {
    data object Absent : LinkRemoteControlAction

    data class Apply(
        val enabled: Boolean,
        /** `scheme://host[:port]` only (never path, query, user info or password). */
        val displayHost: String,
        val replacesExisting: Boolean,
        val existingDisplayHost: String?,
        val affectsAssistantPassword: Boolean,
    ) : LinkRemoteControlAction

    data class Skipped(val reason: LinkRemoteControlSkipReason) : LinkRemoteControlAction
}

/** A parsed `moblin://` link waiting for confirmation, identified by a unique [id]. */
data class PendingSettingsLink(val id: Long, val link: MoblinSettingsUrl)

/** Result of submitting an incoming `moblin://` intent to [SettingsLinkSession]. */
sealed interface LinkOfferResult {
    data class Accepted(val pending: PendingSettingsLink) : LinkOfferResult

    data object RefusedActive : LinkOfferResult

    data object RefusedBusy : LinkOfferResult

    data class Invalid(val message: String) : LinkOfferResult
}

/** Result of confirming a pending `moblin://` link import. */
enum class LinkConfirmResult { APPLIED, REFUSED_ACTIVE, STALE }

/**
 * Manages one pending `moblin://` confirmation at a time:
 * - Refuses links immediately at receipt while live or recording.
 * - Refuses a second link while confirmation is already open, so an incoming intent can never
 *   swap dialog contents or inherit the previous scroll/consent state.
 * - Invalidates any pending confirmation if streaming or recording starts before the user taps.
 * - Verifies the request [PendingSettingsLink.id] and live/recording state again on confirm.
 */
class SettingsLinkSession {
    private var nextId = 0L
    private val mutablePending = MutableStateFlow<PendingSettingsLink?>(null)
    val pending: StateFlow<PendingSettingsLink?> = mutablePending

    @Synchronized
    fun offer(rawLink: String, live: Boolean, recording: Boolean): LinkOfferResult {
        if (live || recording) {
            return LinkOfferResult.RefusedActive
        }
        if (mutablePending.value != null) {
            return LinkOfferResult.RefusedBusy
        }
        val parsed = try {
            MoblinSettingsUrl.parse(rawLink)
        } catch (e: MoblinSettingsUrl.InvalidSettingsUrlException) {
            return LinkOfferResult.Invalid(e.message ?: "Malformed settings")
        }
        nextId += 1
        val request = PendingSettingsLink(id = nextId, link = parsed)
        mutablePending.value = request
        return LinkOfferResult.Accepted(request)
    }

    /** Clears any open confirmation when streaming or recording starts. Returns true if one was cancelled. */
    @Synchronized
    fun cancelIfActive(live: Boolean, recording: Boolean): Boolean {
        if ((!live && !recording) || mutablePending.value == null) {
            return false
        }
        mutablePending.value = null
        return true
    }

    @Synchronized
    fun dismiss(requestId: Long) {
        if (mutablePending.value?.id == requestId) {
            mutablePending.value = null
        }
    }

    @Synchronized
    fun confirm(
        requestId: Long,
        store: SettingsStore,
        replaceCollisions: Boolean,
        allowRemoteControl: Boolean,
        live: Boolean,
        recording: Boolean,
    ): LinkConfirmResult {
        val current = mutablePending.value
        if (current == null || current.id != requestId) {
            return LinkConfirmResult.STALE
        }
        mutablePending.value = null
        if (live || recording) {
            return LinkConfirmResult.REFUSED_ACTIVE
        }
        applySettingsLink(
            link = current.link,
            store = store,
            replaceCollisions = replaceCollisions,
            allowRemoteControl = allowRemoteControl,
            live = false,
            recording = false,
        )
        return LinkConfirmResult.APPLIED
    }
}

/**
 * Combines [MoblinSettingsUrl.remoteControlImport] with [webSocketUrlProblem] so plain `ws://` to
 * a host outside the local network or Tailscale (which CleartextPolicy refuses at connect time) is
 * named and not taken over.
 */
fun evaluateLinkRemoteControl(link: MoblinSettingsUrl, database: Database): LinkRemoteControlAction =
    when (val rc = link.remoteControlImport) {
        RemoteControlLinkImport.Absent -> LinkRemoteControlAction.Absent
        is RemoteControlLinkImport.Rejected -> LinkRemoteControlAction.Skipped(
            when (rc.problem) {
                RemoteControlLinkProblem.MALFORMED -> LinkRemoteControlSkipReason.MALFORMED
                RemoteControlLinkProblem.INCOMPLETE -> LinkRemoteControlSkipReason.INCOMPLETE
                RemoteControlLinkProblem.INVALID_URL -> LinkRemoteControlSkipReason.INVALID_URL
                RemoteControlLinkProblem.ASSISTANT_ONLY -> LinkRemoteControlSkipReason.ASSISTANT_ONLY
            },
        )
        is RemoteControlLinkImport.Valid -> {
            when (webSocketUrlProblem(rc.streamer.url)) {
                WebSocketUrlProblem.INVALID -> LinkRemoteControlAction.Skipped(LinkRemoteControlSkipReason.INVALID_URL)
                WebSocketUrlProblem.NOT_LOCAL_CLEARTEXT ->
                    LinkRemoteControlAction.Skipped(LinkRemoteControlSkipReason.NOT_LOCAL_CLEARTEXT)
                null -> {
                    val existing = database.remoteControl.streamer
                    val existingHost = existing.url.takeIf { it.isNotBlank() }?.let(StreamUrlSecrets::display)
                    LinkRemoteControlAction.Apply(
                        enabled = rc.streamer.enabled,
                        displayHost = StreamUrlSecrets.display(rc.streamer.url),
                        replacesExisting = existing.enabled || existingHost != null,
                        existingDisplayHost = existingHost,
                        affectsAssistantPassword = database.remoteControl.assistant.enabled,
                    )
                }
            }
        }
    }

/**
 * Applies [link] to [store] unless the phone is currently live or recording (upstream
 * `handleSettingsUrls`). Remote control is only applied when [allowRemoteControl] is explicitly
 * true and [evaluateLinkRemoteControl] still allows it against current settings.
 */
fun applySettingsLink(
    link: MoblinSettingsUrl,
    store: SettingsStore,
    replaceCollisions: Boolean,
    allowRemoteControl: Boolean = false,
    live: Boolean,
    recording: Boolean = false,
): Boolean {
    if (live || recording) {
        return false
    }
    store.update { current ->
        val applyRemote = allowRemoteControl && evaluateLinkRemoteControl(link, current) is LinkRemoteControlAction.Apply
        link.apply(current, replaceCollisions = replaceCollisions, applyRemoteControl = applyRemote)
    }
    return true
}

/**
 * Shows exactly what a `moblin://` link will change before anything is saved. Stream keys and
 * remote-control passwords are never displayed (host only). Remote control requires its own
 * initially unchecked consent checkbox at the top of the dialog, so choosing a stream import
 * button can never silently grant or replace remote control.
 */
@Composable
fun SettingsLinkDialog(
    pending: PendingSettingsLink,
    database: Database,
    onApply: (replaceCollisions: Boolean, allowRemoteControl: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val link = pending.link
    val collisions = link.collidingStreamNames(database)
    val streams = link.streams.orEmpty()
    val containsKeys = streams.any { StreamUrlSecrets.split(it.url).second.isNotEmpty() }
    val rcAction = evaluateLinkRemoteControl(link, database)
    var allowRemoteControl by remember(pending.id) { mutableStateOf(false) }
    val hasAnythingInLink = streams.isNotEmpty() || rcAction is LinkRemoteControlAction.Apply
    val canConfirm = streams.isNotEmpty() || (rcAction is LinkRemoteControlAction.Apply && allowRemoteControl)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.link_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            ) {
                when (rcAction) {
                    is LinkRemoteControlAction.Apply -> {
                        if (rcAction.enabled) {
                            Text(
                                stringResource(R.string.link_remote_control_enable, rcAction.displayHost),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        } else {
                            Text(stringResource(R.string.link_remote_control_disable, rcAction.displayHost))
                        }
                        if (rcAction.replacesExisting) {
                            Text(
                                if (rcAction.existingDisplayHost != null) {
                                    stringResource(R.string.link_remote_control_replaces, rcAction.existingDisplayHost)
                                } else {
                                    stringResource(R.string.link_remote_control_replaces_existing)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (rcAction.affectsAssistantPassword) {
                            Text(
                                stringResource(R.string.link_remote_control_affects_assistant),
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            stringResource(R.string.link_remote_control_password_encrypted),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        val consentLabel = if (rcAction.enabled) {
                            stringResource(R.string.link_remote_control_consent_enable, rcAction.displayHost)
                        } else {
                            stringResource(R.string.link_remote_control_consent_disable)
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Checkbox) { allowRemoteControl = !allowRemoteControl },
                        ) {
                            Checkbox(
                                checked = allowRemoteControl,
                                onCheckedChange = null,
                            )
                            Text(consentLabel, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    is LinkRemoteControlAction.Skipped -> {
                        val reasonRes = when (rcAction.reason) {
                            LinkRemoteControlSkipReason.MALFORMED -> R.string.link_remote_control_skipped_malformed
                            LinkRemoteControlSkipReason.INCOMPLETE -> R.string.link_remote_control_skipped_incomplete
                            LinkRemoteControlSkipReason.INVALID_URL -> R.string.link_remote_control_skipped_invalid_url
                            LinkRemoteControlSkipReason.NOT_LOCAL_CLEARTEXT -> R.string.link_remote_control_skipped_unencrypted
                            LinkRemoteControlSkipReason.ASSISTANT_ONLY -> null
                        }
                        if (reasonRes != null) {
                            Text(stringResource(reasonRes), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    LinkRemoteControlAction.Absent -> Unit
                }
                if (!hasAnythingInLink) {
                    Text(stringResource(R.string.link_nothing_to_import))
                }
                for (stream in streams) {
                    val action = if (stream.name in collisions) R.string.link_stream_exists else R.string.link_stream_new
                    Text("• ${stream.name}: ${StreamUrlSecrets.display(stream.url)} (${stringResource(action)})")
                }
                if (containsKeys) {
                    Text(stringResource(R.string.link_contains_keys), modifier = Modifier.heightIn(min = 8.dp))
                }
                if (link.ignoredParts.isNotEmpty()) {
                    Text(
                        stringResource(R.string.link_ignored, link.ignoredParts.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Text(
                    stringResource(
                        if (rcAction is LinkRemoteControlAction.Apply && rcAction.enabled) {
                            R.string.link_never_starts_with_remote
                        } else {
                            R.string.link_never_starts
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Row {
                if (collisions.isNotEmpty()) {
                    TextButton(onClick = { onApply(false, allowRemoteControl) }) { Text(stringResource(R.string.link_add_new)) }
                    TextButton(onClick = { onApply(true, allowRemoteControl) }) { Text(stringResource(R.string.link_replace)) }
                } else {
                    TextButton(
                        onClick = { onApply(false, allowRemoteControl) },
                        enabled = canConfirm,
                    ) { Text(stringResource(R.string.link_import)) }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
