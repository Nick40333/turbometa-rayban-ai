package com.smartview.glassai.services.wakeword

class WakeWordGate(private val debounceMs: Long) {
    private var busy = false
    private var lastTriggerMs = Long.MIN_VALUE

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        if (busy) return false
        if (lastTriggerMs != Long.MIN_VALUE && nowMs - lastTriggerMs < debounceMs) return false

        busy = true
        lastTriggerMs = nowMs
        return true
    }

    @Synchronized
    fun release() {
        busy = false
    }
}
