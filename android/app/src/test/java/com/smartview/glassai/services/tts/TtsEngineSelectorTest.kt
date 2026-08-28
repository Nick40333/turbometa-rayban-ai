package com.smartview.glassai.services.tts

import org.junit.Assert.assertEquals
import org.junit.Test

class TtsEngineSelectorTest {

    @Test
    fun `configured enabled engine is preferred before deterministic fallbacks`() {
        val engines = listOf(
            TtsEngineCandidate("com.zulu.tts", enabled = true),
            TtsEngineCandidate("com.preferred.tts", enabled = true),
            TtsEngineCandidate("com.alpha.tts", enabled = true),
        )

        assertEquals(
            listOf("com.preferred.tts", "com.alpha.tts", "com.zulu.tts"),
            TtsEngineSelector.orderedCandidates("com.preferred.tts", engines).map(TtsEngineCandidate::packageName),
        )
    }

    @Test
    fun `missing or disabled configured engine falls back to enabled packages`() {
        val engines = listOf(
            TtsEngineCandidate("com.zulu.tts", enabled = true),
            TtsEngineCandidate("com.disabled.tts", enabled = false),
            TtsEngineCandidate("com.alpha.tts", enabled = true),
        )

        assertEquals(
            listOf("com.alpha.tts", "com.zulu.tts"),
            TtsEngineSelector.orderedCandidates("com.disabled.tts", engines).map(TtsEngineCandidate::packageName),
        )
    }

    @Test
    fun `no enabled engine produces no initialization candidate`() {
        val engines = listOf(TtsEngineCandidate("com.disabled.tts", enabled = false))

        assertEquals(emptyList<TtsEngineCandidate>(), TtsEngineSelector.orderedCandidates(null, engines))
    }
}
