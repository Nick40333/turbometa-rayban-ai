package com.smartview.glassai.services.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandTombstoneStoreTest {

    @Test
    fun `same command id is accepted only once across new ingestor and dispatcher instances`() {
        var persistedIds = emptyList<String>()
        val firstDispatcher = VoiceActionDispatcher(fakePlatform(false), clockAt(1_000), fixedCommandIds(COMMAND_1))
        firstDispatcher.dispatch(VoiceActionId.LIVE_AI, "session-1")
        val first = VoiceActionIntentIngestor(
            tombstones = tombstones({ persistedIds }, { persistedIds = it }),
            matchesPending = firstDispatcher::matchesPendingCommand,
            accept = { action, commandId -> firstDispatcher.acceptActionIntent(action, commandId) },
        )

        assertTrue(first.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.LIVE_AI.name, COMMAND_1) {})
        assertEquals(COMMAND_1, firstDispatcher.pendingAction()?.commandId)

        val restartedDispatcher = VoiceActionDispatcher(fakePlatform(false), clockAt(2_000), fixedCommandIds(COMMAND_2))
        val restarted = VoiceActionIntentIngestor(
            tombstones = tombstones({ persistedIds }, { persistedIds = it }),
            matchesPending = restartedDispatcher::matchesPendingCommand,
            accept = { action, commandId -> restartedDispatcher.acceptActionIntent(action, commandId) },
        )

        assertFalse(restarted.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.LIVE_AI.name, COMMAND_1) {})
        assertNull(restartedDispatcher.pendingAction())
    }

    @Test
    fun `different command ids for the same action are independently accepted`() {
        var persistedIds = emptyList<String>()
        val accepted = mutableListOf<String>()
        val ingestor = VoiceActionIntentIngestor(
            tombstones = tombstones({ persistedIds }, { persistedIds = it }),
            accept = { _, commandId -> accepted += commandId },
        )

        assertTrue(ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.QUICK_VISION.name, COMMAND_1) {})
        assertTrue(ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.QUICK_VISION.name, COMMAND_2) {})

        assertEquals(listOf(COMMAND_1, COMMAND_2), accepted)
    }

    @Test
    fun `tombstone history retains only the latest one hundred command ids`() {
        var persistedIds = emptyList<String>()
        val store = tombstones({ persistedIds }, { persistedIds = it })
        val ids = (0..100).map(::uuidFor)

        ids.forEach { assertTrue(store.markIfNew(it)) }

        assertEquals(100, persistedIds.size)
        assertFalse(persistedIds.contains(ids.first()))
        assertEquals(ids.drop(1), persistedIds)
    }

    @Test
    fun `valid first intent is marked and consumed before dispatcher acceptance`() {
        val steps = mutableListOf<String>()
        val store = object : VoiceCommandTombstoneStore {
            override fun markIfNew(commandId: String): Boolean {
                steps += "marked"
                return true
            }
        }
        val ingestor = VoiceActionIntentIngestor(store) { _, _ -> steps += "accepted" }

        ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.WORD_LEARN.name, COMMAND_1) {
            steps += "consumed"
        }

        assertEquals(listOf("marked", "consumed", "accepted"), steps)
    }

    @Test
    fun `invalid or missing command id is rejected without tombstone or consumption`() {
        var tombstoneCalls = 0
        var consumed = false
        val ingestor = VoiceActionIntentIngestor(
            tombstones = VoiceCommandTombstoneStore { tombstoneCalls += 1; true },
            accept = { _, _ -> error("invalid intent must not be accepted") },
        )

        assertFalse(ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.LIVE_AI.name, null) { consumed = true })
        assertFalse(ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.LIVE_AI.name, "guessable") { consumed = true })
        assertFalse(ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, "rtmp_stream", COMMAND_1) { consumed = true })

        assertEquals(0, tombstoneCalls)
        assertFalse(consumed)
    }

    @Test
    fun `external intent without exact current pending command is rejected before tombstone`() {
        var tombstoneCalls = 0
        var consumed = false
        val ingestor = VoiceActionIntentIngestor(
            tombstones = VoiceCommandTombstoneStore { tombstoneCalls += 1; true },
            matchesPending = { _, _ -> false },
            accept = { _, _ -> error("non-pending intent must not be accepted") },
        )

        assertFalse(
            ingestor.ingest(ACTION_EXECUTE_VOICE_ACTION, VoiceActionId.LIVE_AI.name, COMMAND_1) {
                consumed = true
            },
        )
        assertEquals(0, tombstoneCalls)
        assertFalse(consumed)
    }

    private fun tombstones(
        read: () -> List<String>,
        write: (List<String>) -> Unit,
    ) = BoundedVoiceCommandTombstoneStore(read, write, capacity = 100)

    private fun uuidFor(index: Int): String = "00000000-0000-4000-8000-${index.toString().padStart(12, '0')}"

    private companion object {
        const val COMMAND_1 = "78d63a8c-e68f-48d0-acad-2bf62bd64bf6"
        const val COMMAND_2 = "db188736-7250-4cd4-b1b2-bf0a8a011d79"
    }
}
