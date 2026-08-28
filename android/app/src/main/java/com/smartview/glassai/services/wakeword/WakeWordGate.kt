package com.smartview.glassai.services.wakeword

enum class WakeWordGateDecision {
    ACCEPTED,
    BUSY,
    DEBOUNCED,
}

class WakeWordGate(private val debounceMs: Long) {
    private var busy = false
    private var lastTriggerMs = Long.MIN_VALUE

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean =
        tryAcquireWithDecision(nowMs) == WakeWordGateDecision.ACCEPTED

    @Synchronized
    fun tryAcquireWithDecision(nowMs: Long): WakeWordGateDecision {
        if (busy) return WakeWordGateDecision.BUSY
        if (lastTriggerMs != Long.MIN_VALUE && nowMs - lastTriggerMs < debounceMs) {
            return WakeWordGateDecision.DEBOUNCED
        }

        busy = true
        lastTriggerMs = nowMs
        return WakeWordGateDecision.ACCEPTED
    }

    @Synchronized
    fun release(): Boolean {
        if (!busy) return false
        busy = false
        return true
    }
}
