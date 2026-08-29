package com.smartview.glassai.services.wakeword

import com.smartview.glassai.services.dispatchWakeWord
import com.smartview.glassai.services.releaseWakeWordGateForTerminalStatus
import com.smartview.glassai.services.shouldPauseWakeAudioForQuickVisionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordRuntimeObservabilityTest {

    @Test
    fun `wake audio remains paused until quick vision finishes speaking`() {
        assertTrue(shouldPauseWakeAudioForQuickVisionStatus("started"))
        assertTrue(shouldPauseWakeAudioForQuickVisionStatus("streaming"))
        assertTrue(shouldPauseWakeAudioForQuickVisionStatus("analyzing"))
        assertTrue(shouldPauseWakeAudioForQuickVisionStatus("complete"))
        assertFalse(shouldPauseWakeAudioForQuickVisionStatus("finished"))
        assertFalse(shouldPauseWakeAudioForQuickVisionStatus("error"))
    }

    @Test
    fun `accepted dispatch reports accepted decision and success`() {
        val gate = WakeWordGate(10_000)
        val decisions = mutableListOf<WakeWordGateDecision>()
        var dispatches = 0
        var successes = 0

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_000,
            dispatch = { dispatches++ },
            onGateDecision = decisions::add,
            onSuccess = { successes++ },
        )

        assertTrue(dispatched)
        assertEquals(listOf(WakeWordGateDecision.ACCEPTED), decisions)
        assertEquals(1, dispatches)
        assertEquals(1, successes)
    }

    @Test
    fun `busy rejection reports decision without dispatch`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))
        val decisions = mutableListOf<WakeWordGateDecision>()
        var dispatches = 0

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_001,
            dispatch = { dispatches++ },
            onGateDecision = decisions::add,
        )

        assertFalse(dispatched)
        assertEquals(listOf(WakeWordGateDecision.BUSY), decisions)
        assertEquals(0, dispatches)
    }

    @Test
    fun `dispatch failure reports failure and releases the gate`() {
        val gate = WakeWordGate(10_000)
        val failures = mutableListOf<String>()

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_000,
            dispatch = { throw IllegalStateException("start failed") },
            onFailure = { failures += it.message.orEmpty() },
        )

        assertFalse(dispatched)
        assertEquals(listOf("start failed"), failures)
        assertEquals(WakeWordGateDecision.DEBOUNCED, gate.tryAcquireWithDecision(20_001))
    }

    @Test
    fun `terminal status reports one actual busy to idle release`() {
        val gate = WakeWordGate(10_000)
        val releases = mutableListOf<String>()
        assertTrue(gate.tryAcquire(20_000))

        assertTrue(releaseWakeWordGateForTerminalStatus(gate, "finished", releases::add))
        assertFalse(releaseWakeWordGateForTerminalStatus(gate, "finished", releases::add))

        assertEquals(listOf("finished"), releases)
    }

    @Test
    fun `duplicate and unrelated terminal statuses do not report a release`() {
        val gate = WakeWordGate(10_000)
        val releases = mutableListOf<String>()

        assertFalse(releaseWakeWordGateForTerminalStatus(gate, "finished", releases::add))
        assertFalse(releaseWakeWordGateForTerminalStatus(gate, "error", releases::add))
        assertFalse(releaseWakeWordGateForTerminalStatus(gate, "complete", releases::add))

        assertEquals(emptyList<String>(), releases)
    }
}
