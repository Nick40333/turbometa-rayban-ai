package com.smartview.glassai.services.wakeword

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
    fun `action stop returns immediately and duplicate requests share one teardown`() = runBlocking {
        val teardownEntered = CompletableDeferred<Unit>()
        val allowTeardown = CompletableDeferred<Unit>()
        val finishedStartIds = mutableListOf<Int>()
        val controller = VoiceServiceStopController(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            mainDispatcher = Dispatchers.Unconfined,
            teardown = {
                teardownEntered.complete(Unit)
                allowTeardown.await()
            },
            finish = { startId -> finishedStartIds += startId },
        )

        assertTrue(controller.requestStop(startId = 41))
        assertFalse(controller.requestStop(startId = 42))
        withTimeout(1_000) { teardownEntered.await() }
        assertTrue(finishedStartIds.isEmpty())

        allowTeardown.complete(Unit)
        withTimeout(1_000) {
            while (finishedStartIds.isEmpty()) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(41), finishedStartIds)
    }
}
