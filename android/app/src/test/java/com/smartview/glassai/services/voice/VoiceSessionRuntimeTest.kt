package com.smartview.glassai.services.voice

import com.smartview.glassai.alaya.AlayaConnectionState
import com.smartview.glassai.alaya.GatewayDisconnected
import com.smartview.glassai.alaya.GatewayRequestTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionRuntimeTest {
    @Test
    fun `shortcut dispatch does not wait for tracker`() = runBlocking {
        val fixture = readyFixture()
        val releaseRequested = CompletableDeferred<Unit>()
        fixture.tracker.blockFirstSend = releaseRequested

        fixture.runtime.onCommand("拍照识别")

        assertEquals(listOf(VoiceActionId.QUICK_VISION), fixture.dispatcher.actions)
        assertEquals(listOf(TrackingPhase.REQUESTED), fixture.tracker.queuedPhases)

        releaseRequested.complete(Unit)
        listOf(TrackingPhase.STARTED, TrackingPhase.SUCCEEDED).forEach { phase ->
            fixture.outcomes.publish(
                VoiceActionOutcome(
                    commandId = fixture.dispatcher.lastCommandId,
                    sessionId = "session-1",
                    action = VoiceActionId.QUICK_VISION,
                    phase = phase,
                    resultSummary = phase.name.lowercase(),
                ),
            )
        }
        yield()
        assertEquals(
            listOf(TrackingPhase.REQUESTED, TrackingPhase.STARTED, TrackingPhase.SUCCEEDED),
            fixture.tracker.queuedPhases,
        )
        fixture.runtime.close()
    }

    @Test
    fun `unknown command speaks streamed Alaya reply then rearms listening`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("你", "好")

        fixture.runtime.onCommand("今天怎么样")
        yield()
        fixture.tts.completeCurrent()
        yield()

        assertEquals(listOf("你好"), fixture.tts.spokenTexts)
        assertEquals(listOf("resume", "pause", "resume"), fixture.capture.transitions)
        fixture.runtime.close()
    }

    @Test
    fun `Alaya deltas update session display and TTS terminal clears it`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("你", "好")

        fixture.runtime.onCommand("今天怎么样")
        yield()

        assertEquals(listOf("你", "好"), fixture.display.deltas)
        assertEquals(listOf("你好"), fixture.display.completedTexts)
        assertEquals(0, fixture.display.clearCalls)

        fixture.tts.completeCurrent()
        yield()

        assertEquals(1, fixture.display.clearCalls)
        fixture.runtime.close()
    }

    @Test
    fun `tts pauses microphone until utterance terminal`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("完成")

        fixture.runtime.onCommand("帮我总结")
        yield()
        assertTrue(fixture.capture.ttsPaused)

        fixture.tts.completeCurrent()
        yield()

        assertFalse(fixture.capture.ttsPaused)
        assertEquals(listOf("resume", "pause", "resume"), fixture.capture.transitions)
        fixture.runtime.close()
    }

    @Test
    fun `tts error terminal also resumes microphone`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("完成")

        fixture.runtime.onCommand("帮我总结")
        yield()
        fixture.tts.failCurrent()
        yield()

        assertFalse(fixture.capture.ttsPaused)
        assertEquals(listOf("resume", "pause", "resume"), fixture.capture.transitions)
        fixture.runtime.close()
    }

    @Test
    fun `Alaya terminal failure prompt holds audio until TTS terminal then releases session`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.failReplies()

        fixture.runtime.onCommand("需要联网的问题")
        repeat(4) { yield() }

        assertEquals(listOf("Alaya 暂时无法连接"), fixture.tts.spokenTexts)
        assertTrue(fixture.capture.ttsPaused)
        assertEquals(VoiceSessionState.ENDING, fixture.runtime.state)
        assertEquals(0, fixture.gate.releaseCount)

        fixture.tts.completeCurrent()
        yield()

        assertFalse(fixture.capture.ttsPaused)
        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        fixture.runtime.close()
    }

    @Test
    fun `adapter owned disconnect retry is not repeated by runtime or coordinator`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.failAfterOwnedDisconnectRetry()
        val connectsBeforeCommand = fixture.gateway.connectCalls

        fixture.runtime.onCommand("需要联网的问题")
        repeat(6) { yield() }

        assertEquals(1, fixture.conversation.sendInvocations)
        assertEquals(2, fixture.conversation.chatSendCount)
        assertEquals(1, fixture.conversation.reconnectCount)
        assertEquals(connectsBeforeCommand, fixture.gateway.connectCalls)
        fixture.runtime.close()
    }

    @Test
    fun `conversation timeout ends directly without reconnect or resend`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.failWith(GatewayRequestTimeout("chat.send"))
        val connectsBeforeCommand = fixture.gateway.connectCalls

        fixture.runtime.onCommand("超时的问题")
        repeat(6) { yield() }

        assertEquals(1, fixture.conversation.sendInvocations)
        assertEquals(1, fixture.conversation.chatSendCount)
        assertEquals(0, fixture.conversation.reconnectCount)
        assertEquals(connectsBeforeCommand, fixture.gateway.connectCalls)
        fixture.runtime.close()
    }

    @Test
    fun `gateway recovery triggers tracking replay`() = runBlocking {
        val fixture = fixture()
        fixture.runtime.start()

        fixture.runtime.onGatewayState(AlayaConnectionState.READY)
        yield()

        assertEquals(1, fixture.tracker.replayCalls)
        fixture.runtime.close()
    }

    @Test
    fun `no speech retries once then ends and releases gate`() = runBlocking {
        val fixture = readyFixture()

        fixture.runtime.onNoSpeech()

        assertEquals(listOf("没有听清"), fixture.tts.spokenTexts)
        assertTrue(fixture.capture.ttsPaused)
        fixture.tts.completeCurrent()
        yield()

        fixture.runtime.onNoSpeech()

        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        assertEquals(2, fixture.capture.resumeCount)
        fixture.runtime.close()
    }

    @Test
    fun `ASR unavailable prompts then ends session releases gate and restores wake capture`() = runBlocking {
        val fixture = readyFixture()

        fixture.runtime.onAsrUnavailable()

        assertEquals(listOf("语音识别暂不可用"), fixture.tts.spokenTexts)
        assertEquals(VoiceSessionState.ENDING, fixture.runtime.state)
        assertEquals(0, fixture.gate.releaseCount)

        fixture.tts.completeCurrent()
        yield()

        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        assertEquals(1, fixture.capture.finishCount)
        fixture.runtime.close()
    }

    @Test
    fun `shortcut registry snapshot follows store updates`() = runBlocking {
        val fixture = readyFixture()
        fixture.store.shortcuts.value = listOf(
            VoiceShortcut("开始吃饭", VoiceActionId.LEAN_EAT),
        )
        yield()

        fixture.runtime.onCommand("开始吃饭")

        assertEquals(listOf(VoiceActionId.LEAN_EAT), fixture.dispatcher.actions)
        fixture.runtime.close()
    }

    @Test
    fun `close clears audio state gate and owned resources`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("还在说")
        fixture.runtime.onCommand("说句话")
        yield()
        assertTrue(fixture.capture.ttsPaused)

        fixture.runtime.close()

        assertFalse(fixture.capture.ttsPaused)
        assertEquals(1, fixture.capture.closeCalls)
        assertEquals(1, fixture.tts.closeCalls)
        assertEquals(1, fixture.gateway.closeCalls)
        assertEquals(1, fixture.gate.releaseCount)
    }

    @Test
    fun `Live AI audio takeover cancels voice TTS before releasing wake capture`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("还在说")
        fixture.runtime.onCommand("说句话")
        yield()
        assertTrue(fixture.capture.ttsPaused)

        fixture.runtime.releaseAudioForLiveAi()

        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.tts.cancelCalls)
        assertEquals(1, fixture.capture.finishCount)
        assertEquals(1, fixture.gate.releaseCount)
        fixture.runtime.close()
    }

    @Test
    fun `notification fallback stays pending and is never tracked as started`() = runBlocking {
        val fixture = readyFixture()
        fixture.dispatcher.result = DispatchResult.NotificationFallbackPublished

        fixture.runtime.onCommand("拍照识别")
        yield()

        assertEquals(listOf(TrackingPhase.REQUESTED), fixture.tracker.queuedPhases)
        assertEquals(listOf("pending_notification_fallback"), fixture.tracker.resultSummaries)
        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        fixture.runtime.close()
    }

    @Test
    fun `locked dispatch holds session pending and is never tracked as started`() = runBlocking {
        val fixture = readyFixture()
        fixture.dispatcher.result = DispatchResult.PendingUnlock

        fixture.runtime.onCommand("拍照识别")
        yield()

        assertEquals(listOf(TrackingPhase.REQUESTED), fixture.tracker.queuedPhases)
        assertEquals(listOf("pending_unlock"), fixture.tracker.resultSummaries)
        assertEquals(VoiceSessionState.WAITING_FOR_UNLOCK, fixture.runtime.state)
        assertEquals(0, fixture.gate.releaseCount)
        fixture.runtime.close()
    }

    @Test
    fun `pending unlock waits for command outcome instead of becoming timeout`() = runBlocking {
        val fixture = readyFixture()
        fixture.dispatcher.result = DispatchResult.PendingUnlock

        fixture.runtime.onCommand("单词学习")
        yield()

        assertEquals(VoiceSessionState.WAITING_FOR_UNLOCK, fixture.runtime.state)
        assertEquals(0, fixture.gate.releaseCount)

        fixture.outcomes.publish(
            VoiceActionOutcome(
                commandId = fixture.dispatcher.lastCommandId,
                sessionId = "session-1",
                action = VoiceActionId.WORD_LEARN,
                phase = TrackingPhase.SUCCEEDED,
                resultSummary = "navigation_succeeded",
            ),
        )
        repeat(3) { yield() }

        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        fixture.runtime.close()
    }

    @Test
    fun `WordLearn outcome phases share command id and are handed to tracker`() = runBlocking {
        val fixture = readyFixture()
        fixture.runtime.onCommand("单词学习")
        yield()
        val commandId = fixture.dispatcher.lastCommandId

        listOf(TrackingPhase.STARTED, TrackingPhase.SUCCEEDED).forEach { phase ->
            fixture.outcomes.publish(
                VoiceActionOutcome(
                    commandId = commandId,
                    sessionId = "session-1",
                    action = VoiceActionId.WORD_LEARN,
                    phase = phase,
                    resultSummary = phase.name.lowercase(),
                ),
            )
        }
        repeat(4) { yield() }

        assertEquals(
            listOf(TrackingPhase.REQUESTED, TrackingPhase.STARTED, TrackingPhase.SUCCEEDED),
            fixture.tracker.queuedPhases,
        )
        assertTrue(fixture.tracker.commandIds.all { it == commandId })
        fixture.runtime.close()
    }

    @Test
    fun `failed dispatch is tracked requested then failed in one child`() = runBlocking {
        val fixture = readyFixture()
        fixture.dispatcher.result = DispatchResult.NotificationFallbackFailed

        fixture.runtime.onCommand("拍照识别")
        yield()

        assertEquals(
            listOf(TrackingPhase.REQUESTED, TrackingPhase.FAILED),
            fixture.tracker.queuedPhases,
        )
        assertEquals(
            listOf("requested", "notification_fallback_failed"),
            fixture.tracker.resultSummaries,
        )
        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        fixture.runtime.close()
    }

    @Test
    fun `expired dispatch is tracked requested then failed`() = runBlocking {
        val fixture = readyFixture()
        fixture.dispatcher.result = DispatchResult.Expired

        fixture.runtime.onCommand("拍照识别")
        yield()

        assertEquals(
            listOf(TrackingPhase.REQUESTED, TrackingPhase.FAILED),
            fixture.tracker.queuedPhases,
        )
        assertEquals(listOf("requested", "expired"), fixture.tracker.resultSummaries)
        fixture.runtime.close()
    }

    @Test
    fun `close isolates failures and still releases every owned resource`() = runBlocking {
        val fixture = readyFixture()
        fixture.tts.throwOnCancel = true
        fixture.tts.throwOnClose = true
        fixture.capture.throwOnFinish = true
        fixture.capture.throwOnClose = true
        fixture.gateway.throwOnClose = true
        fixture.gate.throwOnRelease = true

        val result = runCatching { fixture.runtime.close() }

        assertTrue(result.isSuccess)
        assertEquals(0, fixture.tts.cancelCalls)
        assertEquals(1, fixture.tts.closeCalls)
        assertEquals(1, fixture.capture.finishCount)
        assertEquals(1, fixture.capture.closeCalls)
        assertEquals(1, fixture.gateway.closeCalls)
        assertEquals(1, fixture.gate.releaseCount)
    }

    @Test
    fun `managed TTS reports an unavailable enqueue as terminal`() {
        var terminals = 0
        val tts = ManagedVoiceSessionTts(
            enqueue = { _, _ -> null },
            cancel = {},
            destroy = {},
        )

        tts.speak("你好") { terminals++ }

        assertEquals(1, terminals)
    }

    @Test
    fun `managed TTS does not retain an utterance that completes synchronously`() {
        val cancellations = mutableListOf<String>()
        val tts = ManagedVoiceSessionTts(
            enqueue = { _, terminal ->
                terminal()
                "utterance-1"
            },
            cancel = cancellations::add,
            destroy = {},
        )

        tts.speak("你好") {}
        tts.cancelCurrent()

        assertTrue(cancellations.isEmpty())
    }

    @Test
    fun `managed TTS close delegates pending teardown to coordinator destroy exactly once`() {
        val cancellations = mutableListOf<String>()
        var destroys = 0
        val tts = ManagedVoiceSessionTts(
            enqueue = { _, _ -> "utterance-1" },
            cancel = cancellations::add,
            destroy = { destroys++ },
        )

        tts.speak("你好") {}
        tts.close()
        tts.close()

        assertTrue(cancellations.isEmpty())
        assertEquals(1, destroys)
    }

    private suspend fun readyFixture(): Fixture = fixture().also { fixture ->
        fixture.runtime.start()
        yield()
        fixture.runtime.onWake("session-1")
        fixture.runtime.onGatewayState(AlayaConnectionState.READY)
        yield()
    }

    private fun fixture(
        dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): Fixture {
        val store = FakeShortcutStore()
        val conversation = FakeConversation()
        val capture = FakeCapture()
        val tts = FakeTts()
        val tracker = FakeTracker()
        val actionDispatcher = FakeDispatcher()
        val outcomes = BufferedVoiceActionOutcomeBus()
        val display = FakeDisplay()
        val gate = FakeGate()
        val gateway = FakeGateway()
        val runtime = VoiceSessionRuntime(
            shortcutStore = store,
            conversation = conversation,
            tracker = tracker,
            dispatcher = actionDispatcher,
            gateway = gateway,
            capture = capture,
            tts = tts,
            gate = gate,
            actionOutcomes = outcomes,
            display = display,
            workDispatcher = dispatcher,
            eventId = object : VoiceTrackingEventIdFactory {
                private var next = 0
                override fun next(): String = "event-${++next}"
            },
            nowEpochMs = { 123L },
        )
        return Fixture(runtime, store, conversation, capture, tts, tracker, actionDispatcher, gate, gateway, outcomes, display)
    }

    private data class Fixture(
        val runtime: VoiceSessionRuntime,
        val store: FakeShortcutStore,
        val conversation: FakeConversation,
        val capture: FakeCapture,
        val tts: FakeTts,
        val tracker: FakeTracker,
        val dispatcher: FakeDispatcher,
        val gate: FakeGate,
        val gateway: FakeGateway,
        val outcomes: VoiceActionOutcomeBus,
        val display: FakeDisplay,
    )

    private class FakeShortcutStore : VoiceShortcutStore {
        val shortcuts = MutableStateFlow<List<VoiceShortcut>>(emptyList())
        override fun observe(): Flow<List<VoiceShortcut>> = shortcuts
        override suspend fun save(phrase: String, action: VoiceActionId) = Unit
        override suspend fun delete(phrase: String) = Unit
    }

    private class FakeConversation : AlayaConversation {
        private var parts: List<String> = emptyList()
        private var failure: Throwable? = null
        private var ownedDisconnectRetry = false
        var sendInvocations = 0
        var chatSendCount = 0
        var reconnectCount = 0

        fun replyWith(vararg parts: String) {
            this.parts = parts.toList()
            failure = null
            ownedDisconnectRetry = false
        }

        fun failReplies() {
            failWith(IllegalStateException("offline"))
        }

        fun failWith(error: Throwable) {
            failure = error
            ownedDisconnectRetry = false
        }

        fun failAfterOwnedDisconnectRetry() {
            failure = GatewayDisconnected()
            ownedDisconnectRetry = true
        }

        override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = flow {
            sendInvocations++
            chatSendCount++
            if (ownedDisconnectRetry) {
                reconnectCount++
                chatSendCount++
            }
            failure?.let {
                emit(AlayaConversationEvent.Failed(it))
                return@flow
            }
            parts.forEach { emit(AlayaConversationEvent.Delta(it)) }
            emit(AlayaConversationEvent.Completed(parts.joinToString(separator = "")))
        }

        override suspend fun sendTrackingPrompt(eventId: String, prompt: String) = Unit
    }

    private class FakeCapture : VoiceSessionCapture {
        val transitions = mutableListOf<String>()
        var resumeCount = 0
        var finishCount = 0
        var ttsPaused = false
        var closeCalls = 0
        var throwOnFinish = false
        var throwOnClose = false

        override fun resumeCommandCapture() {
            transitions += "resume"
            resumeCount++
            ttsPaused = false
        }

        override fun pauseForTts() {
            transitions += "pause"
            ttsPaused = true
        }

        override fun finishCurrentCommand() {
            transitions += "finish"
            finishCount++
            ttsPaused = false
            if (throwOnFinish) error("finish failed")
        }

        override fun close() {
            closeCalls++
            if (throwOnClose) error("capture close failed")
        }
    }

    private class FakeTts : VoiceSessionTts {
        val spokenTexts = mutableListOf<String>()
        var closeCalls = 0
        var cancelCalls = 0
        var throwOnCancel = false
        var throwOnClose = false
        private var terminal: (() -> Unit)? = null

        override fun speak(text: String, onTerminal: () -> Unit) {
            spokenTexts += text
            terminal = onTerminal
        }

        override fun cancelCurrent() {
            cancelCalls++
            terminal = null
            if (throwOnCancel) error("tts cancel failed")
        }

        override fun close() {
            closeCalls++
            terminal = null
            if (throwOnClose) error("tts close failed")
        }

        fun completeCurrent() {
            terminal?.also { terminal = null }?.invoke()
        }

        fun failCurrent() = completeCurrent()
    }

    private class FakeTracker : VoiceSessionTracker {
        val queuedPhases = mutableListOf<TrackingPhase>()
        val resultSummaries = mutableListOf<String>()
        val commandIds = mutableListOf<String?>()
        var replayCalls = 0
        var blockFirstSend: CompletableDeferred<Unit>? = null

        override suspend fun track(event: AlayaTrackingEvent) {
            queuedPhases += event.phase
            resultSummaries += event.resultSummary
            commandIds += event.commandId
            if (queuedPhases.size == 1) blockFirstSend?.await()
        }

        override suspend fun replayPending() {
            replayCalls++
        }
    }

    private class FakeDispatcher : VoiceSessionActionDispatcher {
        val actions = mutableListOf<VoiceActionId>()
        var result = DispatchResult.ActivityLaunchRequested
        var lastCommandId = "78d63a8c-e68f-48d0-acad-2bf62bd64bf6"

        override fun dispatch(action: VoiceActionId, sessionId: String): VoiceActionDispatchReceipt {
            actions += action
            val requestedSummary = when (result) {
                DispatchResult.NotificationFallbackPublished -> "pending_notification_fallback"
                DispatchResult.PendingUnlock -> "pending_unlock"
                DispatchResult.NotificationPermissionDenied -> "pending_notification_permission_denied"
                DispatchResult.DeliveryPending -> "pending_delivery"
                else -> "requested"
            }
            val outcomes = buildList {
                add(outcome(sessionId, action, TrackingPhase.REQUESTED, requestedSummary))
                when (result) {
                    DispatchResult.NotificationFallbackFailed -> add(
                        outcome(sessionId, action, TrackingPhase.FAILED, "notification_fallback_failed"),
                    )
                    DispatchResult.Expired -> add(outcome(sessionId, action, TrackingPhase.FAILED, "expired"))
                    DispatchResult.NoPending -> add(
                        outcome(sessionId, action, TrackingPhase.FAILED, "no_pending_action"),
                    )
                    DispatchResult.Ignored -> add(outcome(sessionId, action, TrackingPhase.FAILED, "ignored"))
                    else -> Unit
                }
            }
            return VoiceActionDispatchReceipt(result, lastCommandId, outcomes)
        }

        private fun outcome(
            sessionId: String,
            action: VoiceActionId,
            phase: TrackingPhase,
            summary: String,
        ) = VoiceActionOutcome(lastCommandId, sessionId, action, phase, summary)
    }

    private class FakeGate : VoiceSessionGate {
        var releaseCount = 0
        var throwOnRelease = false

        override fun release() {
            releaseCount++
            if (throwOnRelease) error("gate release failed")
        }
    }

    private class FakeGateway : VoiceSessionGateway {
        var connectCalls = 0
        var closeCalls = 0
        var throwOnClose = false

        override suspend fun connect() {
            connectCalls++
        }

        override suspend fun close() {
            closeCalls++
            if (throwOnClose) error("gateway close failed")
        }
    }

    private class FakeDisplay : VoiceSessionDisplay {
        val deltas = mutableListOf<String>()
        val completedTexts = mutableListOf<String>()
        var clearCalls = 0

        override fun onDelta(text: String) {
            deltas += text
        }

        override fun onCompleted(text: String) {
            completedTexts += text
        }

        override fun clear() {
            clearCalls++
        }
    }
}
