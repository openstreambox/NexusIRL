package io.github.mesmerize08.nexusirl.media.pipeline

/**
 * Hands camera targets to the coordinator in the order they were asked for. Whether two cameras
 * may run together is a slow question, so an unknown pair is asked on another thread; until the
 * answer is there the running cameras stay as they are. Only the newest target is ever applied: a
 * late answer for an older one is dropped.
 *
 * Call it on the owner thread; [runProbe] and [runOnOwner] switch between the two threads.
 */
internal class CameraTargetSubmitter(
    private val cachedPlan: (mainId: String, insetId: String, canvasSize: PixelSize) -> ConcurrentPairPlan?,
    private val computePlan: (mainId: String, insetId: String, canvasSize: PixelSize) -> ConcurrentPairPlan,
    private val runProbe: (() -> Unit) -> Unit,
    private val runOnOwner: (() -> Unit) -> Unit,
    private val apply: (target: CameraTarget, plan: ConcurrentPairPlan?, restart: Boolean) -> Unit,
) {
    private class Request(val target: CameraTarget, val restart: Boolean)

    /** The newest request while its probe runs. */
    private var waiting: Request? = null

    fun submit(target: CameraTarget, restart: Boolean = false) {
        val request = following(waiting, target, restart)
        waiting = null
        val mainId = target.mainCameraId
        val insetId = target.insetCameraId
        if (mainId == null || insetId == null || mainId == insetId) {
            apply(request.target, null, request.restart)
            return
        }
        val cached = cachedPlan(mainId, insetId, target.canvasSize)
        if (cached != null) {
            apply(request.target, cached, request.restart)
            return
        }
        waiting = request
        runProbe {
            val plan = computePlan(mainId, insetId, target.canvasSize)
            runOnOwner {
                if (waiting === request) {
                    waiting = null
                    apply(request.target, plan, request.restart)
                }
            }
        }
    }

    /** Drops a waiting request. */
    fun cancel() {
        waiting = null
    }

    /** What the replaced request [older] asked for beyond its cameras must not get lost with it. */
    private fun following(older: Request?, target: CameraTarget, restart: Boolean): Request {
        if (older == null) {
            return Request(target, restart)
        }
        val sameMain = older.target.mainCameraId == target.mainCameraId
        return Request(
            target.copy(
                forceMainReopen = target.forceMainReopen || (sameMain && older.target.forceMainReopen),
                retryLostMain = target.retryLostMain || (sameMain && older.target.retryLostMain),
            ),
            restart || older.restart,
        )
    }
}
