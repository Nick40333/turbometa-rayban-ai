package com.smartview.glassai.services.voice

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceActionOutcomeBusTest {
    @Test
    fun `buffered bus preserves command outcomes published before collection`() = runBlocking {
        val bus = BufferedVoiceActionOutcomeBus()
        val outcomes = listOf(
            outcome(TrackingPhase.REQUESTED),
            outcome(TrackingPhase.STARTED),
            outcome(TrackingPhase.SUCCEEDED),
        )

        outcomes.forEach(bus::publish)
        val received = async { bus.outcomes.take(3).toList() }.await()

        assertEquals(outcomes, received)
    }

    private fun outcome(phase: TrackingPhase) = VoiceActionOutcome(
        commandId = "78d63a8c-e68f-48d0-acad-2bf62bd64bf6",
        sessionId = "s-word",
        action = VoiceActionId.WORD_LEARN,
        phase = phase,
        resultSummary = phase.name.lowercase(),
    )
}
