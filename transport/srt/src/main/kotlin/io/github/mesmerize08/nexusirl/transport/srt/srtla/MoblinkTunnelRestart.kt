package io.github.mesmerize08.nexusirl.transport.srt.srtla

import io.github.mesmerize08.nexusirl.core.clock.Cancellable
import io.github.mesmerize08.nexusirl.core.clock.SerialExecutor
import java.util.UUID

/**
 * Per-relay wait before asking a Moblink relay for a new tunnel after its SRTLA path fails.
 * Starts at [INITIAL_DELAY_NANOS] (matching ordinary UDP link reopens) and doubles up to
 * [MAX_DELAY_NANOS] so a relay whose own internet is gone does not get a request storm; resets
 * once the path has carried data again. Confined to [executor].
 */
internal class MoblinkTunnelRestart(
    private val executor: SerialExecutor,
    private val onRestart: (relayId: UUID, failedHost: String, failedPort: Int) -> Unit,
    private val initialDelayNanos: Long = INITIAL_DELAY_NANOS,
    private val maxDelayNanos: Long = MAX_DELAY_NANOS,
) {
    private class Entry(var nextDelayNanos: Long) {
        var timer: Cancellable? = null

        /** Where the failed tunnel was, so a restart cannot hit a newer one. */
        var failedHost = ""
        var failedPort = 0

        /** Failed while switched off in connection priorities; restart if enabled again. */
        var deferredWhileDisabled = false
    }

    private val entries = HashMap<UUID, Entry>()

    /** A relay's path failed; schedule a tunnel restart unless it is switched off. */
    fun onPathFailed(relayId: UUID, host: String, port: Int, enabled: Boolean) {
        val entry = entries.getOrPut(relayId) { Entry(initialDelayNanos) }
        entry.failedHost = host
        entry.failedPort = port
        entry.timer?.cancel()
        entry.timer = null
        if (!enabled) {
            entry.deferredWhileDisabled = true
            return
        }
        entry.deferredWhileDisabled = false
        scheduleRestart(relayId, entry)
    }

    /** A new tunnel for [relayId] was added; any pending retry for an older one is obsolete. */
    fun onTunnelAdded(relayId: UUID) {
        val entry = entries[relayId] ?: return
        entry.timer?.cancel()
        entry.timer = null
        entry.deferredWhileDisabled = false
    }

    /** The relay's path carried data again; reset the wait for future failures. */
    fun onDataCarried(relayId: UUID) {
        val entry = entries[relayId] ?: return
        entry.nextDelayNanos = initialDelayNanos
    }

    /**
     * A tunnel for [relayId] was removed (relay went away, or our own restart cleared the old
     * tunnel). Cancels any waiting retry without resetting the backoff for an in-progress restart.
     */
    fun onTunnelRemoved(relayId: UUID) {
        val entry = entries[relayId] ?: return
        entry.timer?.cancel()
        entry.timer = null
        entry.deferredWhileDisabled = false
    }

    /** Connection priorities changed: cancel waiting tries for disabled relays, resume re-enabled ones. */
    fun onPrioritiesChanged(isEnabled: (UUID) -> Boolean) {
        for ((relayId, entry) in entries) {
            if (!isEnabled(relayId)) {
                if (entry.timer != null) {
                    entry.timer?.cancel()
                    entry.timer = null
                    entry.deferredWhileDisabled = true
                }
            } else if (entry.deferredWhileDisabled) {
                entry.deferredWhileDisabled = false
                scheduleRestart(relayId, entry)
            }
        }
    }

    /** Stream stopped: cancel every waiting retry and drop all state. */
    fun stop() {
        for (entry in entries.values) {
            entry.timer?.cancel()
        }
        entries.clear()
    }

    private fun scheduleRestart(relayId: UUID, entry: Entry) {
        val delay = entry.nextDelayNanos
        entry.timer = executor.schedule(delay) {
            entry.timer = null
            entry.nextDelayNanos = (delay * 2).coerceAtMost(maxDelayNanos)
            onRestart(relayId, entry.failedHost, entry.failedPort)
        }
    }

    companion object {
        const val INITIAL_DELAY_NANOS = 500_000_000L
        const val MAX_DELAY_NANOS = 10_000_000_000L
    }
}
