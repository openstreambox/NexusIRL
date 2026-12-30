package io.github.mesmerize08.nexusirl.stream

import kotlin.test.Test
import kotlin.test.assertEquals

class StateLogLineTest {
    private val waiting = StreamStatus(state = StreamState.RECONNECTING, reconnects = 1, detail = "SRT error: connect timer expired")

    @Test
    fun everyFailedAttemptHasALine() {
        assertEquals(
            "State RECONNECTING thermal=NORMAL reconnects=2 SRT error: connect timer expired",
            stateLogLine(waiting, waiting.copy(reconnects = 2)),
        )
    }

    @Test
    fun nothingNewHasNoLine() {
        assertEquals(null, stateLogLine(waiting, waiting.copy(fps = 30, sentBytes = 5)))
        assertEquals("State LIVE thermal=NORMAL", stateLogLine(waiting, waiting.copy(state = StreamState.LIVE, detail = "")))
    }
}
