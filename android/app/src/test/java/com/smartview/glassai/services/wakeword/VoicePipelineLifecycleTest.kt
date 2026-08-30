package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePipelineLifecycleTest {
    @Test
    fun `external unblock happens before cancellation and normal cleanup completes without timeout delay`() = runBlocking {
        val lifecycle = VoicePipelineLifecycle()
        val producerStarted = CompletableDeferred<Unit>()
        val producerStopped = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val producer = CoroutineScope(Dispatchers.Default + SupervisorJob()).launch {
            producerStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                calls += "producer_stopped"
                producerStopped.complete(Unit)
            }
        }
        producerStarted.await()

        val result = withTimeout(1_000) {
            lifecycle.stop(timeoutMs = 500) {
                DetachedVoicePipeline(
                    unblockActions = listOf({ calls += "microphone_stop" }),
                    jobs = listOf(producer),
                    closeActions = listOf(
                        { calls += "capture_closed" },
                        { calls += "engine_closed" },
                    ),
                )
            }
        }

        assertSame(VoicePipelineStopResult.Completed, result)
        assertTrue(producerStopped.isCompleted)
        assertEquals(
            listOf("microphone_stop", "producer_stopped", "capture_closed", "engine_closed"),
            calls,
        )
    }

    @Test
    fun `timed out stop defers closing and blocks the next recorder until producer exits`() = runBlocking {
        val lifecycle = VoicePipelineLifecycle()
        val producerStopping = CompletableDeferred<Unit>()
        val allowProducerToStop = CompletableDeferred<Unit>()
        val nextRecorderStarted = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val producer = launch(Dispatchers.Default) {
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

        val result = lifecycle.stop(timeoutMs = 50) {
            DetachedVoicePipeline(
                unblockActions = listOf({ calls += "microphone_stop" }),
                jobs = listOf(producer),
                closeActions = listOf(
                    { calls += "capture_closed" },
                    { calls += "engine_closed" },
                ),
            )
        }
        assertTrue(result is VoicePipelineStopResult.DeferredCleanup)
        producerStopping.await()

        val nextStart = lifecycle.start {
            calls += "next_recorder_started"
            nextRecorderStarted.complete(Unit)
        }
        assertFalse(nextRecorderStarted.isCompleted)
        assertEquals(listOf("microphone_stop"), calls)

        allowProducerToStop.complete(Unit)
        withTimeout(2_000) {
            (result as VoicePipelineStopResult.DeferredCleanup).completion.join()
            nextStart.await()
        }

        assertEquals(
            listOf(
                "microphone_stop",
                "producer_stopped",
                "capture_closed",
                "engine_closed",
                "next_recorder_started",
            ),
            calls,
        )
    }

    @Test
    fun `one unblock or close failure cannot skip later cleanup and each action runs once`() = runBlocking {
        val lifecycle = VoicePipelineLifecycle()
        val calls = mutableListOf<String>()

        lifecycle.stop {
            DetachedVoicePipeline(
                unblockActions = listOf(
                    {
                        calls += "microphone"
                        error("microphone stop failed")
                    },
                    { calls += "fallback_unblock" },
                ),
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

        assertEquals(
            listOf("microphone", "fallback_unblock", "capture", "engine", "gateway"),
            calls,
        )
    }
}
