package io.github.mesmerize08.nexusirl.ingest

import io.github.mesmerize08.nexusirl.settings.SettingsScene
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IngestMicSelectorTest {
    private data class FakeMic(val id: String, val priority: Int, val network: Boolean = false)

    private val builtIn = FakeMic("15:Built-in", 10)
    private val car = FakeMic("7:Car", 20)
    private val usb = FakeMic("22:USB", 40)

    // Moblin order: rtmpA is earlier in the configured stream list than rtmpB.
    private val rtmpA = FakeMic("0B3B5C3E-6D5A-4D47-9D7B-6B7C1D8F2A11 0", 10_000, network = true)
    private val rtmpB = FakeMic("11111111-2222-3333-4444-555555555555 0", 9_999, network = true)

    private fun choose(
        mics: List<FakeMic>,
        currentId: String?,
        previousIds: Set<String> = mics.map { it.id }.toSet(),
        defaultMicId: String? = null,
        autoSwitch: Boolean = true,
        sceneOverrideMicId: String? = null,
        reason: IngestMicSelector.Reason = IngestMicSelector.Reason.DEVICES_OR_INGEST_CHANGED,
        manualId: String? = null,
    ) = IngestMicSelector.choose(
        mics = mics,
        id = { it.id },
        priority = { it.priority },
        isNetwork = { it.network },
        currentId = currentId,
        previousIds = previousIds,
        defaultMicId = defaultMicId,
        autoSwitch = autoSwitch,
        sceneOverrideMicId = sceneOverrideMicId,
        reason = reason,
        manualId = manualId,
    )

    // Parity with MicrophoneChoiceTest (osb/main hardware behaviour with server off).

    @Test
    fun hardwareInitStartsWithRememberedMicOrHighestAndMatchesOsbMain() {
        val remembered = choose(listOf(builtIn, usb), currentId = null, defaultMicId = builtIn.id, reason = IngestMicSelector.Reason.INIT)
        assertEquals(builtIn, remembered.selected)
        assertEquals(builtIn.id, remembered.defaultMicId)

        val missing = choose(listOf(builtIn, usb), currentId = null, defaultMicId = "gone", reason = IngestMicSelector.Reason.INIT)
        assertEquals(usb, missing.selected)
        assertEquals(usb.id, missing.defaultMicId)

        val empty = choose(emptyList(), currentId = null, reason = IngestMicSelector.Reason.INIT)
        assertNull(empty.selected)
    }

    @Test
    fun hardwareChosenMicStaysWhileNothingNewIsConnected() {
        val res = choose(listOf(builtIn, usb), currentId = builtIn.id, defaultMicId = builtIn.id)
        assertEquals(builtIn, res.selected)
        assertEquals(builtIn.id, res.defaultMicId)
    }

    @Test
    fun hardwareNewHigherRankedMicTakesOverOnlyWithAutoSwitch() {
        val on = choose(listOf(builtIn, usb), currentId = builtIn.id, previousIds = setOf(builtIn.id), defaultMicId = builtIn.id)
        assertEquals(usb, on.selected)
        assertEquals(usb.id, on.defaultMicId)

        val off = choose(
            listOf(builtIn, usb),
            currentId = builtIn.id,
            previousIds = setOf(builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = false,
        )
        assertEquals(builtIn, off.selected)
        assertEquals(builtIn.id, off.defaultMicId)
    }

    @Test
    fun hardwareNewLowerRankedMicDoesNotTakeOver() {
        val res = choose(
            listOf(builtIn, car, usb),
            currentId = usb.id,
            previousIds = setOf(builtIn.id, usb.id),
            defaultMicId = usb.id,
        )
        assertEquals(usb, res.selected)
        assertEquals(usb.id, res.defaultMicId)
    }

    @Test
    fun hardwareUnpluggingUsbUpdatesDefaultMicEvenWithAutoSwitchOff() {
        val on = choose(
            listOf(builtIn, car),
            currentId = usb.id,
            previousIds = setOf(builtIn.id, car.id, usb.id),
            defaultMicId = usb.id,
            autoSwitch = true,
        )
        assertEquals(car, on.selected)
        assertEquals(car.id, on.defaultMicId)

        val off = choose(
            listOf(builtIn, car),
            currentId = usb.id,
            previousIds = setOf(builtIn.id, car.id, usb.id),
            defaultMicId = usb.id,
            autoSwitch = false,
        )
        assertEquals(car, off.selected)
        assertEquals(car.id, off.defaultMicId)
    }

    // Network mic rules: defaultMic never stores a network mic; last hardware choice restored; Moblin order.

    @Test
    fun networkMicNeverOverwritesDefaultMicAndDisconnectRestoresLastHardwareChoice() {
        // User picked builtIn even though usb is attached.
        val connected = choose(
            mics = listOf(rtmpA, usb, builtIn),
            currentId = builtIn.id,
            previousIds = setOf(usb.id, builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = true,
        )
        assertEquals(rtmpA, connected.selected)
        assertEquals(builtIn.id, connected.defaultMicId, "network mic must never be written to defaultMic")

        // When rtmpA disconnects, the remembered builtIn choice returns (not usb).
        val disconnected = choose(
            mics = listOf(usb, builtIn),
            currentId = rtmpA.id,
            previousIds = setOf(rtmpA.id, usb.id, builtIn.id),
            defaultMicId = connected.defaultMicId,
            autoSwitch = true,
        )
        assertEquals(builtIn, disconnected.selected)
        assertEquals(builtIn.id, disconnected.defaultMicId)
    }

    @Test
    fun manualNetworkMicPickDoesNotOverwriteHardwareDefaultMic() {
        val picked = choose(
            mics = listOf(rtmpA, builtIn),
            currentId = builtIn.id,
            defaultMicId = builtIn.id,
            autoSwitch = false,
            reason = IngestMicSelector.Reason.MANUAL,
            manualId = rtmpA.id,
        )
        assertEquals(rtmpA, picked.selected)
        assertEquals(builtIn.id, picked.defaultMicId)
    }

    @Test
    fun multipleNetworkMicsFollowMoblinStreamListOrder() {
        // rtmpB connected first, then earlier-listed rtmpA connects -> rtmpA wins.
        val aJoins = choose(
            mics = listOf(rtmpA, rtmpB, builtIn),
            currentId = rtmpB.id,
            previousIds = setOf(rtmpB.id, builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = true,
        )
        assertEquals(rtmpA, aJoins.selected)
        assertEquals(builtIn.id, aJoins.defaultMicId)

        // rtmpA disconnects while rtmpB remains -> rtmpB takes over before hardware.
        val aLeaves = choose(
            mics = listOf(rtmpB, builtIn),
            currentId = rtmpA.id,
            previousIds = setOf(rtmpA.id, rtmpB.id, builtIn.id),
            defaultMicId = aJoins.defaultMicId,
            autoSwitch = true,
        )
        assertEquals(rtmpB, aLeaves.selected)
        assertEquals(builtIn.id, aLeaves.defaultMicId)
    }

    @Test
    fun autoSwitchOffKeepsCurrentHardwareMicWhenNetworkMicConnects() {
        val result = choose(
            mics = listOf(rtmpA, builtIn),
            currentId = builtIn.id,
            previousIds = setOf(builtIn.id),
            defaultMicId = builtIn.id,
            autoSwitch = false,
        )
        assertEquals(builtIn, result.selected)
        assertEquals(builtIn.id, result.defaultMicId)
    }

    @Test
    fun sceneOverrideAppliesAtStartupSwitchEditDisableDeleteAndImport() {
        val scene1Id = UUID.randomUUID()
        val scene2Id = UUID.randomUUID()
        val scene1 = SettingsScene(id = scene1Id, name = "Cam", enabled = true, overrideMic = true, micId = rtmpB.id)
        val scene2 = SettingsScene(id = scene2Id, name = "Back", enabled = true, overrideMic = false)

        // Startup: effective scene is first enabled scene, override applies before first mic choice.
        val startupScene = IngestMicSelector.effectiveScene(listOf(scene1, scene2), selectedSceneId = null)
        assertEquals(scene1Id, startupScene?.id)
        val atInit = choose(
            mics = listOf(rtmpA, rtmpB, builtIn),
            currentId = null,
            defaultMicId = builtIn.id,
            sceneOverrideMicId = IngestMicSelector.sceneOverrideMicId(startupScene),
            reason = IngestMicSelector.Reason.INIT,
        )
        assertEquals(rtmpB, atInit.selected)
        assertEquals(builtIn.id, atInit.defaultMicId)

        // Switch to scene2 (no override): restores hardware default.
        val switchedScene = IngestMicSelector.effectiveScene(listOf(scene1, scene2), selectedSceneId = scene2Id)
        val afterSwitch = choose(
            mics = listOf(rtmpA, rtmpB, builtIn),
            currentId = rtmpB.id,
            defaultMicId = atInit.defaultMicId,
            sceneOverrideMicId = IngestMicSelector.sceneOverrideMicId(switchedScene),
            reason = IngestMicSelector.Reason.SCENE_CHANGED,
        )
        assertEquals(builtIn, afterSwitch.selected)

        // Edit scene1 to override with rtmpA.
        val edited = scene1.copy(micId = rtmpA.id)
        assertEquals(rtmpA.id, IngestMicSelector.sceneOverrideMicId(IngestMicSelector.effectiveScene(listOf(edited, scene2), scene1Id)))

        // Disable selected scene1 -> falls back to scene2 (no override).
        val disabledList = listOf(scene1.copy(enabled = false), scene2)
        val afterDisable = IngestMicSelector.effectiveScene(disabledList, selectedSceneId = scene1Id)
        assertEquals(scene2Id, afterDisable?.id)
        assertNull(IngestMicSelector.sceneOverrideMicId(afterDisable))

        // Delete selected scene1 -> falls back to scene2 (no override).
        val afterDelete = IngestMicSelector.effectiveScene(listOf(scene2), selectedSceneId = scene1Id)
        assertEquals(scene2Id, afterDelete?.id)
        assertNull(IngestMicSelector.sceneOverrideMicId(afterDelete))

        // Import new scenes where previous selectedSceneId does not exist -> picks first enabled imported scene's override.
        val imported = SettingsScene(name = "Imported", enabled = true, overrideMic = true, micId = rtmpA.id)
        val afterImport = IngestMicSelector.effectiveScene(listOf(imported), selectedSceneId = scene1Id)
        assertEquals(rtmpA.id, IngestMicSelector.sceneOverrideMicId(afterImport))
    }

    @Test
    fun sceneOverrideFallsBackWhenTargetNotConnected() {
        val result = choose(
            mics = listOf(builtIn),
            currentId = builtIn.id,
            defaultMicId = builtIn.id,
            sceneOverrideMicId = rtmpA.id,
            reason = IngestMicSelector.Reason.SCENE_CHANGED,
        )
        assertEquals(builtIn, result.selected)
    }
}
