package com.smartview.glassai.services.tts

import java.util.concurrent.atomic.AtomicReference

enum class TtsUtteranceOutcome {
    DONE,
    ERROR,
    TIMEOUT,
    ENQUEUE_ERROR,
    CANCELLED,
}

class TtsUtteranceCompletion {
    private val completed = AtomicReference<TtsUtteranceOutcome?>(null)

    val outcome: TtsUtteranceOutcome?
        get() = completed.get()

    fun tryComplete(outcome: TtsUtteranceOutcome): Boolean =
        completed.compareAndSet(null, outcome)
}
