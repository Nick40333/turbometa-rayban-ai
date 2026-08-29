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
}

fun interface VoiceSessionActionDispatcher {
    fun dispatch(action: VoiceActionId, sessionId: String): DispatchResult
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

    private var timeoutJob: Job? = null
    private var connectJob: Job? = null
    private var conversationJob: Job? = null
    private var noSpeechRetries = 0
    private var gateHeld = false
    private var lastGatewayState: AlayaConnectionState? = null
    private var ttsInFlight = false
    private var terminalSpeechEndsSession = false

    val state: VoiceSessionState
        get() = coordinator.state

    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        scope.launch {
            shortcutStore.observe().collect { shortcuts ->
                registry.set(VoiceShortcutRegistry(shortcuts))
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
                capture.resumeCommandCapture()
            } else {
                applyEventLocked(VoiceSessionEvent.TimeoutElapsed)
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
        }
        runCatching { supervisorJob.cancelAndJoin() }
        runCatching { tts.close() }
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
                        is AlayaConversationEvent.Delta -> streamedText.append(event.text)
                        is AlayaConversationEvent.Completed -> {
                            val reply = event.fullText.ifBlank { streamedText.toString() }
                            dispatchEvent(VoiceSessionEvent.AlayaReplyCompleted(reply))
                        }
                        is AlayaConversationEvent.Failed -> {
                            dispatchEvent(VoiceSessionEvent.AlayaReplyFailed)
                        }
                    }
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                dispatchEvent(VoiceSessionEvent.AlayaReplyFailed)
            }
        }
    }

    private fun executeShortcut(effect: VoiceSessionEffect.ExecuteShortcut) {
        val result = try {
            dispatcher.dispatch(effect.action, effect.sessionId)
        } catch (error: RuntimeException) {
            null
        }
        val events = trackingEventsFor(effect, result)
        scope.launch {
            events.forEach { trackingEvent ->
                try {
                    tracker.track(trackingEvent)
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                }
            }
        }
        val terminal = if (result == DispatchResult.ActivityLaunchRequested) {
            VoiceSessionEvent.ActionCompleted
        } else {
            VoiceSessionEvent.TimeoutElapsed
        }
        dispatchEventAsync(terminal)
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

    private fun trackingEventsFor(
        effect: VoiceSessionEffect.ExecuteShortcut,
        result: DispatchResult?,
    ): List<AlayaTrackingEvent> {
        val phases = when (result) {
            DispatchResult.ActivityLaunchRequested -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.STARTED to "activity_launch_requested",
            )
            DispatchResult.NotificationFallbackPublished -> listOf(
                TrackingPhase.REQUESTED to "pending_notification_fallback",
            )
            DispatchResult.PendingUnlock -> listOf(
                TrackingPhase.REQUESTED to "pending_unlock",
            )
            DispatchResult.NotificationPermissionDenied -> listOf(
                TrackingPhase.REQUESTED to "pending_notification_permission_denied",
            )
            DispatchResult.DeliveryPending -> listOf(
                TrackingPhase.REQUESTED to "pending_delivery",
            )
            DispatchResult.NotificationFallbackFailed -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.FAILED to "notification_fallback_failed",
            )
            DispatchResult.Expired -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.FAILED to "expired",
            )
            DispatchResult.NoPending -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.FAILED to "no_pending_action",
            )
            DispatchResult.Ignored -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.FAILED to "ignored",
            )
            null -> listOf(
                TrackingPhase.REQUESTED to "requested",
                TrackingPhase.FAILED to "dispatch_exception",
            )
        }
        return phases.map { (phase, summary) ->
            AlayaTrackingEvent(
                eventId = eventId.next(),
                sessionId = effect.sessionId,
                actionId = effect.action,
                phase = phase,
                timestampEpochMs = nowEpochMs(),
                resultSummary = summary,
            )
        }
    }

    private fun launchReplay() {
        scope.launch {
            try {
                tracker.replayPending()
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
}
