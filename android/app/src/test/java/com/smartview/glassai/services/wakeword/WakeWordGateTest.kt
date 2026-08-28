package com.smartview.glassai.services.wakeword

import com.smartview.glassai.services.isTerminalQuickVisionStatus
import org.junit.Assert.assertFalse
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
}
