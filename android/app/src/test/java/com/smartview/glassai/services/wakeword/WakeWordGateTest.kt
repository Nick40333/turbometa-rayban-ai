package com.smartview.glassai.services.wakeword

import com.smartview.glassai.services.ZeroReadBackoff
import com.smartview.glassai.services.dispatchWakeWord
import com.smartview.glassai.services.isTerminalQuickVisionStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordGateTest {

    @Test
    fun `first detection acquires gate`() =
        assertTrue(WakeWordGate(10_000).tryAcquire(20_000))

    @Test
    fun `busy gate rejects another detection`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))
        assertFalse(gate.tryAcquire(31_000))
    }

    @Test
    fun `gate exposes whether a rejected detection is busy or debounced`() {
        val busyGate = WakeWordGate(10_000)
        assertEquals(WakeWordGateDecision.ACCEPTED, busyGate.tryAcquireWithDecision(20_000))
        assertEquals(WakeWordGateDecision.BUSY, busyGate.tryAcquireWithDecision(31_000))

        val debounceGate = WakeWordGate(10_000)
        assertEquals(WakeWordGateDecision.ACCEPTED, debounceGate.tryAcquireWithDecision(20_000))
        debounceGate.release()
        assertEquals(WakeWordGateDecision.DEBOUNCED, debounceGate.tryAcquireWithDecision(29_999))
    }

    @Test
    fun `release still honors debounce then allows later detection`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))
        gate.release()
        assertFalse(gate.tryAcquire(29_999))
        assertTrue(gate.tryAcquire(30_000))
    }

    @Test
    fun `finished Quick Vision completion releases gate after debounce`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))

        if (isTerminalQuickVisionStatus("finished")) gate.release()

        assertTrue(gate.tryAcquire(30_000))
    }

    @Test
    fun `error Quick Vision completion releases gate after debounce`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))

        if (isTerminalQuickVisionStatus("error")) gate.release()

        assertTrue(gate.tryAcquire(30_000))
    }

    @Test
    fun `Quick Vision dispatch failure releases gate after debounce`() {
        val gate = WakeWordGate(10_000)

        assertFalse(
            dispatchWakeWord(
                gate = gate,
                nowMs = 20_000,
                dispatch = { throw IllegalStateException("Quick Vision start failed") },
            ),
        )

        assertTrue(gate.tryAcquire(30_000))
    }

    @Test
    fun `zero audio reads use bounded backoff and reset after audio arrives`() {
        val backoff = ZeroReadBackoff(maxDelayMs = 64)

        assertEquals(1L, backoff.nextDelayMs())
        assertEquals(2L, backoff.nextDelayMs())
        repeat(10) { backoff.nextDelayMs() }
        assertEquals(64L, backoff.nextDelayMs())

        backoff.reset()
        assertEquals(1L, backoff.nextDelayMs())
    }
}
