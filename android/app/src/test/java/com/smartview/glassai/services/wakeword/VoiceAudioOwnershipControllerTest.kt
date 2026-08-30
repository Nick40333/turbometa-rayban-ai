package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAudioOwnershipControllerTest {

    @Test
    fun `Omni waits for wake recorder release and wake resumes after Omni stops`() = runBlocking {
        val events = mutableListOf<String>()
        val ownership = VoiceAudioOwnershipController()
        ownership.registerWakeRoute(recordingWakeRoute(events))
        val route = LiveAiMicrophoneRoute(
            ownership = ownership,
            startRecorder = { provider ->
                events += "${provider.name.lowercase()}.start"
                true
            },
            stopRecorder = { provider -> events += "${provider.name.lowercase()}.stop" },
        )

        assertTrue(route.start(LiveAiMicrophoneProvider.OMNI))
        assertTrue(route.stop())

        assertEquals(
            listOf("wake.pause", "omni.start", "omni.stop", "wake.resume"),
            events,
        )
        assertFalse(ownership.isLiveAiActive)
    }

    @Test
    fun `Gemini uses the same exclusive microphone route without duplicate starts`() = runBlocking {
        val events = mutableListOf<String>()
        val ownership = VoiceAudioOwnershipController()
        ownership.registerWakeRoute(recordingWakeRoute(events))
        val route = LiveAiMicrophoneRoute(
            ownership = ownership,
            startRecorder = { provider ->
                events += "${provider.name.lowercase()}.start"
                true
            },
            stopRecorder = { provider -> events += "${provider.name.lowercase()}.stop" },
        )

        assertTrue(route.start(LiveAiMicrophoneProvider.GEMINI))
        assertTrue(route.start(LiveAiMicrophoneProvider.GEMINI))
        assertTrue(route.stop())
        assertFalse(route.stop())

        assertEquals(
            listOf("wake.pause", "gemini.start", "gemini.stop", "wake.resume"),
            events,
        )
    }

    @Test
    fun `failed recorder start releases ownership and restores wake recorder`() = runBlocking {
        val events = mutableListOf<String>()
        val ownership = VoiceAudioOwnershipController()
        ownership.registerWakeRoute(recordingWakeRoute(events))
        val route = LiveAiMicrophoneRoute(
            ownership = ownership,
            startRecorder = {
                events += "recorder.fail"
                error("cannot open microphone")
            },
            stopRecorder = {},
        )

        val failure = runCatching { route.start(LiveAiMicrophoneProvider.OMNI) }.exceptionOrNull()

        assertEquals("cannot open microphone", failure?.message)
        assertEquals(listOf("wake.pause", "recorder.fail", "wake.resume"), events)
        assertFalse(ownership.isLiveAiActive)
    }

    @Test
    fun `recorder reporting unsuccessful start releases ownership and restores wake recorder`() = runBlocking {
        val events = mutableListOf<String>()
        val ownership = VoiceAudioOwnershipController()
        ownership.registerWakeRoute(recordingWakeRoute(events))
        val route = LiveAiMicrophoneRoute(
            ownership = ownership,
            startRecorder = {
                events += "recorder.not-started"
                false
            },
            stopRecorder = {},
        )

        assertFalse(route.start(LiveAiMicrophoneProvider.OMNI))

        assertEquals(listOf("wake.pause", "recorder.not-started", "wake.resume"), events)
        assertFalse(ownership.isLiveAiActive)
    }

    @Test
    fun `active recorder restart failure releases ownership and restores wake recorder`() = runBlocking {
        val events = mutableListOf<String>()
        val ownership = VoiceAudioOwnershipController()
        ownership.registerWakeRoute(recordingWakeRoute(events))
        val route = LiveAiMicrophoneRoute(
            ownership = ownership,
            startRecorder = {
                events += "recorder.start"
                true
            },
            stopRecorder = {},
        )

        assertTrue(route.start(LiveAiMicrophoneProvider.OMNI))
        assertFalse(
            route.restartActive(LiveAiMicrophoneProvider.OMNI) {
                events += "recorder.restart-failed"
                false
            },
        )

        assertEquals(
            listOf("wake.pause", "recorder.start", "recorder.restart-failed", "wake.resume"),
            events,
        )
        assertFalse(ownership.isLiveAiActive)
        assertFalse(route.stop())
    }

    private fun recordingWakeRoute(events: MutableList<String>) = object : WakeAudioRoute {
        override suspend fun pauseForLiveAi() {
            events += "wake.pause"
        }

        override suspend fun resumeAfterLiveAiIfEnabled() {
            events += "wake.resume"
        }
    }
}
