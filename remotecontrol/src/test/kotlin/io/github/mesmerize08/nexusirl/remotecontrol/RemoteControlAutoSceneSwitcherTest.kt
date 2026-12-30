// Golden JSON follows upstream Moblin/RemoteControl/RemoteControl.swift @6c649424f.
@file:Suppress("ktlint:standard:max-line-length")

package io.github.mesmerize08.nexusirl.remotecontrol

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import io.github.mesmerize08.nexusirl.core.websocket.ReconnectingWebSocket
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RemoteControlAutoSceneSwitcherTest {
    private val id = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")

    @Test
    fun setAutoSceneSwitcherRequestJsonMatchesUpstreamAndWebFrontend() {
        // iOS Moblin encodes setAutoSceneSwitcher(id: UUID) with id, and id: nil by omitting id.
        assertEquals(
            RemoteControlMessageToStreamer.Request(10, RemoteControlRequest.SetAutoSceneSwitcher(id)),
            RemoteControlMessageToStreamer.fromJson(
                """{"request":{"id":10,"data":{"setAutoSceneSwitcher":{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}}}}""",
            ),
        )
        assertEquals(
            RemoteControlMessageToStreamer.Request(11, RemoteControlRequest.SetAutoSceneSwitcher(null)),
            RemoteControlMessageToStreamer.fromJson("""{"request":{"id":11,"data":{"setAutoSceneSwitcher":{}}}}"""),
        )
        // WebRemoteControlFrontend sends {"setAutoSceneSwitcher":{"id":null}} when choosing "-- None --".
        assertEquals(
            RemoteControlMessageToStreamer.Request(12, RemoteControlRequest.SetAutoSceneSwitcher(null)),
            RemoteControlMessageToStreamer.fromJson("""{"request":{"id":12,"data":{"setAutoSceneSwitcher":{"id":null}}}}"""),
        )

        // Encoding from Android assistant matches Swift Codable.
        assertEquals(
            """{"request":{"id":1,"data":{"setAutoSceneSwitcher":{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}}}}""",
            SwiftJson.encodeToString(
                RemoteControlMessageToStreamer.Serializer,
                RemoteControlMessageToStreamer.Request(1, RemoteControlRequest.SetAutoSceneSwitcher(id)),
            ),
        )
        assertEquals(
            """{"request":{"id":2,"data":{"setAutoSceneSwitcher":{}}}}""",
            SwiftJson.encodeToString(
                RemoteControlMessageToStreamer.Serializer,
                RemoteControlMessageToStreamer.Request(2, RemoteControlRequest.SetAutoSceneSwitcher(null)),
            ),
        )
    }

    @Test
    fun settingsListJsonMatchesUpstream() {
        val settings = RemoteControlSettings(
            streams = emptyList(),
            scenes = emptyList(),
            autoSceneSwitchers = listOf(RemoteControlSettingsAutoSceneSwitcher(id, "IRL Loop")),
        )
        val encoded = SwiftJson.encodeToString(RemoteControlSettings.serializer(), settings)
        assertEquals(
            """{"streams":[],"scenes":[],"autoSceneSwitchers":[{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11","name":"IRL Loop"}],"bitratePresets":[],"mics":[],"srt":{"connectionPrioritiesEnabled":false,"connectionPriorities":[]}}""",
            encoded,
        )
        val decoded = SwiftJson.decodeFromString(RemoteControlSettings.serializer(), encoded)
        assertEquals(settings, decoded)
    }

    @Test
    fun stateAutoSceneSwitcherJsonMatchesUpstreamForSelectedAndOff() {
        val onEvent = RemoteControlMessageToAssistant.Event(
            RemoteControlEvent.State(
                RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(id)),
            ),
        )
        assertEquals(
            """{"event":{"data":{"state":{"data":{"autoSceneSwitcher":{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}}}}}}""",
            onEvent.toJson(),
        )
        assertEquals(onEvent, SwiftJson.decodeFromString(RemoteControlMessageToAssistant.Serializer, onEvent.toJson()))

        // Explicitly turned off: object is present with no id, distinct from omitted (unchanged).
        val offEvent = RemoteControlMessageToAssistant.Event(
            RemoteControlEvent.State(
                RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(null)),
            ),
        )
        assertEquals(
            """{"event":{"data":{"state":{"data":{"autoSceneSwitcher":{}}}}}}""",
            offEvent.toJson(),
        )
        val decodedOff = SwiftJson.decodeFromString(RemoteControlMessageToAssistant.Serializer, offEvent.toJson())
        assertEquals(offEvent, decodedOff)
        val state = ((decodedOff as RemoteControlMessageToAssistant.Event).data as RemoteControlEvent.State).data
        assertNull(state.autoSceneSwitcher!!.id)
    }

    @Test
    fun delegateHandleDispatchesSetAutoSceneSwitcherAndRejectsUnknownIds() {
        val received = mutableListOf<UUID?>()
        val unknownId = UUID.fromString("99999999-9999-4999-8999-999999999999")
        val delegate = object : RemoteControlStreamerDelegate {
            override fun getStatus() =
                RemoteControlResponse.GetStatus(RemoteControlStatusGeneral(), RemoteControlStatusTopLeft(), RemoteControlStatusTopRight())

            override fun getSettings() = RemoteControlSettings(emptyList(), emptyList())

            override fun setAutoSceneSwitcher(id: UUID?): Boolean {
                if (id != null && id != this@RemoteControlAutoSceneSwitcherTest.id) {
                    return false
                }
                received += id
                return true
            }
        }
        assertEquals(RemoteControlResult.OK to null, delegate.handle(RemoteControlRequest.SetAutoSceneSwitcher(id)))
        assertEquals(RemoteControlResult.ERROR to null, delegate.handle(RemoteControlRequest.SetAutoSceneSwitcher(unknownId)))
        assertEquals(RemoteControlResult.OK to null, delegate.handle(RemoteControlRequest.SetAutoSceneSwitcher(null)))
        assertEquals(listOf<UUID?>(id, null), received)
    }

    @Test
    fun webRemoteHandlesSetAutoSceneSwitcherAndBroadcastsState() {
        val port = run {
            repeat(50) {
                val p = ServerSocket(0).use { it.localPort }
                if (runCatching { ServerSocket(p + 1).close() }.isSuccess) return@run p
            }
            error("No free ports")
        }
        val token = "a".repeat(32)
        val selected = LinkedBlockingQueue<RemoteControlStateAutoSceneSwitcher>()
        val switcherList = listOf(RemoteControlSettingsAutoSceneSwitcher(id, "Loop"))
        lateinit var web: RemoteControlWeb
        val delegate = object : RemoteControlStreamerDelegate {
            override fun connected() {
                web.stateChanged(RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(null)))
            }

            override fun getStatus() =
                RemoteControlResponse.GetStatus(RemoteControlStatusGeneral(), RemoteControlStatusTopLeft(), RemoteControlStatusTopRight())

            override fun getSettings() = RemoteControlSettings(emptyList(), emptyList(), autoSceneSwitchers = switcherList)

            override fun setAutoSceneSwitcher(id: UUID?): Boolean {
                selected += RemoteControlStateAutoSceneSwitcher(id)
                web.stateChanged(RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(id)))
                return true
            }
        }
        web = RemoteControlWeb(
            port = port,
            token = token,
            delegate = delegate,
            asset = { null },
            acceptLocalAddress = { _, _ -> true },
            bindAddress = InetAddress.getLoopbackAddress(),
        )
        web.start()
        val messages = LinkedBlockingQueue<String>()
        val request = Request.Builder()
            .url("ws://127.0.0.1:${web.websocketPort}")
            .header("Cookie", "${RemoteControlWeb.COOKIE}=$token")
            .build()
        val ws = ReconnectingWebSocket.LOCAL_NETWORK_CLIENT.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    messages += text
                }
            },
        )
        try {
            val initial = messages.poll(5, TimeUnit.SECONDS)
            assertEquals("""{"event":{"data":{"state":{"data":{"autoSceneSwitcher":{}}}}}}""", initial)

            assertTrue(ws.send("""{"request":{"id":1,"data":{"getSettings":{}}}}"""))
            val settingsResp = messages.poll(5, TimeUnit.SECONDS)!!
            assertTrue(
                """"autoSceneSwitchers":[{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11","name":"Loop"}]""" in settingsResp,
                settingsResp,
            )

            // Exact payload sent by WebRemoteControlFrontend.
            assertTrue(ws.send("""{"request":{"id":2,"data":{"setAutoSceneSwitcher":{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}}}}"""))
            assertEquals(RemoteControlStateAutoSceneSwitcher(id), selected.poll(5, TimeUnit.SECONDS))
            val nextTwo = listOf(messages.poll(5, TimeUnit.SECONDS)!!, messages.poll(5, TimeUnit.SECONDS)!!)
            assertTrue(nextTwo.any { """"autoSceneSwitcher":{"id":"0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11"}""" in it }, nextTwo.toString())
            assertTrue(nextTwo.any { """"id":2,"result":{"ok":{}}""" in it }, nextTwo.toString())

            assertTrue(ws.send("""{"request":{"id":3,"data":{"setAutoSceneSwitcher":{"id":null}}}}"""))
            assertEquals(RemoteControlStateAutoSceneSwitcher(null), selected.poll(5, TimeUnit.SECONDS))
            val off = listOf(messages.poll(5, TimeUnit.SECONDS)!!, messages.poll(5, TimeUnit.SECONDS)!!)
            assertTrue(off.any { """"autoSceneSwitcher":{}""" in it }, off.toString())
            assertTrue(off.any { """"id":3,"result":{"ok":{}}""" in it }, off.toString())
        } finally {
            ws.close(1000, null)
            web.stop()
        }
    }
}
