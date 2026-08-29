package com.smartview.glassai.services.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import com.smartview.glassai.alaya.GatewayDisconnected
import com.smartview.glassai.alaya.GatewayProtocolError
import com.smartview.glassai.alaya.GatewayValidationError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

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
    fun `typed permanent protocol failure is retained locally after five retries and FIFO continues`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = RecordingTrackingConversation().apply {
            failOn("e1") { GatewayProtocolError("rejected") }
        }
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
        assertEquals(listOf("e1"), store.failedRecords().map { it.event.eventId })
        assertEquals(
            AlayaTrackingPermanentFailure.PROTOCOL,
            store.failedRecords().single().failure,
        )
    }

    @Test
    fun `typed permanent validation failure is skipped only after five retries`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = RecordingTrackingConversation().apply {
            failOn("e1") { GatewayValidationError("invalid tracking payload") }
        }
        val scheduler = RecordingRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)
        store.enqueue(event("e1"))

        tracker.replayPending()
        repeat(5) { scheduler.runNext() }

        assertTrue(store.pending().isEmpty())
        assertEquals(
            AlayaTrackingPermanentFailure.VALIDATION,
            store.failedRecords().single().failure,
        )
    }

    @Test
    fun `transient disconnect remains queued beyond thirty one seconds and ready replays FIFO immediately`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = RecoverableDisconnectTrackingConversation()
        val scheduler = RecordingRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)
        store.enqueue(event("e1"))
        store.enqueue(event("e2"))

        tracker.replayPending()
        repeat(6) { scheduler.runNext() }

        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 16_000L, 16_000L),
            scheduler.delaysMs,
        )
        assertEquals(listOf("e1", "e2"), store.pending().map { it.eventId })
        assertTrue(store.failedRecords().isEmpty())

        sender.online = true
        tracker.replayPendingImmediately()

        assertTrue(store.pending().isEmpty())
        assertEquals(listOf("e1", "e2"), sender.successfulEventIds)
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
    fun `concurrent track on a full queue cannot evict the in flight head`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        repeat(200) { index -> store.enqueue(event("e${index + 1}")) }
        val sender = BlockingHeadThenFailingSecondConversation()
        val tracker = AlayaTaskTracker(sender, store, RecordingRetryScheduler())

        val replay = async(start = CoroutineStart.UNDISPATCHED) { tracker.replayPending() }
        withTimeout(1_000) { sender.firstSendStarted.await() }
        val track = async(start = CoroutineStart.UNDISPATCHED) { tracker.track(event("e201")) }

        assertTrue(track.isActive)
        assertEquals("e1", store.pending().first().eventId)
        assertEquals("e200", store.pending().last().eventId)
        sender.releaseFirstSend.complete(Unit)
        replay.await()
        track.await()

        assertEquals(listOf("e1", "e2"), sender.sentEventIds)
        assertEquals("e2", store.pending().first().eventId)
        assertEquals("e201", store.pending().last().eventId)
        assertEquals(200, store.pending().size)
    }

    @Test
    fun `failed send persists retry count before restart uses the next backoff tier`() = runBlocking {
        val dataStore = InMemoryTrackingPreferencesDataStore()
        val store = DataStoreAlayaTrackingQueueStore(dataStore)
        store.enqueue(event("e1"))
        val firstScheduler = RecordingRetryScheduler()
        AlayaTaskTracker(
            RecordingTrackingConversation().apply { failOn("e1") },
            store,
            firstScheduler,
        ).replayPending()

        assertEquals(1, store.pending().single().attempts)
        assertEquals(listOf(1_000L), firstScheduler.delaysMs)

        val restartedScheduler = RecordingRetryScheduler()
        AlayaTaskTracker(
            RecordingTrackingConversation().apply { failOn("e1") },
            DataStoreAlayaTrackingQueueStore(dataStore),
            restartedScheduler,
        ).replayPending()

        assertEquals(2, store.pending().single().attempts)
        assertEquals(listOf(2_000L), restartedScheduler.delaysMs)
    }

    @Test
    fun `scheduler failure clears retry state so replay can acknowledge the durable head`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = FailOnceTrackingConversation()
        val tracker = AlayaTaskTracker(sender, store, ThrowingRetryScheduler())
        store.enqueue(event("e1"))

        tracker.replayPending()
        tracker.replayPending()

        assertEquals(listOf("e1", "e1"), sender.sentEventIds)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `cancelled scheduled retry clears retry state so replay can acknowledge the durable head`() = runBlocking {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = FailOnceTrackingConversation()
        val scheduler = CancelableRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)
        store.enqueue(event("e1"))

        tracker.replayPending()
        scheduler.cancelNext()
        tracker.replayPending()

        assertEquals(listOf("e1", "e1"), sender.sentEventIds)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `real scheduler with pre cancelled scope clears retry state so replay can continue`() = runBlocking {
        val parentJob = SupervisorJob().also { it.cancel() }
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = FailOnceTrackingConversation()
        val tracker = AlayaTaskTracker(
            sender,
            store,
            CoroutineAlayaTrackingRetryScheduler(CoroutineScope(parentJob + Dispatchers.Default)),
        )
        store.enqueue(event("e1"))

        tracker.replayPending()
        tracker.replayPending()

        assertEquals(listOf("e1", "e1"), sender.sentEventIds)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `real scheduler cancellation before dispatched body starts clears retry state so replay can continue`() = runBlocking {
        val parentJob = SupervisorJob()
        val dispatcher = QueuedCoroutineDispatcher()
        val store = DataStoreAlayaTrackingQueueStore(InMemoryTrackingPreferencesDataStore())
        val sender = FailOnceTrackingConversation()
        val tracker = AlayaTaskTracker(
            sender,
            store,
            CoroutineAlayaTrackingRetryScheduler(CoroutineScope(parentJob + dispatcher)),
        )
        store.enqueue(event("e1"))

        tracker.replayPending()
        parentJob.cancel()
        tracker.replayPending()

        assertEquals(listOf("e1", "e1"), sender.sentEventIds)
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun `real scheduler notifies abnormal completion once without flagging normal completion`() = runBlocking {
        val handledError = CompletableDeferred<Unit>()
        val exceptionHandler = CoroutineExceptionHandler { _, _ -> handledError.complete(Unit) }
        val scheduler = CoroutineAlayaTrackingRetryScheduler(
            CoroutineScope(SupervisorJob() + Dispatchers.Default + exceptionHandler),
        )
        val normalCompletion = CompletableDeferred<Unit>()
        val normalNotifications = AtomicInteger()
        val failureNotifications = AtomicInteger()

        scheduler.schedule(
            delayMs = 0,
            operation = { normalCompletion.complete(Unit) },
            onCancelled = { normalNotifications.incrementAndGet(); Unit },
        )
        scheduler.schedule(
            delayMs = 0,
            operation = { error("retry operation failed") },
            onCancelled = { failureNotifications.incrementAndGet(); Unit },
        )
        withTimeout(1_000) { normalCompletion.await() }
        withTimeout(1_000) { handledError.await() }
        withTimeout(1_000) {
            while (failureNotifications.get() == 0) yield()
        }

        assertEquals(0, normalNotifications.get())
        assertEquals(1, failureNotifications.get())
    }

    @Test
    fun `late cancellation from older retry cannot clear a newer retry for the same event`() = runBlocking {
        val store = SameReferenceTrackingQueueStore(event("e1"))
        val sender = FailTwiceTrackingConversation()
        val scheduler = AbaRetryScheduler()
        val tracker = AlayaTaskTracker(sender, store, scheduler)

        tracker.replayPending()
        scheduler.runFirstOperation()
        assertEquals(2, scheduler.scheduledCount)
        scheduler.cancelFirstLate()

        tracker.replayPending()

        assertEquals(listOf("e1", "e1"), sender.sentEventIds)

        scheduler.runSecondOperation()

        assertEquals(listOf("e1", "e1", "e1"), sender.sentEventIds)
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

    @Test
    fun `queue JSON and final prompt redact credentials`() = runBlocking {
        val dataStore = InMemoryTrackingPreferencesDataStore()
        val store = DataStoreAlayaTrackingQueueStore(dataStore)
        val summary = """
            sk-abcdefghijklmnopqrstuvwxyz123456
            AIzaSyA_1234567890abcdefghijklmnop
            Bearer bearer-token-value-123456
            eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature
        """.trimIndent()
        val trackingEvent = event("e1", summary)

        store.enqueue(trackingEvent)
        val persistedJson = dataStore.data.first().asMap().values.single().toString()
        val prompt = AlayaTaskPrompt.render(trackingEvent)

        assertCredentialsAbsent(persistedJson)
        assertCredentialsAbsent(prompt)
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

    private fun assertCredentialsAbsent(value: String) {
        assertFalse(value.contains("sk-abcdefghijklmnopqrstuvwxyz123456"))
        assertFalse(value.contains("AIzaSyA_1234567890abcdefghijklmnop"))
        assertFalse(value.contains("bearer-token-value-123456"))
        assertFalse(value.contains("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjMifQ.signature"))
    }
}

private class RecordingTrackingConversation : AlayaConversation {
    private val failures = mutableMapOf<String, () -> Throwable>()
    val sentEventIds = mutableListOf<String>()

    fun failOn(eventId: String, failure: () -> Throwable = { IllegalStateException("offline") }) {
        failures[eventId] = failure
    }

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        failures[eventId]?.let { throw it() }
    }
}

private class RecoverableDisconnectTrackingConversation : AlayaConversation {
    var online = false
    val successfulEventIds = mutableListOf<String>()

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        if (!online) throw GatewayDisconnected()
        successfulEventIds += eventId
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

private class BlockingHeadThenFailingSecondConversation : AlayaConversation {
    val firstSendStarted = CompletableDeferred<Unit>()
    val releaseFirstSend = CompletableDeferred<Unit>()
    val sentEventIds = mutableListOf<String>()

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        when (eventId) {
            "e1" -> {
                firstSendStarted.complete(Unit)
                releaseFirstSend.await()
            }
            "e2" -> error("offline")
        }
    }
}

private class FailOnceTrackingConversation : AlayaConversation {
    val sentEventIds = mutableListOf<String>()

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        if (sentEventIds.size == 1) error("offline")
    }
}

private class FailTwiceTrackingConversation : AlayaConversation {
    val sentEventIds = mutableListOf<String>()

    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> = emptyFlow()

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        sentEventIds += eventId
        if (sentEventIds.size <= 2) error("offline")
    }
}

private class RecordingRetryScheduler : AlayaTrackingRetryScheduler {
    val delaysMs = mutableListOf<Long>()
    private val scheduled = ArrayDeque<ScheduledRetry>()

    override fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ): Job {
        delaysMs += delayMs
        scheduled += ScheduledRetry(operation, onCancelled)
        return Job()
    }

    suspend fun runNext() {
        scheduled.removeFirst().operation()
    }

    private data class ScheduledRetry(
        val operation: suspend () -> Unit,
        val onCancelled: () -> Unit,
    )
}

private class ThrowingRetryScheduler : AlayaTrackingRetryScheduler {
    override fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ) = error("scheduler unavailable")
}

private class CancelableRetryScheduler : AlayaTrackingRetryScheduler {
    private val scheduled = ArrayDeque<ScheduledRetry>()

    override fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ): Job {
        scheduled += ScheduledRetry(operation, onCancelled)
        return Job()
    }

    suspend fun cancelNext() {
        scheduled.removeFirst().onCancelled()
    }

    private data class ScheduledRetry(
        val operation: suspend () -> Unit,
        val onCancelled: () -> Unit,
    )
}

private class AbaRetryScheduler : AlayaTrackingRetryScheduler {
    private val scheduled = mutableListOf<ScheduledRetry>()
    val scheduledCount: Int get() = scheduled.size

    override fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ): Job {
        scheduled += ScheduledRetry(operation, onCancelled)
        return Job()
    }

    suspend fun runFirstOperation() {
        scheduled[0].operation()
    }

    fun cancelFirstLate() {
        scheduled[0].onCancelled()
    }

    suspend fun runSecondOperation() {
        scheduled[1].operation()
    }

    private data class ScheduledRetry(
        val operation: suspend () -> Unit,
        val onCancelled: () -> Unit,
    )
}

private class SameReferenceTrackingQueueStore(
    event: AlayaTrackingEvent,
) : AlayaTrackingQueueStore {
    private var events = listOf(event)

    override suspend fun enqueue(event: AlayaTrackingEvent): Boolean = false

    override suspend fun pending(): List<AlayaTrackingEvent> = events

    override suspend fun peek(): AlayaTrackingEvent? = events.firstOrNull()

    override suspend fun acknowledgeHead(eventId: String): Boolean =
        events.firstOrNull()?.takeIf { it.eventId == eventId }?.let {
            events = events.drop(1)
            true
        } ?: false

    override suspend fun recordHeadFailure(
        eventId: String,
        maxScheduledRetries: Int,
        permanentFailure: AlayaTrackingPermanentFailure?,
    ): AlayaTrackingFailureOutcome {
        val head = events.firstOrNull()?.takeIf { it.eventId == eventId }
            ?: return AlayaTrackingFailureOutcome.NotHead
        if (permanentFailure != null && head.permanentAttempts >= maxScheduledRetries) {
            events = events.drop(1)
            return AlayaTrackingFailureOutcome.Exhausted
        }
        events = listOf(
            head.copy(
                attempts = (head.attempts + 1).coerceAtMost(5),
                permanentAttempts = head.permanentAttempts + if (permanentFailure == null) 0 else 1,
            ),
        )
        return AlayaTrackingFailureOutcome.RetryScheduled(events.first().attempts)
    }
}

private class QueuedCoroutineDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = Unit.also {
        queuedBlocks += block
    }

    private val queuedBlocks = ArrayDeque<Runnable>()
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
