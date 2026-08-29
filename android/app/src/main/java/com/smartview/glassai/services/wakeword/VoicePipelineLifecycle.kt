package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class DetachedVoicePipeline(
    val jobs: List<Job>,
    val closeActions: List<() -> Unit>,
)

internal class VoicePipelineLifecycle {
    private val mutex = Mutex()

    suspend fun <T> start(block: () -> T): T = mutex.withLock { block() }

    suspend fun stop(detach: () -> DetachedVoicePipeline) {
        mutex.withLock {
            val resources = detach()
            resources.jobs.distinct().forEach(Job::cancel)
            resources.jobs.distinct().forEach { job -> runCatching { job.join() } }
            resources.closeActions.forEach { close -> runCatching(close) }
        }
    }
}
