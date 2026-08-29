package com.smartview.glassai.services.voice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.util.logging.Logger
import kotlinx.coroutines.flow.first

enum class TrackingPhase {
    REQUESTED,
    STARTED,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

data class AlayaTrackingEvent(
    val eventId: String,
    val sessionId: String,
    val actionId: VoiceActionId,
    val phase: TrackingPhase,
    val timestampEpochMs: Long,
    val resultSummary: String,
    val commandId: String? = null,
    val attempts: Int = 0,
    val permanentAttempts: Int = 0,
)

enum class AlayaTrackingPermanentFailure {
    PROTOCOL,
    VALIDATION,
}

data class AlayaTrackingFailureRecord(
    val event: AlayaTrackingEvent,
    val failure: AlayaTrackingPermanentFailure,
)

interface AlayaTrackingQueueStore {
    suspend fun enqueue(event: AlayaTrackingEvent): Boolean

    suspend fun pending(): List<AlayaTrackingEvent>

    suspend fun peek(): AlayaTrackingEvent?

    suspend fun acknowledgeHead(eventId: String): Boolean

    suspend fun recordHeadFailure(
        eventId: String,
        maxScheduledRetries: Int,
        permanentFailure: AlayaTrackingPermanentFailure? = null,
    ): AlayaTrackingFailureOutcome

    suspend fun failedRecords(): List<AlayaTrackingFailureRecord> = emptyList()
}

sealed interface AlayaTrackingFailureOutcome {
    data class RetryScheduled(val attempts: Int) : AlayaTrackingFailureOutcome

    data object Exhausted : AlayaTrackingFailureOutcome

    data object NotHead : AlayaTrackingFailureOutcome
}

class CorruptAlayaTrackingQueueException : IllegalStateException(
    "Alaya tracking queue JSON is corrupt and was left unchanged",
)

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

    override suspend fun recordHeadFailure(
        eventId: String,
        maxScheduledRetries: Int,
        permanentFailure: AlayaTrackingPermanentFailure?,
    ): AlayaTrackingFailureOutcome {
        require(maxScheduledRetries > 0) { "maxScheduledRetries must be positive" }
        var outcome: AlayaTrackingFailureOutcome = AlayaTrackingFailureOutcome.NotHead
        dataStore.edit { preferences ->
            val current = preferences.queue()
            val head = current.firstOrNull()
            if (
                head?.eventId == eventId &&
                permanentFailure != null &&
                head.permanentAttempts >= maxScheduledRetries
            ) {
                preferences[QUEUE_KEY] = AlayaTrackingQueueCodec.encode(current.drop(1))
                val failures = preferences.failedRecords() + AlayaTrackingFailureRecord(
                    event = head,
                    failure = permanentFailure,
                )
                preferences[FAILED_RECORDS_KEY] = AlayaTrackingFailureRecordCodec.encode(
                    failures.takeLast(MAX_FAILED_RECORDS),
                )
                outcome = AlayaTrackingFailureOutcome.Exhausted
            } else if (head?.eventId == eventId) {
                val updated = current.toMutableList().apply {
                    this[0] = head.copy(
                        attempts = (head.attempts + 1).coerceAtMost(MAX_BACKOFF_TIER),
                        permanentAttempts = head.permanentAttempts + if (permanentFailure == null) 0 else 1,
                    )
                }
                preferences[QUEUE_KEY] = AlayaTrackingQueueCodec.encode(updated)
                outcome = AlayaTrackingFailureOutcome.RetryScheduled(updated.first().attempts)
            }
        }
        return outcome
    }

    override suspend fun failedRecords(): List<AlayaTrackingFailureRecord> =
        dataStore.data.first().failedRecords()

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

    private fun Preferences.failedRecords(): List<AlayaTrackingFailureRecord> =
        AlayaTrackingFailureRecordCodec.decodeOrEmpty(this[FAILED_RECORDS_KEY])

    private companion object {
        const val MAX_PENDING_EVENTS = 200
        const val MAX_FAILED_RECORDS = 200
        const val MAX_BACKOFF_TIER = 5
        val QUEUE_KEY = stringPreferencesKey("alaya_tracking_queue_v1")
        val FAILED_RECORDS_KEY = stringPreferencesKey("alaya_tracking_failed_v1")
        val logger: Logger = Logger.getLogger(DataStoreAlayaTrackingQueueStore::class.java.name)
    }
}

internal object AlayaTrackingFailureRecordCodec {
    private val gson = Gson()

    fun encode(records: List<AlayaTrackingFailureRecord>): String = gson.toJson(records)

    fun decodeOrEmpty(value: String?): List<AlayaTrackingFailureRecord> {
        if (value == null) return emptyList()
        val array = runCatching { JsonParser.parseString(value) }.getOrNull()
            ?.takeIf { it.isJsonArray }
            ?: return emptyList()
        return array.asJsonArray.mapNotNull { element ->
            runCatching { gson.fromJson(element, AlayaTrackingFailureRecord::class.java) }
                .getOrNull()
                ?.takeIf { record ->
                    record.event.eventId.isNotBlank() && record.event.sessionId.isNotBlank()
                }
                ?.let { record -> record.copy(event = record.event.sanitized()) }
        }
    }
}

internal object AlayaTrackingQueueCodec {
    private val gson = Gson()

    fun encode(events: List<AlayaTrackingEvent>): String = gson.toJson(events)

    fun decodeOrEmpty(value: String?): List<AlayaTrackingEvent> {
        if (value == null) return emptyList()
        val array = runCatching { JsonParser.parseString(value) }.getOrElse {
            trackingQueueLogger.severe("Alaya tracking queue JSON is corrupt; refusing to overwrite it")
            throw CorruptAlayaTrackingQueueException()
        }.takeIf { it.isJsonArray } ?: run {
            trackingQueueLogger.severe("Alaya tracking queue JSON is not a list; refusing to overwrite it")
            throw CorruptAlayaTrackingQueueException()
        }
        var discardedItems = 0
        val recovered = array.asJsonArray.mapNotNull { element ->
            runCatching { gson.fromJson(element, AlayaTrackingEvent::class.java) }
                .getOrNull()
                ?.takeIf(::isValidEvent)
                ?.sanitized()
                ?: run {
                    discardedItems++
                    null
                }
        }
        if (discardedItems > 0) {
            trackingQueueLogger.warning("Discarded $discardedItems invalid Alaya tracking queue entries")
        }
        return recovered
    }

    private fun isValidEvent(event: AlayaTrackingEvent): Boolean = runCatching {
        event.eventId.isNotBlank() &&
            event.sessionId.isNotBlank() &&
            event.resultSummary.length >= 0 &&
            event.actionId.name.isNotBlank() &&
            event.phase.name.isNotBlank()
    }.getOrDefault(false)
}

internal fun AlayaTrackingEvent.sanitized(): AlayaTrackingEvent {
    require(eventId.isNotBlank()) { "Alaya tracking eventId cannot be blank" }
    require(sessionId.isNotBlank()) { "Alaya tracking sessionId cannot be blank" }
    return copy(
        resultSummary = sanitizeAlayaTrackingSummary(resultSummary),
        attempts = attempts.coerceAtLeast(0),
        permanentAttempts = permanentAttempts.coerceAtLeast(0),
    )
}

internal fun sanitizeAlayaTrackingSummary(
    value: String,
    maxCharacters: Int = MAX_RESULT_SUMMARY_CHARACTERS,
): String {
    require(maxCharacters > 0) { "maxCharacters must be positive" }
    return value
        .trim()
        .replace(RAW_MEDIA_DATA_URI, "[媒体已省略]")
        .replace(OPENAI_SECRET, "[访问密钥已省略]")
        .replace(GOOGLE_API_KEY, "[访问密钥已省略]")
        .replace(BEARER_TOKEN, "[认证令牌已省略]")
        .replace(JSON_WEB_TOKEN, "[认证令牌已省略]")
        .replace(LONG_BASE64_VALUE, "[长内容已省略]")
        .take(maxCharacters)
}

private const val MAX_RESULT_SUMMARY_CHARACTERS = 200
private val trackingQueueLogger: Logger = Logger.getLogger(DataStoreAlayaTrackingQueueStore::class.java.name)
private val RAW_MEDIA_DATA_URI = Regex("""(?is)data:(?:audio|image)/\S+""")
private val OPENAI_SECRET = Regex("""(?i)\bsk-[A-Za-z0-9_-]{8,}\b""")
private val GOOGLE_API_KEY = Regex("""\bAIza[A-Za-z0-9_-]{16,}\b""")
private val BEARER_TOKEN = Regex("""(?i)\bBearer[ \t]+[A-Za-z0-9._~+/=\\-]{8,}""")
private val JSON_WEB_TOKEN = Regex("""\beyJ[A-Za-z0-9_-]*\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b""")
private val LONG_BASE64_VALUE = Regex("""(?i)(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{80,}={0,2}(?![A-Za-z0-9+/])""")
