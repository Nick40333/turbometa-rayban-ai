package com.smartview.glassai.services.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.smartview.glassai.alaya.GatewayProtocolError
import com.smartview.glassai.alaya.GatewayValidationError
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

fun interface AlayaTrackingRetryScheduler {
    fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ): Job
}

class CoroutineAlayaTrackingRetryScheduler(
    private val scope: CoroutineScope,
) : AlayaTrackingRetryScheduler {
    @OptIn(InternalCoroutinesApi::class)
    override fun schedule(
        delayMs: Long,
        operation: suspend () -> Unit,
        onCancelled: () -> Unit,
    ): Job {
        val cancellationNotified = AtomicBoolean()
        val job = scope.launch {
            delay(delayMs)
            operation()
        }
        job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if ((cause != null || job.isCancelled) && cancellationNotified.compareAndSet(false, true)) {
                onCancelled()
            }
        }
        return job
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
    private val scheduledRetryMarker = AtomicReference<ScheduledRetryMarker?>(null)
    private val scheduledRetryJob = AtomicReference<OwnedRetryJob?>(null)
    private val nextRetryGeneration = AtomicLong()

    suspend fun track(event: AlayaTrackingEvent) {
        replayMutex.withLock {
            queue.enqueue(event)
            replayLocked()
        }
    }

    suspend fun replayPending() {
        replayMutex.withLock {
            replayLocked()
        }
    }

    suspend fun replayPendingImmediately() {
        cancelScheduledRetry()
        replayMutex.withLock {
            replayLocked()
        }
    }

    private suspend fun replayLocked() {
        while (true) {
            val event = queue.peek() ?: return
            if (scheduledRetryMarker.get()?.eventId == event.eventId) return

            try {
                conversation.sendTrackingPrompt(event.eventId, AlayaTaskPrompt.render(event))
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                when (
                    val outcome = queue.recordHeadFailure(
                        eventId = event.eventId,
                        maxScheduledRetries = MAX_RETRY_ATTEMPTS,
                        permanentFailure = error.permanentTrackingFailureOrNull(),
                    )
                ) {
                    is AlayaTrackingFailureOutcome.RetryScheduled -> {
                        scheduleRetry(event.eventId, outcome.attempts)
                        return
                    }
                    AlayaTrackingFailureOutcome.Exhausted -> {
                        continue
                    }
                    AlayaTrackingFailureOutcome.NotHead -> return
                }
            }

            if (!queue.acknowledgeHead(event.eventId)) return
        }
    }

    private suspend fun retryScheduledEvent(marker: ScheduledRetryMarker) {
        replayMutex.withLock {
            if (!scheduledRetryMarker.compareAndSet(marker, null)) return
            clearScheduledRetryJob(marker)
            replayLocked()
        }
    }

    private fun retryScheduledEventCancelled(marker: ScheduledRetryMarker) {
        scheduledRetryMarker.compareAndSet(marker, null)
        clearScheduledRetryJob(marker)
    }

    private suspend fun scheduleRetry(eventId: String, attempts: Int) {
        val marker = ScheduledRetryMarker(
            eventId = eventId,
            generation = nextRetryGeneration.incrementAndGet(),
        )
        scheduledRetryMarker.set(marker)
        try {
            val job = retryScheduler.schedule(
                delayMs = RETRY_DELAYS_MS[attempts - 1],
                operation = { retryScheduledEvent(marker) },
                onCancelled = { retryScheduledEventCancelled(marker) },
            )
            if (scheduledRetryMarker.get() == marker) {
                scheduledRetryJob.set(OwnedRetryJob(marker, job))
            } else {
                job.cancel()
            }
        } catch (error: Throwable) {
            scheduledRetryMarker.compareAndSet(marker, null)
            if (error is CancellationException) throw error
        }
    }

    private fun cancelScheduledRetry() {
        val marker = scheduledRetryMarker.getAndSet(null) ?: return
        val owned = scheduledRetryJob.getAndUpdate { current ->
            current?.takeUnless { it.marker == marker }
        }
        if (owned?.marker == marker) owned.job.cancel()
    }

    private fun clearScheduledRetryJob(marker: ScheduledRetryMarker) {
        scheduledRetryJob.getAndUpdate { current ->
            current?.takeUnless { it.marker == marker }
        }
    }

    private data class ScheduledRetryMarker(
        val eventId: String,
        val generation: Long,
    )

    private data class OwnedRetryJob(
        val marker: ScheduledRetryMarker,
        val job: Job,
    )

    private companion object {
        const val MAX_RETRY_ATTEMPTS = 5
        val RETRY_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)
    }
}

private fun Throwable.permanentTrackingFailureOrNull(): AlayaTrackingPermanentFailure? {
    var current: Throwable? = this
    while (current != null) {
        when (current) {
            is GatewayProtocolError -> return AlayaTrackingPermanentFailure.PROTOCOL
            is GatewayValidationError -> return AlayaTrackingPermanentFailure.VALIDATION
        }
        current = current.cause
    }
    return null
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
            command_id=${sanitized.commandId.orEmpty()}
            phase=${sanitized.phase.name.lowercase()}
            timestamp_epoch_ms=${sanitized.timestampEpochMs}
            result_summary=${sanitized.resultSummary}
        """.trimIndent()
    }
}
