package com.smartview.glassai.services.voice

import com.smartview.glassai.alaya.AlayaConnectionState
import com.smartview.glassai.alaya.AlayaCredentials
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface VoiceSessionCapture {
    fun pauseForTts()
    fun resumeCommandCapture()
    fun finishCurrentCommand()
    fun close()
}

interface VoiceSessionTts {
    fun speak(text: String, onTerminal: () -> Unit)
    fun cancelCurrent()
    fun close()
}

class ManagedVoiceSessionTts(
    private val enqueue: (String, () -> Unit) -> String?,
    private val cancel: (String) -> Unit,
    private val destroy: () -> Unit,
) : VoiceSessionTts {
    private val activeUtterance = AtomicReference<String?>(null)
    private val closed = AtomicBoolean()

    override fun speak(text: String, onTerminal: () -> Unit) {
        if (closed.get()) {
            onTerminal()
            return
        }
        cancelCurrent()
        val terminalDelivered = AtomicBoolean()
        val terminal = {
            if (terminalDelivered.compareAndSet(false, true)) {
                activeUtterance.set(null)
                onTerminal()
            }
            Unit
        }
        val utteranceId = try {
            enqueue(text, terminal)
        } catch (_: RuntimeException) {
            null
        }
        if (utteranceId == null) {
            terminal()
            return
        }
        if (!terminalDelivered.get()) activeUtterance.set(utteranceId)
        if (terminalDelivered.get()) activeUtterance.compareAndSet(utteranceId, null)
    }

    override fun cancelCurrent() {
        activeUtterance.getAndSet(null)?.let(cancel)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeUtterance.set(null)
        runCatching(destroy)
    }
}

interface VoiceSessionTracker {
    suspend fun track(event: AlayaTrackingEvent)
    suspend fun replayPending()
    suspend fun replayPendingImmediately() = replayPending()
}

fun interface VoiceSessionActionDispatcher {
    fun dispatch(action: VoiceActionId, sessionId: String): VoiceActionDispatchReceipt
}

fun interface VoiceSessionGate {
    fun release()
}

interface VoiceSessionGateway {
    suspend fun connect()
    suspend fun close()
}

class CredentialRefreshingVoiceSessionGateway(
    private val credentials: () -> AlayaCredentials?,
    private val isReady: () -> Boolean = { false },
    private val connectWith: suspend (AlayaCredentials) -> Unit,
    private val closeWith: suspend () -> Unit,
) : VoiceSessionGateway {
    private val connectionMutex = Mutex()
    private var connectedCredentials: AlayaCredentials? = null

    override suspend fun connect() = connectionMutex.withLock {
        val snapshot = credentials() ?: error("Alaya credentials are unavailable")
        if (isReady() && connectedCredentials == snapshot) return@withLock
        connectWith(snapshot)
        connectedCredentials = snapshot
    }

    override suspend fun close() = connectionMutex.withLock {
        connectedCredentials = null
        closeWith()
    }
}

fun interface VoiceTrackingEventIdFactory {
    fun next(): String
}

object RandomVoiceTrackingEventIdFactory : VoiceTrackingEventIdFactory {
    override fun next(): String = UUID.randomUUID().toString()
}

/**
 * Owns one active wake-to-command session while keeping Android lifecycle and
 * platform singletons outside the state-machine boundary.
 */
class VoiceSessionRuntime(
    private val shortcutStore: VoiceShortcutStore,
    private val conversation: AlayaConversation,
    private val tracker: VoiceSessionTracker,
    private val dispatcher: VoiceSessionActionDispatcher,
    private val gateway: VoiceSessionGateway,
    private val capture: VoiceSessionCapture,
    private val tts: VoiceSessionTts,
    private val gate: VoiceSessionGate,
    private val actionOutcomes: VoiceActionOutcomeBus = NoopVoiceActionOutcomeBus,
    private val display: VoiceSessionDisplay = NoopVoiceSessionDisplay,
    workDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val eventId: VoiceTrackingEventIdFactory = RandomVoiceTrackingEventIdFactory,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val coordinator: VoiceSessionCoordinator = VoiceSessionCoordinator(),
) {
    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + workDispatcher)
    private val effectMutex = Mutex()
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val registry = AtomicReference(VoiceShortcutRegistry(emptyList()))
    private val outcomeTrackingChannel = Channel<VoiceActionOutcome>(Channel.UNLIMITED)

    private var timeoutJob: Job? = null
    private var connectJob: Job? = null
    private var conversationJob: Job? = null
    private var noSpeechRetries = 0
    private var gateHeld = false
    private var lastGatewayState: AlayaConnectionState? = null
    private var ttsInFlight = false
    private var terminalSpeechEndsSession = false
    private var activeActionCommandId: String? = null

    val state: VoiceSessionState
        get() = coordinator.state

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        scope.launch {
            shortcutStore.observe().collect { shortcuts ->
                registry.set(VoiceShortcutRegistry(shortcuts))
            }
        }
        scope.launch {
            actionOutcomes.outcomes.collect(::handleActionOutcome)
        }
        scope.launch {
            for (outcome in outcomeTrackingChannel) {
                try {
                    tracker.track(outcome.toTrackingEvent())
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                }
            }
        }
    }

    suspend fun onWake(sessionId: String) {
        effectMutex.withLock {
            if (closed.get() || coordinator.state != VoiceSessionState.IDLE) return
            gateHeld = true
            noSpeechRetries = 0
            applyEventLocked(VoiceSessionEvent.WakeAccepted(sessionId))
        }
    }

    suspend fun onCommand(text: String) {
        if (text.isBlank()) {
            onNoSpeech()
            return
        }
        effectMutex.withLock {
            if (closed.get()) return
            noSpeechRetries = 0
            applyEventLocked(
                VoiceSessionEvent.CommandRecognized(
                    text = text,
                    action = registry.get().resolve(text),
                ),
            )
        }
    }

    suspend fun onNoSpeech() {
        effectMutex.withLock {
            if (closed.get() || coordinator.state == VoiceSessionState.IDLE) return
            if (noSpeechRetries == 0) {
                noSpeechRetries = 1
                speakNoSpeechRetryLocked()
            } else {
                applyEventLocked(VoiceSessionEvent.TimeoutElapsed)
            }
        }
    }

    suspend fun onAsrUnavailable() {
        effectMutex.withLock {
            if (closed.get() || coordinator.state == VoiceSessionState.IDLE) return
            applyEventLocked(VoiceSessionEvent.AsrUnavailable)
        }
    }

    /** Ends any voice/TTS exchange before another feature is allowed to open AudioRecord. */
    suspend fun releaseAudioForLiveAi() {
        effectMutex.withLock {
            if (closed.get()) return
            when (coordinator.state) {
                VoiceSessionState.IDLE -> {
                    runCatching { tts.cancelCurrent() }
                    restoreWakeAudioLocked()
                }
                VoiceSessionState.ENDING -> endSessionLocked()
                else -> applyEventLocked(VoiceSessionEvent.TimeoutElapsed)
            }
        }
    }

    suspend fun onGatewayState(state: AlayaConnectionState) {
        effectMutex.withLock {
            if (closed.get()) return
            if (state == AlayaConnectionState.READY && lastGatewayState != AlayaConnectionState.READY) {
                launchReplay()
            }
            lastGatewayState = state
            when (state) {
                AlayaConnectionState.READY -> applyEventLocked(VoiceSessionEvent.GatewayReady)
                AlayaConnectionState.DISCONNECTED,
                AlayaConnectionState.FAILED,
                -> applyEventLocked(VoiceSessionEvent.GatewayFailed)
                AlayaConnectionState.CONNECTING,
                AlayaConnectionState.AUTHENTICATING,
                -> Unit
            }
        }
    }

    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        effectMutex.withLock {
            cancelTimeoutLocked()
            connectJob?.cancel()
            connectJob = null
            conversationJob?.cancel()
            conversationJob = null
            ttsInFlight = false
            terminalSpeechEndsSession = false
            activeActionCommandId = null
        }
        runCatching { supervisorJob.cancelAndJoin() }
        runCatching { tts.close() }
        runCatching { display.clear() }
        effectMutex.withLock { restoreWakeAudioLocked() }
        runCatching { gateway.close() }
        runCatching { capture.close() }
    }

    private suspend fun applyEventLocked(event: VoiceSessionEvent) {
        coordinator.onEvent(event).forEach { effect -> executeEffectLocked(effect) }
    }

    private suspend fun executeEffectLocked(effect: VoiceSessionEffect) {
        when (effect) {
            is VoiceSessionEffect.ConnectToAlaya -> connectAsync()
            is VoiceSessionEffect.StartCommandCapture -> {
                noSpeechRetries = 0
                capture.resumeCommandCapture()
            }
            is VoiceSessionEffect.SendToAlaya -> sendToAlayaAsync(effect)
            is VoiceSessionEffect.ExecuteShortcut -> executeShortcut(effect)
            is VoiceSessionEffect.Speak -> speak(effect.text)
            is VoiceSessionEffect.ScheduleTimeout -> scheduleTimeoutLocked(effect.delayMs)
            VoiceSessionEffect.CancelTimeout -> cancelTimeoutLocked()
            VoiceSessionEffect.EndSession -> endSessionLocked()
        }
    }

    private fun connectAsync() {
        connectJob?.cancel()
        connectJob = scope.launch {
            try {
                gateway.connect()
                onGatewayState(AlayaConnectionState.READY)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                onGatewayState(AlayaConnectionState.FAILED)
            }
        }
    }

    private fun sendToAlayaAsync(effect: VoiceSessionEffect.SendToAlaya) {
        conversationJob?.cancel()
        conversationJob = scope.launch {
            val streamedText = StringBuilder()
            try {
                conversation.send(effect.sessionId, effect.text).collect { event ->
                    when (event) {
                        is AlayaConversationEvent.Delta -> {
                            streamedText.append(event.text)
                            display.onDelta(event.text)
                        }
                        is AlayaConversationEvent.Completed -> {
                            val reply = event.fullText.ifBlank { streamedText.toString() }
                            display.onCompleted(reply)
                            dispatchEvent(VoiceSessionEvent.AlayaReplyCompleted(reply))
                        }
                        is AlayaConversationEvent.Failed -> {
                            display.clear()
                            dispatchEvent(VoiceSessionEvent.AlayaReplyFailed)
                        }
                    }
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                display.clear()
                dispatchEvent(VoiceSessionEvent.AlayaReplyFailed)
            }
        }
    }

    private suspend fun executeShortcut(effect: VoiceSessionEffect.ExecuteShortcut) {
        val receipt = try {
            dispatcher.dispatch(effect.action, effect.sessionId)
        } catch (error: RuntimeException) {
            null
        }
        if (receipt == null) {
            applyEventLocked(VoiceSessionEvent.ActionDeferred)
            return
        }
        activeActionCommandId = receipt.commandId
        receipt.initialOutcomes.forEach(actionOutcomes::publish)
        when (receipt.result) {
            DispatchResult.PendingUnlock -> applyEventLocked(VoiceSessionEvent.UnlockRequired)
            DispatchResult.ActivityLaunchRequested -> Unit
            DispatchResult.NotificationFallbackPublished,
            DispatchResult.NotificationPermissionDenied,
            DispatchResult.DeliveryPending,
            DispatchResult.NotificationFallbackFailed,
            DispatchResult.Expired,
            DispatchResult.NoPending,
            DispatchResult.Ignored,
            -> applyEventLocked(VoiceSessionEvent.ActionDeferred)
        }
    }

    private fun speak(text: String) {
        capture.pauseForTts()
        ttsInFlight = true
        terminalSpeechEndsSession = coordinator.state == VoiceSessionState.ENDING
        val terminalDelivered = AtomicBoolean()
        val terminal = {
            if (terminalDelivered.compareAndSet(false, true)) {
                scope.launch {
                    effectMutex.withLock {
                        ttsInFlight = false
                        display.clear()
                        val shouldEndSession = terminalSpeechEndsSession
                        terminalSpeechEndsSession = false
                        if (!closed.get() && shouldEndSession) {
                            endSessionLocked()
                        } else if (!closed.get()) {
                            applyEventLocked(VoiceSessionEvent.TtsCompleted)
                        }
                    }
                }
            }
            Unit
        }
        try {
            if (text.isBlank()) terminal() else tts.speak(text, terminal)
        } catch (_: RuntimeException) {
            terminal()
        }
    }

    private fun speakNoSpeechRetryLocked() {
        capture.pauseForTts()
        ttsInFlight = true
        terminalSpeechEndsSession = false
        val terminalDelivered = AtomicBoolean()
        val terminal = {
            if (terminalDelivered.compareAndSet(false, true)) {
                scope.launch {
                    effectMutex.withLock {
                        ttsInFlight = false
                        if (
                            !closed.get() &&
                            noSpeechRetries == 1 &&
                            coordinator.state !in setOf(VoiceSessionState.IDLE, VoiceSessionState.ENDING)
                        ) {
                            capture.resumeCommandCapture()
                        }
                    }
                }
            }
            Unit
        }
        try {
            tts.speak(NO_SPEECH_MESSAGE, terminal)
        } catch (_: RuntimeException) {
            terminal()
        }
    }

    private fun scheduleTimeoutLocked(delayMs: Long) {
        cancelTimeoutLocked()
        timeoutJob = scope.launch {
            delay(delayMs)
            dispatchEvent(VoiceSessionEvent.TimeoutElapsed)
        }
    }

    private fun cancelTimeoutLocked() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    private suspend fun endSessionLocked() {
        if (ttsInFlight && terminalSpeechEndsSession) return
        cancelTimeoutLocked()
        connectJob?.cancel()
        connectJob = null
        conversationJob?.cancel()
        conversationJob = null
        ttsInFlight = false
        terminalSpeechEndsSession = false
        activeActionCommandId = null
        runCatching { display.clear() }
        runCatching { tts.cancelCurrent() }
        restoreWakeAudioLocked()
        applyEventLocked(VoiceSessionEvent.CleanupCompleted)
    }

    private fun restoreWakeAudioLocked() {
        runCatching { capture.finishCurrentCommand() }
        if (gateHeld) {
            gateHeld = false
            runCatching { gate.release() }
        }
    }

    private suspend fun handleActionOutcome(outcome: VoiceActionOutcome) {
        outcomeTrackingChannel.send(outcome)
        if (
            outcome.phase in terminalTrackingPhases &&
            outcome.commandId == activeActionCommandId
        ) {
            dispatchEvent(VoiceSessionEvent.ActionCompleted)
        }
    }

    private fun VoiceActionOutcome.toTrackingEvent(): AlayaTrackingEvent = AlayaTrackingEvent(
        eventId = eventId.next(),
        sessionId = sessionId,
        actionId = action,
        phase = phase,
        timestampEpochMs = nowEpochMs(),
        resultSummary = resultSummary,
        commandId = commandId,
    )

    private fun launchReplay() {
        scope.launch {
            try {
                tracker.replayPendingImmediately()
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
            }
        }
    }

    private fun dispatchEventAsync(event: VoiceSessionEvent) {
        scope.launch { dispatchEvent(event) }
    }

    private suspend fun dispatchEvent(event: VoiceSessionEvent) {
        effectMutex.withLock {
            if (!closed.get()) applyEventLocked(event)
        }
    }

    private companion object {
        const val NO_SPEECH_MESSAGE = "没有听清"
        val terminalTrackingPhases = setOf(
            TrackingPhase.SUCCEEDED,
            TrackingPhase.FAILED,
            TrackingPhase.CANCELLED,
        )
    }
}
