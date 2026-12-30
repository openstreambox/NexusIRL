package io.github.mesmerize08.nexusirl.stream

/** The stream log line for a status change, or null when nothing worth a line changed. */
internal fun stateLogLine(old: StreamStatus, new: StreamStatus): String? {
    // Every failed attempt counts, also when it fails like the one before.
    val failedAgain = new.reconnects > old.reconnects
    if (new.state == old.state && new.detail == old.detail && new.thermal == old.thermal && !failedAgain) {
        return null
    }
    val count = if (failedAgain) "reconnects=${new.reconnects} " else ""
    return "State ${new.state} thermal=${new.thermal} $count${new.detail}".trimEnd()
}
