package com.smartview.glassai.services.voice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.logging.Logger
import kotlinx.coroutines.flow.first

enum class TrackingPhase {
    REQUESTED,
    STARTED,
    SUCCEEDED,
    FAILED,
}

data class AlayaTrackingEvent(
    val eventId: String,
    val sessionId: String,
    val actionId: VoiceActionId,
    val phase: TrackingPhase,
    val timestampEpochMs: Long,
    val resultSummary: String,
    val attempts: Int = 0,
)

interface AlayaTrackingQueueStore {
    suspend fun enqueue(event: AlayaTrackingEvent): Boolean

    suspend fun pending(): List<AlayaTrackingEvent>

    suspend fun peek(): AlayaTrackingEvent?

    suspend fun acknowledgeHead(eventId: String): Boolean

    suspend fun incrementHeadAttempts(eventId: String): Boolean

    suspend fun discardHead(eventId: String): Boolean
}

private val Context.alayaTrackingQueueDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "alaya_tracking_queue",
)

class DataStoreAlayaTrackingQueueStore(
    private val dataStore: DataStore<Preferences>,
) : AlayaTrackingQueueStore {
    constructor(context: Context) : this(context.applicationContext.alayaTrackingQueueDataStore)

    override suspend fun enqueue(event: AlayaTrackingEvent): Boolean {
        val sanitized = event.sanitized()
        var enqueued = false
        dataStore.edit { preferences ->
            val current = preferences.queue()
            if (current.none { it.eventId == sanitized.eventId }) {
                val updated = current + sanitized
                if (updated.size > MAX_PENDING_EVENTS) {
                    logger.warning("Alaya tracking queue reached $MAX_PENDING_EVENTS events; evicting oldest pending event")
                }
                preferences[QUEUE_KEY] = AlayaTrackingQueueCodec.encode(updated.takeLast(MAX_PENDING_EVENTS))
                enqueued = true
            }
        }
        return enqueued
    }

    override suspend fun pending(): List<AlayaTrackingEvent> = dataStore.data.first().queue()

    override suspend fun peek(): AlayaTrackingEvent? = pending().firstOrNull()

    override suspend fun acknowledgeHead(eventId: String): Boolean = removeHead(eventId)

    override suspend fun incrementHeadAttempts(eventId: String): Boolean {
        var incremented = false
        dataStore.edit { preferences ->
            val current = preferences.queue()
            if (current.firstOrNull()?.eventId == eventId) {
                val updated = current.toMutableList().apply {
                    this[0] = first().copy(attempts = first().attempts + 1)
                }
                preferences[QUEUE_KEY] = AlayaTrackingQueueCodec.encode(updated)
                incremented = true
            }
        }
        return incremented
    }

    override suspend fun discardHead(eventId: String): Boolean = removeHead(eventId)

    private suspend fun removeHead(eventId: String): Boolean {
        var removed = false
        dataStore.edit { preferences ->
            val current = preferences.queue()
            if (current.firstOrNull()?.eventId == eventId) {
                preferences[QUEUE_KEY] = AlayaTrackingQueueCodec.encode(current.drop(1))
                removed = true
            }
        }
        return removed
    }

    private fun Preferences.queue(): List<AlayaTrackingEvent> = AlayaTrackingQueueCodec
        .decodeOrEmpty(this[QUEUE_KEY])
        .distinctBy(AlayaTrackingEvent::eventId)

    private companion object {
        const val MAX_PENDING_EVENTS = 200
        val QUEUE_KEY = stringPreferencesKey("alaya_tracking_queue_v1")
        val logger: Logger = Logger.getLogger(DataStoreAlayaTrackingQueueStore::class.java.name)
    }
}

internal object AlayaTrackingQueueCodec {
    private val gson = Gson()
    private val listType = object : TypeToken<List<AlayaTrackingEvent>>() {}.type

    fun encode(events: List<AlayaTrackingEvent>): String = gson.toJson(events)

    fun decodeOrEmpty(value: String?): List<AlayaTrackingEvent> = runCatching {
        gson.fromJson<List<AlayaTrackingEvent>>(value, listType)
            .orEmpty()
            .filter { event -> event.eventId.isNotBlank() && event.sessionId.isNotBlank() }
    }.getOrDefault(emptyList())
}

internal fun AlayaTrackingEvent.sanitized(): AlayaTrackingEvent {
    require(eventId.isNotBlank()) { "Alaya tracking eventId cannot be blank" }
    require(sessionId.isNotBlank()) { "Alaya tracking sessionId cannot be blank" }
    return copy(
        resultSummary = sanitizeAlayaTrackingSummary(resultSummary),
        attempts = attempts.coerceAtLeast(0),
    )
}

internal fun sanitizeAlayaTrackingSummary(value: String): String = value
    .trim()
    .replace(RAW_MEDIA_DATA_URI, "[媒体已省略]")
    .replace(LONG_BASE64_VALUE, "[长内容已省略]")
    .take(MAX_RESULT_SUMMARY_CHARACTERS)

private const val MAX_RESULT_SUMMARY_CHARACTERS = 200
private val RAW_MEDIA_DATA_URI = Regex("""(?is)data:(?:audio|image)/\S+""")
private val LONG_BASE64_VALUE = Regex("""(?i)(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{80,}={0,2}(?![A-Za-z0-9+/])""")
