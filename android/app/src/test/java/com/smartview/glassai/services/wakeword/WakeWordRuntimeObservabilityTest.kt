package com.smartview.glassai.services.wakeword

import java.io.File
import com.smartview.glassai.services.dispatchWakeWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordRuntimeObservabilityTest {

    @Test
    fun `sherpa engine injects approved config and logs only sensitivity values`() {
        val source = File(findAndroidRoot(), "app/src/main/java/com/smartview/glassai/services/wakeword/SherpaWakeWordEngine.kt")
            .readText()

        assertTrue(source.contains("config: SherpaWakeWordConfig = SherpaWakeWordConfig.DEFAULT"))
        assertTrue(source.contains("maxActivePaths = config.maxActivePaths"))
        assertTrue(source.contains("keywordsScore = config.keywordsScore"))
        assertTrue(source.contains("keywordsThreshold = config.keywordsThreshold"))
        assertTrue(source.contains("Wake word engine initialized"))
        assertTrue(source.contains("config.keywordsScore"))
        assertTrue(source.contains("config.keywordsThreshold"))
        assertTrue(source.contains("config.maxActivePaths"))
        val initialization = source.substring(
            source.indexOf("init {"),
            source.indexOf("override fun accept"),
        )
        assertFalse(initialization.contains("kws-zh-en"))
        assertFalse(initialization.contains("encoder"))
        assertFalse(initialization.contains("decoder"))
        assertFalse(initialization.contains("joiner"))
        assertFalse(initialization.contains("tokens"))
        assertFalse(initialization.contains("keywordsFile"))
    }

    @Test
    fun `accepted dispatch reports accepted decision and success`() {
        val gate = WakeWordGate(10_000)
        val decisions = mutableListOf<WakeWordGateDecision>()
        var dispatches = 0
        var successes = 0

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_000,
            dispatch = { dispatches++ },
            onGateDecision = decisions::add,
            onSuccess = { successes++ },
        )

        assertTrue(dispatched)
        assertEquals(listOf(WakeWordGateDecision.ACCEPTED), decisions)
        assertEquals(1, dispatches)
        assertEquals(1, successes)
    }

    @Test
    fun `busy rejection reports decision without dispatch`() {
        val gate = WakeWordGate(10_000)
        assertTrue(gate.tryAcquire(20_000))
        val decisions = mutableListOf<WakeWordGateDecision>()
        var dispatches = 0

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_001,
            dispatch = { dispatches++ },
            onGateDecision = decisions::add,
        )

        assertFalse(dispatched)
        assertEquals(listOf(WakeWordGateDecision.BUSY), decisions)
        assertEquals(0, dispatches)
    }

    @Test
    fun `dispatch failure reports failure and releases the gate`() {
        val gate = WakeWordGate(10_000)
        val failures = mutableListOf<String>()

        val dispatched = dispatchWakeWord(
            gate = gate,
            nowMs = 20_000,
            dispatch = { throw IllegalStateException("start failed") },
            onFailure = { failures += it.message.orEmpty() },
        )

        assertFalse(dispatched)
        assertEquals(listOf("start failed"), failures)
        assertEquals(WakeWordGateDecision.DEBOUNCED, gate.tryAcquireWithDecision(20_001))
    }

    private fun findAndroidRoot(): File {
        val workingDirectory = requireNotNull(System.getProperty("user.dir"))
        var directory = File(workingDirectory).absoluteFile
        while (!File(directory, "app/src/main").isDirectory) {
            directory = directory.parentFile ?: error("Could not locate the Android project root")
        }
        return directory
    }

}
