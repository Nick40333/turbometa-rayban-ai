package com.smartview.glassai.services.voice

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

data class VoiceActionOutcome(
    val commandId: String,
    val sessionId: String,
    val action: VoiceActionId,
    val phase: TrackingPhase,
    val resultSummary: String,
)

interface VoiceActionOutcomeBus {
    val outcomes: Flow<VoiceActionOutcome>
    fun publish(outcome: VoiceActionOutcome)
}

class BufferedVoiceActionOutcomeBus : VoiceActionOutcomeBus {
    private val channel = Channel<VoiceActionOutcome>(Channel.UNLIMITED)

    override val outcomes: Flow<VoiceActionOutcome> = channel.receiveAsFlow()

    override fun publish(outcome: VoiceActionOutcome) {
        check(channel.trySend(outcome).isSuccess) { "Voice action outcome channel is unavailable" }
    }
}

internal object ApplicationVoiceActionOutcomeBus : VoiceActionOutcomeBus by BufferedVoiceActionOutcomeBus()

internal object NoopVoiceActionOutcomeBus : VoiceActionOutcomeBus {
    override val outcomes: Flow<VoiceActionOutcome> = kotlinx.coroutines.flow.emptyFlow()
    override fun publish(outcome: VoiceActionOutcome) = Unit
}
