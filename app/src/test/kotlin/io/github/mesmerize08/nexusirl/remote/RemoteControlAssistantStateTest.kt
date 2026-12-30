package io.github.mesmerize08.nexusirl.remote

import io.github.mesmerize08.nexusirl.core.codable.SwiftJson
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlAssistantStreamerState
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlEvent
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlMessageToAssistant
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlSettings
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlSettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.remotecontrol.RemoteControlStateAutoSceneSwitcher
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RemoteControlAssistantStateTest {
    private val switcherId = UUID.fromString("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11")

    @Test
    fun stateMergeKeepsActiveOnMissingFieldAndClearsOnWireOffEvent() {
        val initial = RemoteControlAssistantStreamerState()

        // Turn on via wire state event.
        val onEvent = SwiftJson.decodeFromString(
            RemoteControlMessageToAssistant.Serializer,
            """{"event":{"data":{"state":{"data":{"autoSceneSwitcher":{"id":"$switcherId"}}}}}}""",
        ) as RemoteControlMessageToAssistant.Event
        val afterOn = mergeRemoteStreamerState(initial, (onEvent.data as RemoteControlEvent.State).data)
        assertEquals(RemoteControlStateAutoSceneSwitcher(switcherId), afterOn.autoSceneSwitcher)

        // Partial update omitting autoSceneSwitcher keeps the active switcher.
        val afterMute = mergeRemoteStreamerState(afterOn, RemoteControlAssistantStreamerState(muted = true))
        assertEquals(RemoteControlStateAutoSceneSwitcher(switcherId), afterMute.autoSceneSwitcher)
        assertEquals(true, afterMute.muted)

        // Turn off via wire state event (empty autoSceneSwitcher object) reaches the assistant and clears id.
        val offEvent = SwiftJson.decodeFromString(
            RemoteControlMessageToAssistant.Serializer,
            """{"event":{"data":{"state":{"data":{"autoSceneSwitcher":{}}}}}}""",
        ) as RemoteControlMessageToAssistant.Event
        val afterOff = mergeRemoteStreamerState(afterMute, (offEvent.data as RemoteControlEvent.State).data)
        assertEquals(RemoteControlStateAutoSceneSwitcher(null), afterOff.autoSceneSwitcher)
        assertNull(afterOff.autoSceneSwitcher?.id)
    }

    @Test
    fun unknownActiveSwitcherTriggersSettingsRefreshOnceUntilKnown() {
        val emptySettings = RemoteControlSettings(emptyList(), emptyList(), autoSceneSwitchers = emptyList())
        val activeState = RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(switcherId))
        val offState = RemoteControlAssistantStreamerState(autoSceneSwitcher = RemoteControlStateAutoSceneSwitcher(null))

        assertEquals(switcherId, unknownActiveAutoSceneSwitcherId(null, activeState))
        assertEquals(switcherId, unknownActiveAutoSceneSwitcherId(emptySettings, activeState))
        assertNull(unknownActiveAutoSceneSwitcherId(emptySettings, offState))

        val refreshed = emptySettings.copy(autoSceneSwitchers = listOf(RemoteControlSettingsAutoSceneSwitcher(switcherId, "Loop")))
        assertNull(unknownActiveAutoSceneSwitcherId(refreshed, activeState))
    }
}
