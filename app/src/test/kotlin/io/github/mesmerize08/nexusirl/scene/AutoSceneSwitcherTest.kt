package io.github.mesmerize08.nexusirl.scene

import io.github.mesmerize08.nexusirl.core.clock.FakeHostClock
import io.github.mesmerize08.nexusirl.settings.SceneCamera
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcher
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitcherScene
import io.github.mesmerize08.nexusirl.settings.SettingsAutoSceneSwitchers
import io.github.mesmerize08.nexusirl.settings.SettingsScene
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoSceneSwitcherTest {
    private val backScene = SettingsScene(
        id = UUID.fromString("00000000-0000-4000-8000-000000000001"),
        name = "Back",
        cameraPosition = "Back",
    )
    private val frontScene = SettingsScene(
        id = UUID.fromString("00000000-0000-4000-8000-000000000002"),
        name = "Front",
        cameraPosition = "Front",
    )
    private val noneScene = SettingsScene(
        id = UUID.fromString("00000000-0000-4000-8000-000000000003"),
        name = "None",
        cameraPosition = "None",
    )
    private val rtmpStreamId = UUID.fromString("00000000-0000-4000-8000-000000000010")
    private val rtmpScene = SettingsScene(
        id = UUID.fromString("00000000-0000-4000-8000-000000000004"),
        name = "ActionCam",
        cameraPosition = "RTMP",
        rtmpCameraId = rtmpStreamId,
    )
    private val rtmpStream2Id = UUID.fromString("00000000-0000-4000-8000-000000000011")
    private val rtmpScene2 = SettingsScene(
        id = UUID.fromString("00000000-0000-4000-8000-000000000005"),
        name = "Drone",
        cameraPosition = "RTMP",
        rtmpCameraId = rtmpStream2Id,
    )

    private inner class Harness(
        initialSwitchers: SettingsAutoSceneSwitchers = SettingsAutoSceneSwitchers(),
        initialScenes: List<SettingsScene> = listOf(backScene, frontScene, noneScene, rtmpScene, rtmpScene2),
        private val shuffleFn: (MutableList<UUID>) -> Unit = { it.shuffle() },
    ) {
        val clock = FakeHostClock(1_000_000_000L)
        var switchers = initialSwitchers
        var scenes = initialScenes
        val connectedRtmp = HashSet<UUID>()
        val selectedHistory = mutableListOf<Pair<Long, UUID>>()
        val logs = mutableListOf<String>()
        var currentSelected: UUID? = null

        val switcher = AutoSceneSwitcher(
            clock = clock,
            readSwitchers = { switchers },
            readScenes = { scenes },
            isSceneVideoSourceActive = { sceneId ->
                val scene = scenes.firstOrNull { it.enabled && it.id == sceneId }
                when (scene?.camera) {
                    SceneCamera.BACK, SceneCamera.FRONT, SceneCamera.NONE -> true
                    SceneCamera.RTMP -> scene.rtmpCameraId in connectedRtmp
                    null -> false
                }
            },
            selectScene = { id ->
                currentSelected = id
                selectedHistory += (clock.nanoTime() / 1_000_000_000L) to id
            },
            selectedSceneId = { currentSelected },
            shuffle = shuffleFn,
            log = { logs += it },
        )

        fun tickSeconds(count: Int = 1) {
            repeat(count) {
                clock.advanceMillis(1_000L)
                switcher.update()
            }
        }
    }

    @Test
    fun cyclesScenesInOrderWithConfiguredTimes() {
        val sw = SettingsAutoSceneSwitcher(
            name = "Loop",
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = noneScene.id, time = 10),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        h.switcher.setSwitcher(sw.id)

        // First tick selects entry 0 (Back, 5s) at t=2s.
        h.tickSeconds(1)
        assertEquals(listOf(2L to backScene.id), h.selectedHistory)

        // Stays on Back for 4 more seconds (t=3,4,5,6).
        h.tickSeconds(4)
        assertEquals(1, h.selectedHistory.size)

        // At t=7s (5s after t=2s), switches to None (10s).
        h.tickSeconds(1)
        assertEquals(7L to noneScene.id, h.selectedHistory.last())

        // Stays on None for 9 seconds, switches to Front at t=17s.
        h.tickSeconds(9)
        assertEquals(2, h.selectedHistory.size)
        h.tickSeconds(1)
        assertEquals(17L to frontScene.id, h.selectedHistory.last())

        // Wraps around back to Back at t=22s.
        h.tickSeconds(5)
        assertEquals(22L to backScene.id, h.selectedHistory.last())
    }

    @Test
    fun shuffleNeverRepeatsSameEntryTwiceInARowAcrossCycles() {
        val e1 = SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5)
        val e2 = SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5)
        val e3 = SettingsAutoSceneSwitcherScene(sceneId = noneScene.id, time = 5)
        val sw = SettingsAutoSceneSwitcher(name = "Shuffled", shuffle = true, scenes = listOf(e1, e2, e3))

        // Adversarial shuffle that always puts the previously played entry at the end (next to pop).
        var lastPlayedEntry: UUID? = null
        val h = Harness(
            initialSwitchers = SettingsAutoSceneSwitchers(switchers = listOf(sw)),
            shuffleFn = { list ->
                val target = lastPlayedEntry
                if (target != null && list.remove(target)) {
                    list.add(target) // Place at the end so popLast() would repeat it unless guarded.
                }
            },
        )
        h.switcher.setSwitcher(sw.id)

        val picked = mutableListOf<UUID>()
        repeat(12) {
            h.tickSeconds(if (it == 0) 1 else 5)
            val entryId = h.switcher.currentSwitcherSceneId!!
            picked += entryId
            lastPlayedEntry = entryId
        }
        assertEquals(12, picked.size)
        for (i in 1 until picked.size) {
            assertTrue(picked[i] != picked[i - 1], "Repeated entry at index $i: $picked")
        }
    }

    @Test
    fun skipsDisabledDeletedNullAndInactiveScenes() {
        val disabledScene = frontScene.copy(enabled = false)
        val deletedSceneId = UUID.randomUUID()
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = null, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = disabledScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = deletedSceneId, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
            ),
        )
        val h = Harness(
            initialSwitchers = SettingsAutoSceneSwitchers(switchers = listOf(sw)),
            initialScenes = listOf(backScene, disabledScene, rtmpScene),
        )
        h.switcher.setSwitcher(sw.id)

        // RTMP is offline: skips null, disabled, deleted and RTMP; picks Back.
        h.tickSeconds(1)
        assertEquals(listOf(2L to backScene.id), h.selectedHistory)

        // Connect RTMP: next cycle picks RTMP, then Back.
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds(5)
        assertEquals(7L to rtmpScene.id, h.selectedHistory.last())
        h.tickSeconds(5)
        assertEquals(12L to backScene.id, h.selectedHistory.last())
    }

    @Test
    fun disconnectOnUnrelatedCameraDoesNotSwitchWhenOnAirSceneIsActive() {
        // Guards against Moblin's bug where currentSwitcherSceneId (entry id) was passed to
        // isSceneVideoSourceActive(sceneId:), causing any disconnect call to force a switch.
        val entryBack = SettingsAutoSceneSwitcherScene(
            id = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
            sceneId = backScene.id,
            time = 30,
        )
        val entryFront = SettingsAutoSceneSwitcherScene(
            id = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"),
            sceneId = frontScene.id,
            time = 30,
        )
        val sw = SettingsAutoSceneSwitcher(scenes = listOf(entryBack, entryFront))
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        // Use a dedicated switcher with selectedSceneId = { null } to test the entry->sceneId lookup directly.
        val history = mutableListOf<UUID>()
        val directSwitcher = AutoSceneSwitcher(
            clock = h.clock,
            readSwitchers = { h.switchers },
            readScenes = { h.scenes },
            isSceneVideoSourceActive = { sceneId ->
                val scene = h.scenes.firstOrNull { it.enabled && it.id == sceneId }
                when (scene?.camera) {
                    SceneCamera.BACK, SceneCamera.FRONT, SceneCamera.NONE -> true
                    SceneCamera.RTMP -> scene.rtmpCameraId in h.connectedRtmp
                    null -> false
                }
            },
            selectScene = { history += it },
        )
        directSwitcher.setSwitcher(sw.id)
        h.clock.advanceMillis(1_000L)
        directSwitcher.update()
        assertEquals(listOf(backScene.id), history)
        assertEquals(entryBack.id, directSwitcher.currentSwitcherSceneId)

        // An unrelated camera disconnects while Back is on air: must NOT switch.
        directSwitcher.onVideoSourceDisconnected()
        assertEquals(listOf(backScene.id), history)
    }

    @Test
    fun disconnectOnActiveRtmpSceneLeavesImmediately() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 30),
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 15),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        h.connectedRtmp += rtmpStreamId
        h.switcher.setSwitcher(sw.id)

        h.tickSeconds(1)
        assertEquals(rtmpScene.id, h.currentSelected)

        // 2 seconds later (28 s before scheduled switch), RTMP disconnects -> leaves immediately.
        h.tickSeconds(2)
        assertEquals(rtmpScene.id, h.currentSelected)
        h.connectedRtmp -= rtmpStreamId
        h.switcher.onVideoSourceDisconnected()
        assertEquals(backScene.id, h.currentSelected)
        assertEquals(listOf(2L to rtmpScene.id, 4L to backScene.id), h.selectedHistory)
    }

    @Test
    fun noSceneAvailableStaysPutAndLogsOnlyOnce() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 5)),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        h.currentSelected = backScene.id
        h.switcher.setSwitcher(sw.id)

        h.tickSeconds(10)
        assertEquals(backScene.id, h.currentSelected)
        assertTrue(h.selectedHistory.isEmpty())
        assertEquals(listOf("No scene to auto switch to"), h.logs)

        // Once RTMP comes online, it switches and resets the log-once guard.
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds(1)
        assertEquals(rtmpScene.id, h.currentSelected)
        assertEquals(1, h.selectedHistory.size)

        // If RTMP disappears again, it logs once more on the next unavailable stretch.
        h.connectedRtmp -= rtmpStreamId
        h.switcher.onVideoSourceDisconnected()
        h.tickSeconds(5)
        assertEquals(2, h.logs.size)
    }

    @Test
    fun zeroOrNegativeImportedTimesDoNotCauseSwitchStorm() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 0),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = -10),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        h.switcher.setSwitcher(sw.id)

        // Rapid update calls within the same second must only switch once.
        repeat(20) {
            h.clock.advanceMillis(10L)
            h.switcher.update()
        }
        assertEquals(1, h.selectedHistory.size)
        assertEquals(backScene.id, h.currentSelected)

        // Holds for FALLBACK_TIME_SECONDS (5s) before switching to Front.
        h.tickSeconds(AutoSceneSwitcher.FALLBACK_TIME_SECONDS - 1)
        assertEquals(1, h.selectedHistory.size)
        h.tickSeconds(1)
        assertEquals(2, h.selectedHistory.size)
        assertEquals(frontScene.id, h.currentSelected)

        // Negative time also holds for FALLBACK_TIME_SECONDS.
        h.tickSeconds(AutoSceneSwitcher.FALLBACK_TIME_SECONDS - 1)
        assertEquals(2, h.selectedHistory.size)
        h.tickSeconds(1)
        assertEquals(3, h.selectedHistory.size)
        assertEquals(backScene.id, h.currentSelected)
    }

    @Test
    fun flappingCameraDoesNotCauseExtraJumps() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 10),
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 10),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switchers = listOf(sw)))
        h.switcher.setSwitcher(sw.id)

        // Starts on Back at t=2s (due at t=12s).
        h.tickSeconds(1)
        assertEquals(listOf(2L to backScene.id), h.selectedHistory)

        // RTMP flaps on/off every second while Back is on air: zero switches!
        for (i in 1..9) {
            if (i % 2 == 1) {
                h.connectedRtmp += rtmpStreamId
            } else {
                h.connectedRtmp -= rtmpStreamId
                h.switcher.onVideoSourceDisconnected()
            }
            h.tickSeconds(1)
        }
        assertEquals(1, h.selectedHistory.size)

        // At t=12s, RTMP is connected -> switches to RTMP.
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds(1)
        assertEquals(12L to rtmpScene.id, h.selectedHistory.last())

        // 1 s later RTMP drops -> leaves immediately for Back (due at t=23s).
        h.tickSeconds(1)
        h.connectedRtmp -= rtmpStreamId
        h.switcher.onVideoSourceDisconnected()
        assertEquals(13L to backScene.id, h.selectedHistory.last())

        // RTMP immediately returns and drops again for the next 9 seconds: stays calmly on Back!
        for (i in 1..9) {
            if (i % 2 == 1) {
                h.connectedRtmp += rtmpStreamId
            } else {
                h.connectedRtmp -= rtmpStreamId
                h.switcher.onVideoSourceDisconnected()
            }
            h.tickSeconds(1)
        }
        assertEquals(3, h.selectedHistory.size)
    }

    @Test
    fun appRestartWithSwitcherChosenStartsAutomatically() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        // Construct Harness with switcherId already saved in settings (simulates app restart).
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        assertEquals(sw.id, h.switcher.currentSwitcherId)

        h.tickSeconds(1)
        assertEquals(listOf(2L to backScene.id), h.selectedHistory)
        h.tickSeconds(5)
        assertEquals(7L to frontScene.id, h.selectedHistory.last())
    }

    @Test
    fun settingsChangedDeletedAndImportedWhileRunning() {
        val sw1 = SettingsAutoSceneSwitcher(
            name = "One",
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        val sw2 = SettingsAutoSceneSwitcher(
            name = "Two",
            scenes = listOf(SettingsAutoSceneSwitcherScene(sceneId = noneScene.id, time = 5)),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw1.id, switchers = listOf(sw1, sw2)))
        h.tickSeconds(1)
        assertEquals(backScene.id, h.currentSelected)

        // Turning off stops switching.
        h.switchers = h.switchers.copy(switcherId = null)
        h.switcher.onSettingsChanged()
        assertNull(h.switcher.currentSwitcherId)
        h.tickSeconds(10)
        assertEquals(1, h.selectedHistory.size)

        // Import replaces switchers and activates sw2.
        h.switchers = SettingsAutoSceneSwitchers(switcherId = sw2.id, switchers = listOf(sw2))
        h.switcher.onSettingsChanged(reset = true)
        h.tickSeconds(1)
        assertEquals(noneScene.id, h.currentSelected)

        // Deleting the chosen switcher clears switcherId and stops switching.
        h.switchers = SettingsAutoSceneSwitchers(switcherId = null, switchers = emptyList())
        h.switcher.onSettingsChanged()
        h.tickSeconds(10)
        assertEquals(2, h.selectedHistory.size)
    }

    @Test
    fun tickLifecycleAllowsBackgroundWhileLiveOrRecordingAndPausesWhenIdle() {
        val id = UUID.randomUUID()
        assertTrue(AutoSceneSwitcher.shouldTick(id, uiVisible = true, live = false, recording = false))
        assertTrue(AutoSceneSwitcher.shouldTick(id, uiVisible = false, live = true, recording = false))
        assertTrue(AutoSceneSwitcher.shouldTick(id, uiVisible = false, live = false, recording = true))
        assertEquals(false, AutoSceneSwitcher.shouldTick(id, uiVisible = false, live = false, recording = false))
        assertEquals(false, AutoSceneSwitcher.shouldTick(null, uiVisible = true, live = true, recording = true))
    }

    @Test
    fun removingPlayingEntryStillLeavesOnDisconnect() {
        val eRtmp = SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 300)
        val eBack = SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5)
        val sw = SettingsAutoSceneSwitcher(scenes = listOf(eRtmp, eBack))
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        assertEquals(rtmpScene.id, h.currentSelected)

        // Remove playing entry from switcher while RTMP is on air, then disconnect RTMP.
        h.switchers = SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw.copy(scenes = listOf(eBack))))
        h.switcher.onSettingsChanged()
        h.connectedRtmp.clear()
        h.switcher.onVideoSourceDisconnected()
        assertEquals(backScene.id, h.currentSelected)
    }

    @Test
    fun noReselectWhenOnlyOneSceneAvailable() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.tickSeconds(3600)
        assertEquals(1, h.selectedHistory.size)
    }

    @Test
    fun skipUnavailableBeforeTestingShuffleRepeat() {
        val a = SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5)
        val b = SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5)
        val c = SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 5)
        val sw = SettingsAutoSceneSwitcher(shuffle = true, scenes = listOf(a, b, c))
        var round = 0
        val h = Harness(
            initialSwitchers = SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)),
            shuffleFn = { q ->
                q.clear()
                q.addAll(if (round++ == 0) listOf(b.id, a.id, c.id) else listOf(a.id, b.id, c.id))
            },
        )
        h.tickSeconds()
        assertEquals(a.id, h.switcher.currentSwitcherSceneId)
        h.tickSeconds(5)
        assertEquals(b.id, h.switcher.currentSwitcherSceneId)
        h.tickSeconds(5)
        assertEquals(a.id, h.switcher.currentSwitcherSceneId)
    }

    @Test
    fun unrelatedPublishMustNotInterruptManualChoice() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 300),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.tickSeconds()
        assertEquals(backScene.id, h.currentSelected)
        // User manually picks offline RTMP camera while waiting for it; another camera publishes.
        h.currentSelected = rtmpScene.id
        h.connectedRtmp += rtmpStream2Id
        h.switcher.onVideoSourceDisconnected()
        assertEquals(rtmpScene.id, h.currentSelected)
    }

    @Test
    fun staleSelectionNotActive() {
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = UUID.randomUUID(), switchers = emptyList()))
        h.tickSeconds()
        assertNull(h.switcher.currentSwitcherId)
    }

    @Test
    fun appendDuringActiveSceneKeepsUpcomingOrder() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.tickSeconds()
        assertEquals(backScene.id, h.currentSelected)
        val updated = sw.copy(scenes = sw.scenes + SettingsAutoSceneSwitcherScene(sceneId = noneScene.id, time = 5))
        h.switchers = SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(updated))
        h.switcher.onSettingsChanged()
        h.tickSeconds(5)
        assertEquals(frontScene.id, h.currentSelected)
    }

    @Test
    fun differentScenesWithSamePhoneCameraStillSwitch() {
        val backWidgetScene = SettingsScene(
            id = UUID.fromString("00000000-0000-4000-8000-000000000009"),
            name = "BackWidget",
            cameraPosition = "Back",
        )
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5),
                SettingsAutoSceneSwitcherScene(sceneId = backWidgetScene.id, time = 5),
            ),
        )
        val h = Harness(
            initialSwitchers = SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)),
            initialScenes = listOf(backScene, backWidgetScene),
        )
        h.tickSeconds(1)
        assertEquals(backScene.id, h.currentSelected)
        h.tickSeconds(5)
        assertEquals(backWidgetScene.id, h.currentSelected)
        h.tickSeconds(5)
        assertEquals(backScene.id, h.currentSelected)
        assertEquals(3, h.selectedHistory.size)
    }

    @Test
    fun manualSelectionHoldsUntilOriginalDeadline() {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 10),
                SettingsAutoSceneSwitcherScene(sceneId = frontScene.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.tickSeconds()
        assertEquals(backScene.id, h.currentSelected)
        h.currentSelected = noneScene.id
        h.switcher.onSelectedSceneChanged(noneScene.id)
        h.switcher.onVideoSourceDisconnected()
        h.tickSeconds(9)
        assertEquals(noneScene.id, h.currentSelected)
        h.tickSeconds()
        assertEquals(frontScene.id, h.currentSelected)
    }

    @Test
    fun unknownSwitcherIdRejectedWithoutMutatingState() {
        val sw = SettingsAutoSceneSwitcher(scenes = listOf(SettingsAutoSceneSwitcherScene(sceneId = backScene.id, time = 5)))
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        assertEquals(sw.id, h.switcher.currentSwitcherId)
        assertEquals(false, h.switcher.setSwitcher(UUID.randomUUID()))
        assertEquals(sw.id, h.switcher.currentSwitcherId)
        assertEquals(true, h.switcher.setSwitcher(null))
        assertNull(h.switcher.currentSwitcherId)
        assertEquals(false, h.switcher.setSwitcher(UUID.randomUUID()))
        assertNull(h.switcher.currentSwitcherId)
    }

    @Test
    fun oneEntryKeepsWorkingAfterDisconnectAndReturn() {
        val sw = SettingsAutoSceneSwitcher(scenes = listOf(SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 5)))
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        h.connectedRtmp.clear()
        h.switcher.onVideoSourceDisconnected()
        h.tickSeconds(10)
        assertEquals(1, h.selectedHistory.size)
        assertEquals(1, h.logs.size)
        h.currentSelected = frontScene.id
        h.switcher.onSelectedSceneChanged(frontScene.id)
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        assertEquals(rtmpScene.id, h.currentSelected)
    }

    /** On the action camera for 300 s, with the drone as the only other entry and still offline. */
    private fun onActionCamWithoutABackup(): Harness {
        val sw = SettingsAutoSceneSwitcher(
            scenes = listOf(
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene.id, time = 300),
                SettingsAutoSceneSwitcherScene(sceneId = rtmpScene2.id, time = 5),
            ),
        )
        val h = Harness(SettingsAutoSceneSwitchers(switcherId = sw.id, switchers = listOf(sw)))
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        assertEquals(listOf(2L to rtmpScene.id), h.selectedHistory)
        return h
    }

    @Test
    fun lostSceneWithoutABackupIsLeftAsSoonAsAnotherSceneIsUsable() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(3)
        assertEquals(1, h.selectedHistory.size)
        assertEquals(1, h.logs.size)
        h.connectedRtmp += rtmpStream2Id
        h.tickSeconds()
        assertEquals(6L to rtmpScene2.id, h.selectedHistory.last())
        assertEquals(1, h.logs.size)
    }

    @Test
    fun disconnectEventWithoutABackupIsRetriedOnEveryTick() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.switcher.onVideoSourceDisconnected()
        h.switcher.onVideoSourceDisconnected()
        h.tickSeconds(3)
        assertEquals(1, h.selectedHistory.size)
        assertEquals(1, h.logs.size)
        h.connectedRtmp += rtmpStream2Id
        h.tickSeconds()
        assertEquals(6L to rtmpScene2.id, h.selectedHistory.last())
    }

    @Test
    fun recoveryOfALostSceneKeepsItsHoldTimeAndTheRound() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(3)
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        // Back on the camera: another usable scene does not cut its hold time (2 s + 300 s) short.
        h.connectedRtmp += rtmpStream2Id
        h.tickSeconds(295)
        assertEquals(1, h.selectedHistory.size)
        // Then the round goes on with the next entry; the failed attempts did not use it up.
        h.tickSeconds()
        assertEquals(302L to rtmpScene2.id, h.selectedHistory.last())
    }

    @Test
    fun everyLossWithoutABackupLogsOnce() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(5)
        assertEquals(1, h.logs.size)
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds(5)
        assertEquals(1, h.logs.size)
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(5)
        assertEquals(2, h.logs.size)
        h.connectedRtmp += rtmpStream2Id
        h.tickSeconds()
        assertEquals(rtmpScene2.id, h.currentSelected)
    }

    @Test
    fun manualChoiceOfAnOfflineCameraEndsTheRetries() {
        val h = onActionCamWithoutABackup()
        val offline = rtmpScene.copy(id = UUID.randomUUID(), name = "Helmet", rtmpCameraId = UUID.randomUUID())
        h.scenes += offline
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(3)
        h.currentSelected = offline.id
        h.switcher.onSelectedSceneChanged(offline.id)
        h.connectedRtmp += rtmpStream2Id
        h.switcher.onVideoSourceDisconnected()
        // Waits for the camera until the hold time that was running ends (2 s + 300 s).
        h.tickSeconds(296)
        assertEquals(offline.id, h.currentSelected)
        h.tickSeconds()
        assertEquals(rtmpScene2.id, h.currentSelected)
    }

    @Test
    fun selectingTheLostSceneAgainEndsTheRetries() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(3)
        h.switcher.onSceneSelected(rtmpScene.id)
        h.connectedRtmp += rtmpStream2Id
        h.tickSeconds(10)
        assertEquals(rtmpScene.id, h.currentSelected)
        // The camera came back and is lost once more: that is a new loss.
        h.connectedRtmp += rtmpStreamId
        h.tickSeconds()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds()
        assertEquals(rtmpScene2.id, h.currentSelected)
    }

    @Test
    fun switchingOffEndsTheRetries() {
        val h = onActionCamWithoutABackup()
        h.connectedRtmp -= rtmpStreamId
        h.tickSeconds(3)
        assertTrue(h.switcher.setSwitcher(null))
        h.connectedRtmp += rtmpStream2Id
        h.switcher.onVideoSourceDisconnected()
        h.tickSeconds(10)
        assertEquals(1, h.selectedHistory.size)
    }
}
