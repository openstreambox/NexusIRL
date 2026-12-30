package io.github.mesmerize08.nexusirl.media.pipeline

import android.hardware.camera2.CameraAccessException

/**
 * Knows whether one camera is really gone, so that nothing opens its replacement or frees its
 * output too early. A device that was lost, refused or failed to configure is still held until its
 * close callback, exactly like one that is closed on purpose.
 *
 * Use it on the camera thread only. [startGuard] must call [timedOut] a while later, so a callback
 * that never comes cannot hold a camera switch forever. [onGone] runs once, before the release
 * callbacks; [onIdle] runs when no callback is expected any more and the thread may end.
 */
internal class CameraReleaseGate(private val startGuard: () -> Unit, private val onGone: () -> Unit, private val onIdle: () -> Unit) {
    private var opening = false
    private var closing = false
    private var gone = false
    private val waiting = ArrayList<() -> Unit>()

    /** The camera was let go: nothing may be started on it any more. */
    val releasing: Boolean
        get() = gone || waiting.isNotEmpty()

    fun openRequested() {
        opening = true
    }

    /** The open was refused outright: there never was a device to close. */
    fun openRefused() {
        opening = false
        settle()
    }

    /** The device opened. False when it was let go meanwhile: the caller closes it at once. */
    fun opened(): Boolean {
        opening = false
        if (!releasing) {
            return true
        }
        closing = true
        return false
    }

    /** The device was told to close, whatever the reason; [closed] follows. */
    fun closeRequested() {
        opening = false
        closing = true
    }

    fun closed() {
        opening = false
        closing = false
        settle()
    }

    /** Calls [onReleased] once the camera is gone, at once if it already is. */
    fun release(onReleased: () -> Unit) {
        if (gone) {
            onReleased()
            return
        }
        val first = waiting.isEmpty()
        waiting += onReleased
        if (!opening && !closing) {
            settle()
        } else if (first) {
            startGuard()
        }
    }

    /** The guard ran out. A camera that opens after this is still closed, see [opened]. */
    fun timedOut() {
        if (waiting.isNotEmpty()) {
            closing = false
            finish()
        }
    }

    private fun settle() {
        if (opening || closing) {
            return
        }
        if (gone) {
            onIdle()
        } else if (waiting.isNotEmpty()) {
            finish()
        }
    }

    private fun finish() {
        gone = true
        onGone()
        if (!opening) {
            onIdle()
        }
        val callbacks = waiting.toList()
        waiting.clear()
        callbacks.forEach { it() }
    }
}

/**
 * Whether a refused open is worth another try once the camera is reported free. A camera that is
 * still closing elsewhere is refused with one of these; a missing permission or a device policy
 * stays until the user changes it.
 */
internal fun isTemporaryCameraRefusal(reason: Int): Boolean = when (reason) {
    CameraAccessException.CAMERA_IN_USE,
    CameraAccessException.MAX_CAMERAS_IN_USE,
    CameraAccessException.CAMERA_DISCONNECTED,
    -> true
    else -> false
}

/**
 * Lets go of all [items] at the same time and runs [onDone] after the last one, at once when there
 * are none. [release] must report on the caller's thread.
 */
internal fun <T> releaseAllThen(items: Collection<T>, release: (item: T, onReleased: () -> Unit) -> Unit, onDone: () -> Unit) {
    var left = items.size
    if (left == 0) {
        onDone()
        return
    }
    items.toList().forEach { item ->
        release(item) {
            left--
            if (left == 0) {
                onDone()
            }
        }
    }
}
