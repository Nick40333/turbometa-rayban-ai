package com.smartview.glassai.services.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun interface AlayaTrackingRetryScheduler {
    fun schedule(delayMs: Long, operation: suspend () -> Unit)
}

class CoroutineAlayaTrackingRetryScheduler(
    private val scope: CoroutineScope,
) : AlayaTrackingRetryScheduler {
    override fun schedule(delayMs: Long, operation: suspend () -> Unit) {
        scope.launch {
            delay(delayMs)
            operation()
        }
    }
}

class AlayaTaskTracker(
    private val conversation: AlayaConversation,
    private val queue: AlayaTrackingQueueStore,
    private val retryScheduler: AlayaTrackingRetryScheduler = CoroutineAlayaTrackingRetryScheduler(
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    ),
) {
    private val replayMutex = Mutex()
    private var scheduledRetryEventId: String? = null

    suspend fun track(event: AlayaTrackingEvent) {
        queue.enqueue(event)
        replayPending()
    }

    suspend fun replayPending() {
        replayMutex.withLock {
            replayLocked()
        }
    }

    private suspend fun replayLocked() {
        while (true) {
            val event = queue.peek() ?: run {
                scheduledRetryEventId = null
                return
            }
            if (scheduledRetryEventId == event.eventId) return

            try {
                conversation.sendTrackingPrompt(event.eventId, AlayaTaskPrompt.render(event))
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (event.attempts >= MAX_RETRY_ATTEMPTS) {
                    queue.discardHead(event.eventId)
                    scheduledRetryEventId = null
                    continue
                }
                scheduledRetryEventId = event.eventId
                retryScheduler.schedule(RETRY_DELAYS_MS[event.attempts]) {
                    retryScheduledEvent(event.eventId)
                }
                return
            }

            if (!queue.acknowledgeHead(event.eventId)) return
        }
    }

    private suspend fun retryScheduledEvent(eventId: String) {
        replayMutex.withLock {
            if (scheduledRetryEventId != eventId) return
            scheduledRetryEventId = null
            if (!queue.incrementHeadAttempts(eventId)) return
            replayLocked()
        }
    }

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 5
        val RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)
    }
}

object AlayaTaskPrompt {
    fun render(event: AlayaTrackingEvent): String {
        val sanitized = event.sanitized()
        return """
            系统内部、非用户可见的跟踪操作。
            请在 Alaya 任务中心按 event_id 幂等地创建或更新对应记录。
            不要将本操作的确认、回复或结果送入用户对话流或 TTS。
            event_id=${sanitized.eventId}
            session_id=${sanitized.sessionId}
            action_id=${sanitized.actionId.name}
            phase=${sanitized.phase.name.lowercase()}
            timestamp_epoch_ms=${sanitized.timestampEpochMs}
            result_summary=${sanitized.resultSummary}
        """.trimIndent()
    }
}
