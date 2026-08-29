package com.smartview.glassai.services.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaTaskTrackerTest {
    @Test
    fun `replay removes only acknowledged head events`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = RecordingTrackingConversation().apply { failOn("e2") }
        val scheduler = RecordingRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)
        store.enqueue(event("e1"))
        store.enqueue(event("e2"))
        store.enqueue(event("e3"))

        tracker.replayPending()

        assertEquals(listOf("e1", "e2"), sender.sentEventIds)
        assertEquals(listOf("e2", "e3"), store.pending().map { it.eventId })
        assertEquals(listOf(1_000L), scheduler.delaysMs)
    }

    @Test
    fun `retry backoff eventually moves a permanently failing head and continues FIFO`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = RecordingTrackingConversation().apply { failOn("e1") }
        val scheduler = RecordingRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)
        store.enqueue(event("e1"))
        store.enqueue(event("e2"))

        tracker.replayPending()
        repeat(5) { scheduler.runNext() }

        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L), scheduler.delaysMs)
        assertEquals(6, sender.sentEventIds.count { it == "e1" })
        assertEquals(listOf("e2"), sender.sentEventIds.takeLast(1))
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `concurrent tracking and replay preserve each event without a duplicate send`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = BlockingTrackingConversation()
        val tracker = AlayaTaskTracker(sender, store, RecordingRetryScheduler())
        store.enqueue(event("e1"))

        val replay = async(start = CoroutineStart.UNDISPATCHED) { tracker.replayPending() }
        withTimeout(1_000) { sender.firstSendStarted.await() }
        val track = async { tracker.track(event("e2")) }
        sender.releaseFirstSend.complete(Unit)
        replay.await()
        track.await()

        assertEquals(listOf("e1", "e2"), sender.sentEventIds)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `prompt asks for idempotent task center update without raw media`() {
        val prompt = AlayaTaskPrompt.render(
            event("e1", "data:image/png;base64,RAW_MEDIA_MUST_NOT_APPEAR"),
        )

        assertTrue(prompt.contains("event_id=e1"))
        assertTrue(prompt.contains("幂等"))
        assertTrue(prompt.contains("任务中心"))
        assertFalse(prompt.contains("audio"))
        assertFalse(prompt.contains("image"))
        assertFalse(prompt.contains("RAW_MEDIA_MUST_NOT_APPEAR"))
    }

    private fun event(
        eventId: String,
        summary: String = "快捷功能已执行",
    ) = AlayaTrackingEvent(
        eventId = eventId,
        sessionId = "session-1",
        actionId = VoiceActionId.LIVE_AI,
        phase = TrackingPhase.SUCCEEDED,
        timestampEpochMs = 1234L,
        resultSummary = summary,
    )
}

private class RecordingTrackingConversation : AlayaConversation {
    private val failingEventIds = mutableSetOf<String>()
    val sentEventIds = mutableListOf<String>()

    fun failOn(eventId: String) {
        failingEventIds += eventId
    }

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        check(eventId !in failingEventIds) { "offline" }
    }
}

private class BlockingTrackingConversation : AlayaConversation {
    val firstSendStarted = CompletableDeferred<Unit>()
    val releaseFirstSend = CompletableDeferred<Unit>()
    val sentEventIds = mutableListOf<String>()

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        if (eventId == "e1") {
            firstSendStarted.complete(Unit)
            releaseFirstSend.await()
        }
    }
}

private class RecordingRetryScheduler : AlayaTrackingRetryScheduler {
    val delaysMs = mutableListOf<Long>()
    private val scheduled = ArrayDeque<suspend () -> Unit>()

    override fun schedule(delayMs: Long, operation: suspend () -> Unit) {
        delaysMs += delayMs
        scheduled += operation
    }

    suspend fun runNext() {
        scheduled.removeFirst().invoke()
    }
}

private class InMemoryTrackingPreferencesDataStore(
    initial: Preferences = emptyPreferences(),
) : DataStore<Preferences> {
    private val state = MutableStateFlow(initial)
    private val mutex = Mutex()

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = mutex.withLock {
        transform(state.value).also { updated -> state.value = updated }
    }
}
