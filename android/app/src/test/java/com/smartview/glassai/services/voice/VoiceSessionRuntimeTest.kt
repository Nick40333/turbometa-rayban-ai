package com.smartview.glassai.services.voice

import com.smartview.glassai.alaya.AlayaConnectionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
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
        fixture.tracker.blockSends = true

        fixture.runtime.onCommand("拍照识别")

        assertEquals(listOf(VoiceActionId.QUICK_VISION), fixture.dispatcher.actions)
        assertEquals(
            listOf(TrackingPhase.REQUESTED, TrackingPhase.STARTED),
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
        assertEquals(2, fixture.capture.commandArmCount)
        fixture.runtime.close()
    }

    @Test
    fun `tts pauses microphone until utterance terminal`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.replyWith("完成")

        fixture.runtime.onCommand("帮我总结")
        yield()
        assertTrue(fixture.capture.ttsSpeakingValue)

        fixture.tts.completeCurrent()
        yield()

        assertFalse(fixture.capture.ttsSpeakingValue)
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

        assertFalse(fixture.capture.ttsSpeakingValue)
        assertEquals(2, fixture.capture.commandArmCount)
        fixture.runtime.close()
    }

    @Test
    fun `Alaya terminal failure prompt holds audio until TTS terminal then releases session`() = runBlocking {
        val fixture = readyFixture()
        fixture.conversation.failReplies()

        fixture.runtime.onCommand("需要联网的问题")
        repeat(4) { yield() }

        assertEquals(listOf("Alaya 暂时无法连接"), fixture.tts.spokenTexts)
        assertTrue(fixture.capture.ttsSpeakingValue)
        assertEquals(VoiceSessionState.ENDING, fixture.runtime.state)
        assertEquals(0, fixture.gate.releaseCount)

        fixture.tts.completeCurrent()
        yield()

        assertFalse(fixture.capture.ttsSpeakingValue)
        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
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
        fixture.runtime.onNoSpeech()

        assertEquals(VoiceSessionState.IDLE, fixture.runtime.state)
        assertEquals(1, fixture.gate.releaseCount)
        assertEquals(2, fixture.capture.commandArmCount)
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
        assertTrue(fixture.capture.ttsSpeakingValue)

        fixture.runtime.close()

        assertFalse(fixture.capture.ttsSpeakingValue)
        assertEquals(1, fixture.capture.closeCalls)
        assertEquals(1, fixture.tts.closeCalls)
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
    fun `managed TTS close cancels current utterance and destroys coordinator`() {
        val cancellations = mutableListOf<String>()
        var destroys = 0
        val tts = ManagedVoiceSessionTts(
            enqueue = { _, _ -> "utterance-1" },
            cancel = cancellations::add,
            destroy = { destroys++ },
        )

        tts.speak("你好") {}
        tts.close()

        assertEquals(listOf("utterance-1"), cancellations)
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
            workDispatcher = dispatcher,
            eventId = object : VoiceTrackingEventIdFactory {
                private var next = 0
                override fun next(): String = "event-${++next}"
            },
            nowEpochMs = { 123L },
        )
        return Fixture(runtime, store, conversation, capture, tts, tracker, actionDispatcher, gate, gateway)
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
    )

    private class FakeShortcutStore : VoiceShortcutStore {
        val shortcuts = MutableStateFlow<List<VoiceShortcut>>(emptyList())
        override fun observe(): Flow<List<VoiceShortcut>> = shortcuts
        override suspend fun save(phrase: String, action: VoiceActionId) = Unit
        override suspend fun delete(phrase: String) = Unit
    }

    private class FakeConversation : AlayaConversation {
        private var parts: List<String> = emptyList()
        private var failing = false

        fun replyWith(vararg parts: String) {
            this.parts = parts.toList()
            failing = false
        }

        fun failReplies() {
            failing = true
        }

        override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = flow {
            if (failing) {
                emit(AlayaConversationEvent.Failed(IllegalStateException("offline")))
                return@flow
            }
            parts.forEach { emit(AlayaConversationEvent.Delta(it)) }
            emit(AlayaConversationEvent.Completed(parts.joinToString(separator = "")))
        }

        override suspend fun sendTrackingPrompt(eventId: String, prompt: String) = Unit
    }

    private class FakeCapture : VoiceSessionCapture {
        var commandArmCount = 0
        var finishCount = 0
        var ttsSpeakingValue = false
        var closeCalls = 0

        override fun beginCommandCapture() {
            commandArmCount++
        }

        override fun finishCurrentCommand() {
            finishCount++
        }

        override fun setTtsSpeaking(speaking: Boolean) {
            ttsSpeakingValue = speaking
        }

        override fun close() {
            closeCalls++
        }
    }

    private class FakeTts : VoiceSessionTts {
        val spokenTexts = mutableListOf<String>()
        var closeCalls = 0
        private var terminal: (() -> Unit)? = null

        override fun speak(text: String, onTerminal: () -> Unit) {
            spokenTexts += text
            terminal = onTerminal
        }

        override fun cancelCurrent() {
            terminal = null
        }

        override fun close() {
            closeCalls++
            terminal = null
        }

        fun completeCurrent() {
            terminal?.also { terminal = null }?.invoke()
        }

        fun failCurrent() = completeCurrent()
    }

    private class FakeTracker : VoiceSessionTracker {
        val queuedPhases = mutableListOf<TrackingPhase>()
        var replayCalls = 0
        var blockSends = false

        override suspend fun track(event: AlayaTrackingEvent) {
            queuedPhases += event.phase
            if (blockSends) awaitCancellation()
        }

        override suspend fun replayPending() {
            replayCalls++
        }
    }

    private class FakeDispatcher : VoiceSessionActionDispatcher {
        val actions = mutableListOf<VoiceActionId>()

        override fun dispatch(action: VoiceActionId, sessionId: String) {
            actions += action
        }
    }

    private class FakeGate : VoiceSessionGate {
        var releaseCount = 0

        override fun release() {
            releaseCount++
        }
    }

    private class FakeGateway : VoiceSessionGateway {
        var connectCalls = 0
        var closeCalls = 0

        override suspend fun connect() {
            connectCalls++
        }

        override suspend fun close() {
            closeCalls++
        }
    }
}
