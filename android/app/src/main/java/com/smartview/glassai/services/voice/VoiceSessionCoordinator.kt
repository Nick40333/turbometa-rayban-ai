package com.smartview.glassai.services.voice

/**
 * Pure voice-session reducer. Callers perform the returned effects and feed their
 * completions back through [onEvent]. It deliberately has no Android or timer dependency.
 */
class VoiceSessionCoordinator {
    var state: VoiceSessionState = VoiceSessionState.IDLE
        private set

    private var sessionId: String? = null
    private var pendingAlayaText: String? = null
    private var alayaRequestInFlight = false
    private var pendingShortcut: VoiceActionId? = null

    fun onEvent(event: VoiceSessionEvent): List<VoiceSessionEffect> = when (event) {
        is VoiceSessionEvent.WakeAccepted -> acceptWake(event)
        VoiceSessionEvent.GatewayReady -> gatewayReady()
        VoiceSessionEvent.GatewayFailed -> gatewayFailed()
        is VoiceSessionEvent.CommandRecognized -> commandRecognized(event)
        is VoiceSessionEvent.AlayaReplyCompleted -> replyCompleted(event)
        VoiceSessionEvent.AlayaReplyFailed -> alayaReplyFailed()
        VoiceSessionEvent.TtsCompleted -> ttsCompleted()
        VoiceSessionEvent.TimeoutElapsed -> timeoutElapsed()
        VoiceSessionEvent.UnlockRequired -> unlockRequired()
        VoiceSessionEvent.UnlockGranted -> unlockGranted()
        VoiceSessionEvent.ActionCompleted -> actionCompleted()
        VoiceSessionEvent.ActionDeferred -> actionDeferred()
        VoiceSessionEvent.AsrUnavailable -> asrUnavailable()
        VoiceSessionEvent.CleanupCompleted -> cleanupCompleted()
    }

    private fun acceptWake(event: VoiceSessionEvent.WakeAccepted): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.IDLE) return emptyList()

        sessionId = event.sessionId
        state = VoiceSessionState.CONNECTING_ALAYA
        return listOf(
            VoiceSessionEffect.ConnectToAlaya(event.sessionId),
            VoiceSessionEffect.ScheduleTimeout(SESSION_TIMEOUT_MS),
        )
    }

    private fun gatewayReady(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.CONNECTING_ALAYA) return emptyList()
        val activeSessionId = sessionId ?: return emptyList()
        val text = pendingAlayaText
        return if (text == null) {
            state = VoiceSessionState.WAITING_COMMAND
            listOf(VoiceSessionEffect.StartCommandCapture(activeSessionId))
        } else if (!alayaRequestInFlight) {
            alayaRequestInFlight = true
            state = VoiceSessionState.ALAYA_DIALOG_RESPONDING
            listOf(VoiceSessionEffect.SendToAlaya(activeSessionId, text))
        } else {
            emptyList()
        }
    }

    private fun gatewayFailed(): List<VoiceSessionEffect> = when {
        state == VoiceSessionState.CONNECTING_ALAYA && pendingAlayaText == null -> {
            state = VoiceSessionState.WAITING_COMMAND
            sessionId?.let { listOf(VoiceSessionEffect.StartCommandCapture(it)) } ?: emptyList()
        }

        state == VoiceSessionState.CONNECTING_ALAYA && pendingAlayaText != null && !alayaRequestInFlight ->
            endAlayaUnavailable()

        state == VoiceSessionState.ALAYA_DIALOG_RESPONDING && alayaRequestInFlight -> endAlayaUnavailable()

        else -> emptyList()
    }

    private fun commandRecognized(
        event: VoiceSessionEvent.CommandRecognized,
    ): List<VoiceSessionEffect> {
        if (state !in commandListeningStates || event.text.isBlank()) return emptyList()
        val activeSessionId = sessionId ?: return emptyList()

        if (normalizeVoicePhrase(event.text) in exitPhrases) return endSession()

        return if (event.action == null) {
            pendingAlayaText = event.text
            alayaRequestInFlight = true
            state = VoiceSessionState.ALAYA_DIALOG_RESPONDING
            listOf(
                VoiceSessionEffect.SendToAlaya(activeSessionId, event.text),
                VoiceSessionEffect.CancelTimeout,
                VoiceSessionEffect.ScheduleTimeout(SESSION_TIMEOUT_MS),
            )
        } else {
            pendingShortcut = event.action
            state = VoiceSessionState.EXECUTING_SHORTCUT
            listOf(
                VoiceSessionEffect.ExecuteShortcut(activeSessionId, event.action),
                VoiceSessionEffect.CancelTimeout,
                VoiceSessionEffect.ScheduleTimeout(SESSION_TIMEOUT_MS),
            )
        }
    }

    private fun replyCompleted(
        event: VoiceSessionEvent.AlayaReplyCompleted,
    ): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.ALAYA_DIALOG_RESPONDING || !alayaRequestInFlight) return emptyList()

        pendingAlayaText = null
        alayaRequestInFlight = false
        state = VoiceSessionState.ALAYA_DIALOG_SPEAKING
        return listOf(
            VoiceSessionEffect.Speak(event.text),
            VoiceSessionEffect.CancelTimeout,
            VoiceSessionEffect.ScheduleTimeout(SESSION_TIMEOUT_MS),
        )
    }

    private fun alayaReplyFailed(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.ALAYA_DIALOG_RESPONDING || !alayaRequestInFlight) return emptyList()
        return endAlayaUnavailable()
    }

    private fun endAlayaUnavailable(): List<VoiceSessionEffect> {
        state = VoiceSessionState.ENDING
        return listOf(
            VoiceSessionEffect.CancelTimeout,
            VoiceSessionEffect.Speak(ALAYA_UNAVAILABLE_MESSAGE),
            VoiceSessionEffect.EndSession,
        )
    }

    private fun ttsCompleted(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.ALAYA_DIALOG_SPEAKING) return emptyList()
        val activeSessionId = sessionId ?: return emptyList()
        state = VoiceSessionState.ALAYA_DIALOG_LISTENING
        return listOf(VoiceSessionEffect.StartCommandCapture(activeSessionId))
    }

    private fun timeoutElapsed(): List<VoiceSessionEffect> = when (state) {
        VoiceSessionState.IDLE,
        VoiceSessionState.ENDING,
        -> emptyList()

        else -> endSession()
    }

    private fun unlockRequired(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.EXECUTING_SHORTCUT || pendingShortcut == null) return emptyList()
        state = VoiceSessionState.WAITING_FOR_UNLOCK
        return listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.Speak(UNLOCK_REQUIRED_MESSAGE))
    }

    private fun unlockGranted(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.WAITING_FOR_UNLOCK) return emptyList()
        val activeSessionId = sessionId ?: return emptyList()
        val action = pendingShortcut ?: return emptyList()
        state = VoiceSessionState.EXECUTING_SHORTCUT
        return listOf(VoiceSessionEffect.ExecuteShortcut(activeSessionId, action))
    }

    private fun actionCompleted(): List<VoiceSessionEffect> {
        if (state !in setOf(VoiceSessionState.EXECUTING_SHORTCUT, VoiceSessionState.WAITING_FOR_UNLOCK)) {
            return emptyList()
        }
        return endSession()
    }

    private fun actionDeferred(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.EXECUTING_SHORTCUT) return emptyList()
        return endSession()
    }

    private fun asrUnavailable(): List<VoiceSessionEffect> {
        if (state == VoiceSessionState.IDLE || state == VoiceSessionState.ENDING) return emptyList()
        state = VoiceSessionState.ENDING
        return listOf(
            VoiceSessionEffect.CancelTimeout,
            VoiceSessionEffect.Speak(ASR_UNAVAILABLE_MESSAGE),
            VoiceSessionEffect.EndSession,
        )
    }

    private fun endSession(): List<VoiceSessionEffect> {
        state = VoiceSessionState.ENDING
        return listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession)
    }

    private fun cleanupCompleted(): List<VoiceSessionEffect> {
        if (state != VoiceSessionState.ENDING) return emptyList()
        state = VoiceSessionState.IDLE
        sessionId = null
        pendingAlayaText = null
        alayaRequestInFlight = false
        pendingShortcut = null
        return emptyList()
    }

    private companion object {
        const val SESSION_TIMEOUT_MS = 30_000L
        const val ALAYA_UNAVAILABLE_MESSAGE = "Alaya 暂时无法连接"
        const val UNLOCK_REQUIRED_MESSAGE = "请先解锁手机"
        const val ASR_UNAVAILABLE_MESSAGE = "语音识别暂不可用"
        val exitPhrases = setOf("退出", "结束")
        val commandListeningStates = setOf(
            VoiceSessionState.CONNECTING_ALAYA,
            VoiceSessionState.WAITING_COMMAND,
            VoiceSessionState.ALAYA_DIALOG_LISTENING,
        )
    }
}

enum class VoiceSessionState {
    IDLE,
    CONNECTING_ALAYA,
    WAITING_COMMAND,
    ALAYA_DIALOG_LISTENING,
    ALAYA_DIALOG_RESPONDING,
    ALAYA_DIALOG_SPEAKING,
    EXECUTING_SHORTCUT,
    WAITING_FOR_UNLOCK,
    ENDING,
}

sealed interface VoiceSessionEvent {
    data class WakeAccepted(val sessionId: String) : VoiceSessionEvent
    data object GatewayReady : VoiceSessionEvent
    data object GatewayFailed : VoiceSessionEvent
    data class CommandRecognized(val text: String, val action: VoiceActionId?) : VoiceSessionEvent
    data class AlayaReplyCompleted(val text: String) : VoiceSessionEvent
    data object AlayaReplyFailed : VoiceSessionEvent
    data object TtsCompleted : VoiceSessionEvent
    data object TimeoutElapsed : VoiceSessionEvent
    data object UnlockRequired : VoiceSessionEvent
    data object UnlockGranted : VoiceSessionEvent
    data object ActionCompleted : VoiceSessionEvent
    data object ActionDeferred : VoiceSessionEvent
    data object AsrUnavailable : VoiceSessionEvent
    data object CleanupCompleted : VoiceSessionEvent
}

sealed interface VoiceSessionEffect {
    data class ConnectToAlaya(val sessionId: String) : VoiceSessionEffect
    data class StartCommandCapture(val sessionId: String) : VoiceSessionEffect
    data class SendToAlaya(val sessionId: String, val text: String) : VoiceSessionEffect
    data class ExecuteShortcut(val sessionId: String, val action: VoiceActionId) : VoiceSessionEffect
    data class Speak(val text: String) : VoiceSessionEffect
    data class ScheduleTimeout(val delayMs: Long) : VoiceSessionEffect
    data object CancelTimeout : VoiceSessionEffect
    data object EndSession : VoiceSessionEffect
}
