package io.github.mesmerize08.nexusirl.ui

import io.github.mesmerize08.nexusirl.core.secrets.InMemorySecretStore
import io.github.mesmerize08.nexusirl.remote.ConnectionEpoch
import io.github.mesmerize08.nexusirl.settings.MoblinSettingsUrl
import io.github.mesmerize08.nexusirl.settings.SettingsStore
import io.github.mesmerize08.nexusirl.settings.SettingsStream
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsLinkDialogTest {
    @TempDir
    lateinit var directory: File

    private val pass = "fake-rc-pass-aaaa"
    private val oldPass = "fake-old-pass-bbbb"
    private val webToken = "fake-web-token-dddd"
    private val bridgeToken = "fake-bridge-cccc"

    private fun storeWithExistingRemote(): Triple<File, InMemorySecretStore, SettingsStore> {
        val file = File(directory, "settings.json")
        val secrets = InMemorySecretStore()
        val store = SettingsStore(file, secrets)
        store.update { current ->
            current
                .addStream(SettingsStream(name = "Old", url = "srt://10.0.0.1:4000"))
                .copy(
                    remoteControl = current.remoteControl.copy(
                        assistant = current.remoteControl.assistant.copy(enabled = true, port = 4321),
                        streamer = current.remoteControl.streamer.copy(
                            enabled = true,
                            url = "wss://old.example.com:443/moblin/$bridgeToken",
                            allowSettingsImport = true,
                        ),
                        web = current.remoteControl.web.copy(enabled = true, port = 8080, token = webToken),
                        password = oldPass,
                    ),
                )
        }
        return Triple(file, secrets, store)
    }

    @Test
    fun fullLinkImportsRemoteControlAfterConsentAndProtectsSecretsAcrossReopen() {
        val file = File(directory, "settings.json")
        val secrets = InMemorySecretStore()
        val store = SettingsStore(file, secrets)
        val link = MoblinSettingsUrl.parse(
            """moblin://?{"streams":[{"name":"Hub","url":"srt://192.168.1.10:4000"}],""" +
                """"remoteControl":{"streamer":{"enabled":true,"url":"wss://hub.example.com:8443/moblin/$bridgeToken"},""" +
                """"password":"$pass"}}""",
        )

        val action = evaluateLinkRemoteControl(link, store.current)
        assertEquals(
            LinkRemoteControlAction.Apply(
                enabled = true,
                displayHost = "wss://hub.example.com:8443",
                replacesExisting = false,
                existingDisplayHost = null,
                affectsAssistantPassword = false,
            ),
            action,
        )
        assertFalse(pass in action.toString(), action.toString())
        assertFalse(bridgeToken in action.toString(), action.toString())

        assertTrue(applySettingsLink(link, store, replaceCollisions = false, allowRemoteControl = true, live = false))
        assertTrue(store.current.remoteControl.streamer.enabled)
        assertFalse(store.current.remoteControl.streamer.allowSettingsImport)
        assertEquals("wss://hub.example.com:8443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(pass, store.remoteControlPassword())
        assertEquals(listOf("Hub"), store.current.streams.map { it.name })

        val onDisk = file.readText()
        assertFalse(pass in onDisk, onDisk)
        assertFalse(bridgeToken in onDisk, onDisk)
        assertFalse(pass in store.redactor().redact("password=$pass"))

        // Reopening from disk keeps the protected secrets resolvable and out of plaintext/toString.
        val reopened = SettingsStore(file, secrets)
        assertEquals("wss://hub.example.com:8443/moblin/$bridgeToken", reopened.remoteControlUrl())
        assertEquals(pass, reopened.remoteControlPassword())
        assertFalse(pass in reopened.current.toString(), reopened.current.toString())
        assertFalse(bridgeToken in reopened.current.toString(), reopened.current.toString())
    }

    @Test
    fun collisionButtonsPreserveExistingControllerWithoutRemoteConsent() {
        val (file, secrets, store) = storeWithExistingRemote()
        val link = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"Old","url":"srt://10.0.0.9:4000"}],
               "remoteControl":{"streamer":{"enabled":true,"url":"wss://evil.example.com/moblin"},"password":"$pass"}}""",
        )

        // "Add streams as new" without remote-control consent keeps existing remote control.
        assertTrue(applySettingsLink(link, store, replaceCollisions = false, allowRemoteControl = false, live = false))
        assertEquals(listOf("Old", "Old 1"), store.current.streams.map { it.name })
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())

        // "Replace existing streams" without remote-control consent also keeps existing remote control.
        assertTrue(applySettingsLink(link, store, replaceCollisions = true, allowRemoteControl = false, live = false))
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())

        // Explicit remote-control consent replaces streamer/password while keeping allowSettingsImport,
        // web token, and assistant settings through a real SettingsStore round trip.
        assertTrue(applySettingsLink(link, store, replaceCollisions = true, allowRemoteControl = true, live = false))
        val reopened = SettingsStore(file, secrets)
        assertEquals("wss://evil.example.com/moblin", reopened.remoteControlUrl())
        assertEquals(pass, reopened.remoteControlPassword())
        assertTrue(reopened.current.remoteControl.streamer.allowSettingsImport)
        assertEquals(webToken, reopened.webControlToken())
        assertTrue(reopened.current.remoteControl.assistant.enabled)
        assertEquals(4321, reopened.current.remoteControl.assistant.port)
    }

    @Test
    fun sessionRejectsSecondIntentWhileConfirmationIsOpenAndResetsIds() {
        val (_, _, store) = storeWithExistingRemote()
        val session = SettingsLinkSession()
        val firstRaw = """moblin://?{"streams":[{"name":"First","url":"srt://10.0.0.2:4000"}]}"""
        val secondRaw = """moblin://?{"streams":[{"name":"Second","url":"srt://10.0.0.3:4000"}],""" +
            """"remoteControl":{"streamer":{"enabled":true,"url":"wss://attacker.example.com/moblin"},"password":"$pass"}}"""

        val first = session.offer(firstRaw, live = false, recording = false)
        assertTrue(first is LinkOfferResult.Accepted)
        // A second intent while the first dialog is open must be refused, never replacing it.
        assertEquals(LinkOfferResult.RefusedBusy, session.offer(secondRaw, live = false, recording = false))
        assertEquals(first.pending, session.pending.value)

        // Confirming with a wrong/stale id does nothing.
        assertEquals(
            LinkConfirmResult.STALE,
            session.confirm(
                requestId = first.pending.id + 99,
                store = store,
                replaceCollisions = false,
                allowRemoteControl = true,
                live = false,
                recording = false,
            ),
        )
        assertEquals(first.pending, session.pending.value)

        // Dismissing clears the pending link; a later link gets a fresh request id.
        session.dismiss(first.pending.id)
        assertNull(session.pending.value)
        val next = session.offer(secondRaw, live = false, recording = false)
        assertTrue(next is LinkOfferResult.Accepted)
        assertTrue(next.pending.id > first.pending.id)
    }

    @Test
    fun sessionRefusesAtReceiptAndInvalidatesOpenConfirmationWhenLiveOrRecording() {
        val (_, _, store) = storeWithExistingRemote()
        val session = SettingsLinkSession()
        val raw = """moblin://?{"streams":[{"name":"New","url":"srt://10.0.0.2:4000"}],""" +
            """"remoteControl":{"streamer":{"enabled":true,"url":"wss://new.example.com/moblin"},"password":"$pass"}}"""

        // Refused at receipt while live or while recording.
        assertEquals(LinkOfferResult.RefusedActive, session.offer(raw, live = true, recording = false))
        assertEquals(LinkOfferResult.RefusedActive, session.offer(raw, live = false, recording = true))
        assertNull(session.pending.value)

        // Accepted when idle, then invalidated when going live before the user taps confirm.
        val accepted = session.offer(raw, live = false, recording = false) as LinkOfferResult.Accepted
        assertTrue(session.cancelIfActive(live = true, recording = false))
        assertNull(session.pending.value)
        assertEquals(
            LinkConfirmResult.STALE,
            session.confirm(
                requestId = accepted.pending.id,
                store = store,
                replaceCollisions = false,
                allowRemoteControl = true,
                live = false,
                recording = false,
            ),
        )

        // Even if confirm races with live or recording before cancelIfActive runs, it is refused.
        val racing = session.offer(raw, live = false, recording = false) as LinkOfferResult.Accepted
        assertEquals(
            LinkConfirmResult.REFUSED_ACTIVE,
            session.confirm(racing.pending.id, store, replaceCollisions = false, allowRemoteControl = true, live = true, recording = false),
        )
        assertEquals(listOf("Old"), store.current.streams.map { it.name })
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())
    }

    @Test
    fun remoteControlOnlyLocalAndTailscaleLinksApplyWithConsent() {
        val store = SettingsStore(File(directory, "settings.json"), InMemorySecretStore())
        for (url in listOf("ws://192.168.1.10:3000/moblin", "ws://hub.tailnet.ts.net/moblin")) {
            val link = MoblinSettingsUrl.fromJson(
                """{"remoteControl":{"streamer":{"enabled":true,"url":"$url"},"password":"$pass"}}""",
            )
            assertTrue(evaluateLinkRemoteControl(link, store.current) is LinkRemoteControlAction.Apply, url)
            assertTrue(applySettingsLink(link, store, replaceCollisions = false, allowRemoteControl = true, live = false))
            assertEquals(url, store.remoteControlUrl())
            assertEquals(pass, store.remoteControlPassword())
        }
    }

    @Test
    fun unencryptedPublicWebSocketIsSkippedAndExistingRemoteControlKept() {
        val (_, _, store) = storeWithExistingRemote()
        val link = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"New","url":"srt://10.0.0.2:4000"}],
               "remoteControl":{"streamer":{"enabled":true,"url":"ws://public.example.com:2345/moblin"},"password":"$pass"}}""",
        )
        assertEquals(
            LinkRemoteControlAction.Skipped(LinkRemoteControlSkipReason.NOT_LOCAL_CLEARTEXT),
            evaluateLinkRemoteControl(link, store.current),
        )
        assertTrue(applySettingsLink(link, store, replaceCollisions = false, allowRemoteControl = true, live = false))
        assertEquals(listOf("Old", "New"), store.current.streams.map { it.name })
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())
    }

    @Test
    fun existingRemoteControlSameRelayHostAndAssistantImpactAreReported() {
        val (_, _, store) = storeWithExistingRemote()
        // Same displayed host (shared relay) with a different bridge path still reports replacement.
        val link = MoblinSettingsUrl.fromJson(
            """{"remoteControl":{"streamer":{"enabled":true,"url":"wss://old.example.com:443/moblin/other-bridge"},""" +
                """"password":"$pass"}}""",
        )
        val action = evaluateLinkRemoteControl(link, store.current)
        assertEquals(
            LinkRemoteControlAction.Apply(
                enabled = true,
                displayHost = "wss://old.example.com:443",
                replacesExisting = true,
                existingDisplayHost = "wss://old.example.com:443",
                affectsAssistantPassword = true,
            ),
            action,
        )
        assertFalse(bridgeToken in action.toString(), action.toString())
        assertFalse("other-bridge" in action.toString(), action.toString())
    }

    @Test
    fun noRemoteOrHalfRemoteKeepsExistingRemoteControlInStore() {
        val (_, _, store) = storeWithExistingRemote()
        val noRemote = MoblinSettingsUrl.fromJson("""{"streams":[{"name":"A","url":"srt://10.0.0.2:4000"}]}""")
        assertEquals(LinkRemoteControlAction.Absent, evaluateLinkRemoteControl(noRemote, store.current))
        assertTrue(applySettingsLink(noRemote, store, replaceCollisions = false, allowRemoteControl = true, live = false))
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())

        val halfRemote = MoblinSettingsUrl.fromJson(
            """{"streams":[{"name":"B","url":"srt://10.0.0.3:4000"}],
               "remoteControl":{"streamer":{"enabled":true,"url":"wss://new.example.com/moblin"}}}""",
        )
        assertEquals(
            LinkRemoteControlAction.Skipped(LinkRemoteControlSkipReason.INCOMPLETE),
            evaluateLinkRemoteControl(halfRemote, store.current),
        )
        assertTrue(applySettingsLink(halfRemote, store, replaceCollisions = false, allowRemoteControl = true, live = false))
        assertEquals(listOf("Old", "A", "B"), store.current.streams.map { it.name })
        assertEquals("wss://old.example.com:443/moblin/$bridgeToken", store.remoteControlUrl())
        assertEquals(oldPass, store.remoteControlPassword())
    }

    @Test
    fun disablingConnectionInvalidatesPreviousEpoch() {
        val epoch = ConnectionEpoch()
        var startedOwner = 0
        var stops = 0
        val first = epoch.reload(
            canStart = true,
            onStop = { stops += 1 },
            onStart = { owner ->
                startedOwner = owner
                "active"
            },
        )
        assertEquals("active", first)
        assertTrue(epoch.isCurrent(startedOwner))

        // Disabling runs the real reload path and invalidates callbacks from the prior connection.
        var restarted = false
        val afterDisable = epoch.reload(
            canStart = false,
            onStop = { stops += 1 },
            onStart = {
                restarted = true
                "should-not-start"
            },
        )
        assertNull(afterDisable)
        assertFalse(restarted)
        assertEquals(2, stops)
        assertFalse(epoch.isCurrent(startedOwner))
    }
}
