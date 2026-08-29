package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePipelineLifecycleTest {
    @Test
    fun `shutdown joins producers before closing resources and serializes the next start`() = runBlocking {
        val lifecycle = VoicePipelineLifecycle()
        val producerStopping = CompletableDeferred<Unit>()
        val allowProducerToStop = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val producer = launch {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    producerStopping.complete(Unit)
                    allowProducerToStop.await()
                    calls += "producer_stopped"
                }
            }
        }

        val stopping = launch {
            lifecycle.stop {
                DetachedVoicePipeline(
                    jobs = listOf(producer),
                    closeActions = listOf(
                        { calls += "capture_channel_closed" },
                        { calls += "engine_closed" },
                    ),
                )
            }
        }
        producerStopping.await()
        val starting = launch {
            lifecycle.start { calls += "next_recorder_started" }
        }
        yield()

        assertTrue(calls.isEmpty())
        allowProducerToStop.complete(Unit)
        joinAll(stopping, starting)

        assertEquals(
            listOf(
                "producer_stopped",
                "capture_channel_closed",
                "engine_closed",
                "next_recorder_started",
            ),
            calls,
        )
    }

    @Test
    fun `one close failure cannot skip later resources`() = runBlocking {
        val lifecycle = VoicePipelineLifecycle()
        val calls = mutableListOf<String>()

        lifecycle.stop {
            DetachedVoicePipeline(
                jobs = emptyList(),
                closeActions = listOf(
                    {
                        calls += "capture"
                        error("capture close failed")
                    },
                    { calls += "engine" },
                    { calls += "gateway" },
                ),
            )
        }

        assertEquals(listOf("capture", "engine", "gateway"), calls)
    }
}
