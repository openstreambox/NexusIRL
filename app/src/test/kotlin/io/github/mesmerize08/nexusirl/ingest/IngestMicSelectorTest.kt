package io.github.mesmerize08.nexusirl.ingest

import kotlin.test.Test
import kotlin.test.assertEquals

class IngestMicSelectorTest {
    private data class FakeMic(val id: String, val priority: Int)

    private val builtIn = FakeMic("15:Built-in", 10)
    private val usb = FakeMic("22:USB", 40)
    private val rtmpA = FakeMic("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11 0", 100)
    private val rtmpB = FakeMic("11111111-2222-3333-4444-555555555555 0", 100)

    @Test
    fun networkMicAutoSwitchesWhenConnectedAndFallsBackOnDisconnect() {
        val connected = IngestMicSelector.choose(
            mics = listOf(rtmpA, usb, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = usb.id,
            previousIds = setOf(usb.id, builtIn.id),
            defaultMicId = usb.id,
            autoSwitch = true,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED,
        )
        assertEquals(rtmpA, connected.selected)

        val disconnected = IngestMicSelector.choose(
            mics = listOf(usb, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = rtmpA.id,
            previousIds = setOf(rtmpA.id, usb.id, builtIn.id),
            defaultMicId = rtmpA.id,
            autoSwitch = true,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED,
        )
        assertEquals(usb, disconnected.selected)
    }

    @Test
    fun autoSwitchOffKeepsCurrentHardwareMicWhenNetworkMicConnects() {
        val result = IngestMicSelector.choose(
            mics = listOf(rtmpA, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = builtIn.id,
            previousIds = setOf(builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = false,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED,
        )
        assertEquals(builtIn, result.selected)
    }

    @Test
    fun manualSelectionPicksNetworkMicEvenWithAutoSwitchOff() {
        val result = IngestMicSelector.choose(
            mics = listOf(rtmpA, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = builtIn.id,
            previousIds = setOf(rtmpA.id, builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = false,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.MANUAL,
            manualId = rtmpA.id,
        )
        assertEquals(rtmpA, result.selected)
    }

    @Test
    fun sceneOverrideSelectsNetworkMicAndLeavingRestoresDefault() {
        val onScene = IngestMicSelector.choose(
            mics = listOf(rtmpA, rtmpB, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = builtIn.id,
            previousIds = setOf(rtmpA.id, rtmpB.id, builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = true,
            sceneOverrideMicId = rtmpB.id,
            reason = IngestMicSelector.Reason.SCENE_CHANGED,
        )
        assertEquals(rtmpB, onScene.selected)
        assertEquals(builtIn.id, onScene.defaultMicId)

        val backToDefault = IngestMicSelector.choose(
            mics = listOf(rtmpA, rtmpB, builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = rtmpB.id,
            previousIds = setOf(rtmpA.id, rtmpB.id, builtIn.id),
            defaultMicId = onScene.defaultMicId,
            autoSwitch = true,
            sceneOverrideMicId = null,
            reason = IngestMicSelector.Reason.SCENE_CHANGED,
        )
        assertEquals(builtIn, backToDefault.selected)
    }

    @Test
    fun sceneOverrideFallsBackWhenTargetNotConnected() {
        val result = IngestMicSelector.choose(
            mics = listOf(builtIn),
            id = { it.id },
            priority = { it.priority },
            currentId = builtIn.id,
            previousIds = setOf(builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = true,
            sceneOverrideMicId = rtmpA.id,
            reason = IngestMicSelector.Reason.SCENE_CHANGED,
        )
        assertEquals(builtIn, result.selected)
    }
}
