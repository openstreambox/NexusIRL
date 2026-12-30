package io.github.mesmerize08.nexusirl.media.pipeline

import android.hardware.camera2.CameraAccessException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CameraReleaseGateTest {
    private val events = mutableListOf<String>()
    private val gate = CameraReleaseGate(
        startGuard = { events += "guard" },
        onGone = { events += "gone" },
        onIdle = { events += "idle" },
    )

    private fun release(name: String = "released") = gate.release { events += name }

    @Test
    fun lostCameraIsReleasedOnlyAfterItClosed() {
        gate.openRequested()
        assertTrue(gate.opened())
        // Disconnected, failed or not configured: told to close, but not closed yet.
        gate.closeRequested()
        release()
        assertEquals(listOf("guard"), events)
        gate.closed()
        assertEquals(listOf("guard", "gone", "idle", "released"), events)
    }

    @Test
    fun cameraReleasedWhileOpeningIsClosedFirst() {
        gate.openRequested()
        release()
        assertFalse(gate.opened(), "the late camera must be closed at once")
        assertEquals(listOf("guard"), events)
        gate.closed()
        assertEquals(listOf("guard", "gone", "idle", "released"), events)
    }

    @Test
    fun missingAnswerEndsTheWaitAndTheLateCameraIsStillClosed() {
        gate.openRequested()
        release()
        gate.timedOut()
        assertEquals(listOf("guard", "gone", "released"), events)
        assertFalse(gate.opened())
        gate.closed()
        assertEquals(listOf("guard", "gone", "released", "idle"), events)
    }

    @Test
    fun missingCloseEndsTheWait() {
        gate.openRequested()
        gate.opened()
        gate.closeRequested()
        release()
        gate.timedOut()
        assertEquals(listOf("guard", "gone", "idle", "released"), events)
    }

    @Test
    fun everyReleaseIsAnswered() {
        gate.openRequested()
        gate.opened()
        gate.closeRequested()
        release("first")
        release("second")
        gate.closed()
        release("third")
        assertEquals(listOf("guard", "gone", "idle", "first", "second", "third"), events)
    }

    @Test
    fun refusedOpenHoldsNothing() {
        gate.openRequested()
        gate.openRefused()
        release()
        assertEquals(listOf("gone", "idle", "released"), events)
    }

    @Test
    fun outputsAreFreedOnlyAfterTheLastCameraIsGone() {
        val other = CameraReleaseGate(startGuard = {}, onGone = { events += "other gone" }, onIdle = {})
        gate.openRequested()
        other.openRequested()
        assertTrue(other.opened())
        other.closeRequested()
        releaseAllThen(listOf(gate, other), { item, onReleased -> item.release(onReleased) }) { events += "outputs freed" }
        other.closed()
        assertFalse("outputs freed" in events)
        gate.opened()
        gate.closed()
        assertEquals(listOf("guard", "other gone", "gone", "idle", "outputs freed"), events)
    }

    @Test
    fun withoutCamerasTheOutputsAreFreedAtOnce() {
        releaseAllThen(emptyList<CameraReleaseGate>(), { _, _ -> }) { events += "outputs freed" }
        assertEquals(listOf("outputs freed"), events)
    }

    @Test
    fun onlyBusyCamerasAreWorthAnotherTry() {
        assertTrue(isTemporaryCameraRefusal(CameraAccessException.CAMERA_IN_USE))
        assertTrue(isTemporaryCameraRefusal(CameraAccessException.MAX_CAMERAS_IN_USE))
        assertTrue(isTemporaryCameraRefusal(CameraAccessException.CAMERA_DISCONNECTED))
        assertFalse(isTemporaryCameraRefusal(CameraAccessException.CAMERA_DISABLED))
        assertFalse(isTemporaryCameraRefusal(CameraAccessException.CAMERA_ERROR))
    }
}
