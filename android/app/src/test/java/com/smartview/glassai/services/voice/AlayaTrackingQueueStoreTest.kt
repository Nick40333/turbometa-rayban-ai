package com.smartview.glassai.services.voice

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaTrackingQueueStoreTest {
    @Test
    fun `offline events are durable ordered and deduplicated`() = runTrackingTest {
        val dataStore = InMemoryPreferencesDataStore()
        val firstProcessStore = DataStoreAlayaTrackingQueueStore(dataStore)

        firstProcessStore.enqueue(event("e1"))
        firstProcessStore.enqueue(event("e2"))
        firstProcessStore.enqueue(event("e1"))

        val restartedStore = DataStoreAlayaTrackingQueueStore(dataStore)
        assertEquals(listOf("e1", "e2"), restartedStore.pending().map { it.eventId })
        assertTrue(dataStore.data.first().asMap().values.single().toString().startsWith("["))
    }

    @Test
    fun `acknowledgement only removes the current FIFO head`() = runTrackingTest {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryPreferencesDataStore())
        store.enqueue(event("e1"))
        store.enqueue(event("e2"))

        assertFalse(store.acknowledgeHead("e2"))
        assertEquals(listOf("e1", "e2"), store.pending().map { it.eventId })
        assertTrue(store.acknowledgeHead("e1"))
        assertEquals(listOf("e2"), store.pending().map { it.eventId })
    }

    @Test
    fun `queue caps pending events and stores a bounded media-free summary`() = runTrackingTest {
        val store = DataStoreAlayaTrackingQueueStore(InMemoryPreferencesDataStore())
        repeat(201) { index ->
            store.enqueue(event("e$index", "x".repeat(201)))
        }
        store.enqueue(event("media", "data:image/png;base64,THIS_MUST_NOT_BE_PERSISTED"))

        val pending = store.pending()

        assertEquals(200, pending.size)
        assertEquals("e2", pending.first().eventId)
        assertEquals("media", pending.last().eventId)
        assertTrue(pending.first().resultSummary.length <= 200)
        assertFalse(pending.last().resultSummary.contains("data:image"))
        assertFalse(pending.last().resultSummary.contains("THIS_MUST_NOT_BE_PERSISTED"))
    }

    @Test
    fun `corrupt JSON is preserved when enqueue is refused`() = runTrackingTest {
        val queueKey = stringPreferencesKey("alaya_tracking_queue_v1")
        val corruptJson = "{ definitely-not-a-json-list"
        val dataStore = InMemoryPreferencesDataStore(mutablePreferencesOf(queueKey to corruptJson))
        val store = DataStoreAlayaTrackingQueueStore(dataStore)

        val error = runCatching { store.enqueue(event("e1")) }.exceptionOrNull()

        assertTrue(error is CorruptAlayaTrackingQueueException)
        assertEquals(corruptJson, dataStore.data.first()[queueKey])
    }

    private fun event(
        eventId: String,
        summary: String = "快捷功能已执行",
    ) = AlayaTrackingEvent(
        eventId = eventId,
        sessionId = "session-1",
        actionId = VoiceActionId.QUICK_VISION,
        phase = TrackingPhase.SUCCEEDED,
        timestampEpochMs = 1234L,
        resultSummary = summary,
    )
}

private fun runTrackingTest(block: suspend () -> Unit) = kotlinx.coroutines.runBlocking { block() }

private class InMemoryPreferencesDataStore(
    initial: Preferences = emptyPreferences(),
) : DataStore<Preferences> {
    private val state = MutableStateFlow(initial)
    private val mutex = Mutex()

    override val data: Flow<Preferences> = state

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = mutex.withLock {
        transform(state.value).also { updated -> state.value = updated }
    }
}
