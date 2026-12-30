package io.github.mesmerize08.nexusirl.media.pipeline

/**
 * Reopens a camera that was taken away or refused, once the system reports it free (upstream
 * resumes capture after an interruption; Camera2 only says the device is gone). A camera that
 * stays refused although it looks free is tried less and less often. GL thread only.
 *
 * [watch] starts and stops the system's availability reports, which begin with the cameras that
 * are free already. [reopen] starts one attempt; if that fails, [lost] is called again.
 */
internal class CameraRecovery(
    private val nowNanos: () -> Long,
    private val postDelayed: (delayMillis: Long, action: () -> Unit) -> Unit,
    private val watch: (Boolean) -> Unit,
    private val reopen: (cameraId: String) -> Unit,
) {
    /** The camera to reopen, or null when nothing is lost. */
    var lostId: String? = null
        private set
    private val free = HashSet<String>()
    private var lastAttemptNanos: Long? = null
    private var pauseNanos = MIN_PAUSE_NANOS
    private var attempted = false

    /** Set while a later attempt is posted; a new object makes the posted one stale. */
    private var posted: Any? = null

    fun lost(cameraId: String) {
        val watching = lostId != null
        lostId = cameraId
        if (!watching) {
            free.clear()
            watch(true)
        }
        tryReopen()
    }

    /** Another camera that closed can be what the lost one was waiting for, so any report counts. */
    fun available(cameraId: String) {
        free += cameraId
        tryReopen()
    }

    fun unavailable(cameraId: String) {
        free -= cameraId
    }

    /** The camera runs again or is not wanted any more. */
    fun stop() {
        posted = null
        pauseNanos = MIN_PAUSE_NANOS
        attempted = false
        if (lostId != null) {
            lostId = null
            watch(false)
        }
    }

    private fun tryReopen() {
        val cameraId = lostId ?: return
        if (cameraId !in free || posted != null) {
            return
        }
        val now = nowNanos()
        val waitNanos = lastAttemptNanos?.let { it + pauseNanos - now } ?: 0
        if (waitNanos > 0) {
            val ticket = Any()
            posted = ticket
            postDelayed(waitNanos / 1_000_000 + 1) {
                if (posted === ticket) {
                    posted = null
                    tryReopen()
                }
            }
            return
        }
        lastAttemptNanos = now
        if (attempted) {
            pauseNanos = minOf(pauseNanos * 2, MAX_PAUSE_NANOS)
        }
        attempted = true
        reopen(cameraId)
    }

    internal companion object {
        const val MIN_PAUSE_NANOS = 2_000_000_000L
        const val MAX_PAUSE_NANOS = 32_000_000_000L
    }
}
