package io.github.mesmerize08.nexusirl.media.pipeline

/**
 * The one main camera the user wants, from the moment it is picked. Which camera happens to run,
 * close or open meanwhile never changes it, so every path that opens a camera ends on the last
 * pick. GL thread only.
 */
internal class CameraSelection {
    /** Null until a camera was picked or the phone's default is known. */
    var wantedId: String? = null
        private set

    /** Sets the camera to go for without asking whether that changes anything. */
    fun want(cameraId: String?) {
        wantedId = cameraId
    }

    /**
     * The user picked [cameraId]. Returns whether the picture has to change for it: another
     * camera, the same one again with [force], or the one that was lost ([lostId]).
     */
    fun pick(cameraId: String, force: Boolean, lostId: String?): Boolean {
        val changed = force || cameraId != wantedId || cameraId == lostId
        wantedId = cameraId
        return changed
    }
}
