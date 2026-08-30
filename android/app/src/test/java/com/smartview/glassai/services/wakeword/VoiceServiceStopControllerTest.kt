package com.smartview.glassai.services.wakeword

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceServiceStopControllerTest {
    @Test
    fun `stop requests during teardown share cleanup and finish with the latest start id`() = runBlocking {
        val teardownEntered = CompletableDeferred<Unit>()
        val allowTeardown = CompletableDeferred<Unit>()
        val finishedStartIds = CopyOnWriteArrayList<Int>()
        val teardownCount = AtomicInteger()
        val controller = VoiceServiceStopController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            mainDispatcher = Dispatchers.Unconfined,
            teardown = {
                teardownCount.incrementAndGet()
                teardownEntered.complete(Unit)
                allowTeardown.await()
            },
            finish = { startId ->
                finishedStartIds += startId
                true
            },
        )

        assertTrue(controller.requestStop(startId = 41))
        withTimeout(1_000) { teardownEntered.await() }
        assertFalse(controller.requestStop(startId = 42))
        assertTrue(finishedStartIds.isEmpty())

        allowTeardown.complete(Unit)
        withTimeout(1_000) {
            while (finishedStartIds.isEmpty()) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(42), finishedStartIds.toList())
        assertEquals(1, teardownCount.get())
    }

    @Test
    fun `new stop racing a failed completion reuses cleanup and gets a second callback`() = runBlocking {
        val teardownEntered = CompletableDeferred<Unit>()
        val allowTeardown = CompletableDeferred<Unit>()
        val firstFinishEntered = CountDownLatch(1)
        val allowFirstFinish = CountDownLatch(1)
        val finishedStartIds = CopyOnWriteArrayList<Int>()
        val teardownCount = AtomicInteger()
        val controller = VoiceServiceStopController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            mainDispatcher = Dispatchers.Default,
            teardown = {
                teardownCount.incrementAndGet()
                teardownEntered.complete(Unit)
                allowTeardown.await()
            },
            finish = { startId ->
                finishedStartIds += startId
                if (startId == 42) {
                    firstFinishEntered.countDown()
                    check(allowFirstFinish.await(2, TimeUnit.SECONDS))
                    false
                } else {
                    startId == 43
                }
            },
        )

        assertTrue(controller.requestStop(startId = 41))
        withTimeout(1_000) { teardownEntered.await() }
        assertFalse(controller.requestStop(startId = 42))
        allowTeardown.complete(Unit)
        assertTrue(firstFinishEntered.await(2, TimeUnit.SECONDS))

        assertFalse(controller.requestStop(startId = 43))
        allowFirstFinish.countDown()

        withTimeout(2_000) {
            while (finishedStartIds.size < 2) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(42, 43), finishedStartIds.toList())
        assertEquals(1, teardownCount.get())
    }

    @Test
    fun `failed stale stop is not retried against a newer normal start`() = runBlocking {
        val scopeJob = SupervisorJob()
        val teardownEntered = CompletableDeferred<Unit>()
        val allowTeardown = CompletableDeferred<Unit>()
        val latestServiceStartId = AtomicInteger(41)
        val finishAttempts = CopyOnWriteArrayList<Int>()
        val stoppedStartIds = CopyOnWriteArrayList<Int>()
        val controller = VoiceServiceStopController(
            scope = CoroutineScope(scopeJob + Dispatchers.Default),
            mainDispatcher = Dispatchers.Unconfined,
            teardown = {
                teardownEntered.complete(Unit)
                allowTeardown.await()
            },
            finish = { startId ->
                finishAttempts += startId
                (startId == latestServiceStartId.get()).also { stopped ->
                    if (stopped) stoppedStartIds += startId
                }
            },
        )

        assertTrue(controller.requestStop(startId = 41))
        withTimeout(1_000) { teardownEntered.await() }
        val worker = scopeJob.children.single()
        latestServiceStartId.set(42)
        allowTeardown.complete(Unit)
        withTimeout(1_000) { worker.join() }

        assertEquals(listOf(41), finishAttempts.toList())
        assertTrue(stoppedStartIds.isEmpty())
    }
}
