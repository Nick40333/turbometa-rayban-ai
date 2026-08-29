package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class DetachedVoicePipeline(
    val jobs: List<Job>,
    val unblockActions: List<() -> Unit> = emptyList(),
    val closeActions: List<suspend () -> Unit>,
)

internal sealed interface VoicePipelineStopResult {
    data object Completed : VoicePipelineStopResult
    data class DeferredCleanup(val completion: Job) : VoicePipelineStopResult
}

internal class VoicePipelineLifecycle(
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val queueLock = Any()
    private var queueTail: Job = Job().apply { complete() }

    fun <T> start(block: suspend () -> T): Deferred<T> = enqueue(block)

    suspend fun stop(
        timeoutMs: Long? = null,
        detach: () -> DetachedVoicePipeline,
    ): VoicePipelineStopResult {
        require(timeoutMs == null || timeoutMs >= 0) { "timeoutMs must not be negative" }
        val cleanup = enqueue {
            val resources = runCatching(detach).getOrNull() ?: return@enqueue
            resources.unblockActions.forEach { unblock -> runCatching(unblock) }
            val jobs = resources.jobs.distinct()
            jobs.forEach(Job::cancel)
            jobs.forEach { job -> runCatching { job.join() } }
            resources.closeActions.forEach { close -> runCatching { close() } }
        }

        if (timeoutMs == null) {
            cleanup.join()
            return VoicePipelineStopResult.Completed
        }
        val completed = withTimeoutOrNull(timeoutMs) {
            cleanup.join()
            true
        } == true
        return if (completed) {
            VoicePipelineStopResult.Completed
        } else {
            VoicePipelineStopResult.DeferredCleanup(cleanup)
        }
    }

    private fun <T> enqueue(block: suspend () -> T): Deferred<T> = synchronized(queueLock) {
        val predecessor = queueTail
        cleanupScope.async(start = CoroutineStart.LAZY) {
            predecessor.join()
            block()
        }.also { task ->
            queueTail = task
            task.start()
        }
    }
}

internal class VoiceServiceStopController(
    private val scope: CoroutineScope,
    private val mainDispatcher: CoroutineDispatcher,
    private val teardown: suspend () -> Unit,
    private val finish: (startId: Int) -> Boolean,
) {
    private val stateLock = Any()
    private var workerRunning = false
    private var latestStartId = Int.MIN_VALUE
    private var requestVersion = 0L

    fun requestStop(startId: Int): Boolean {
        val launchWorker = synchronized(stateLock) {
            if (startId > latestStartId) {
                latestStartId = startId
                requestVersion += 1
            }
            if (workerRunning) {
                false
            } else {
                workerRunning = true
                true
            }
        }
        if (!launchWorker) return false
        scope.launch {
            try {
                teardown()
            } finally {
                withContext(NonCancellable + mainDispatcher) {
                    finishLatestStopRequests()
                }
            }
        }
        return true
    }

    private fun finishLatestStopRequests() {
        while (true) {
            val snapshot = synchronized(stateLock) {
                StopRequestSnapshot(latestStartId, requestVersion)
            }
            val stopped = runCatching { finish(snapshot.startId) }.getOrDefault(false)
            val retryWithNewerStop = synchronized(stateLock) {
                if (!stopped && requestVersion != snapshot.version) {
                    true
                } else {
                    workerRunning = false
                    false
                }
            }
            if (!retryWithNewerStop) return
        }
    }

    private data class StopRequestSnapshot(
        val startId: Int,
        val version: Long,
    )
}
