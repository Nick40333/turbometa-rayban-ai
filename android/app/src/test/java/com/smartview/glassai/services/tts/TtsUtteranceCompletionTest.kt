package com.smartview.glassai.services.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsUtteranceCompletionTest {

    @Test
    fun `done completes an utterance exactly once`() {
        val completion = TtsUtteranceCompletion()

        assertTrue(completion.tryComplete(TtsUtteranceOutcome.DONE))
        assertFalse(completion.tryComplete(TtsUtteranceOutcome.ERROR))
        assertEquals(TtsUtteranceOutcome.DONE, completion.outcome)
    }

    @Test
    fun `error completes an utterance exactly once`() {
        val completion = TtsUtteranceCompletion()

        assertTrue(completion.tryComplete(TtsUtteranceOutcome.ERROR))
        assertFalse(completion.tryComplete(TtsUtteranceOutcome.DONE))
        assertEquals(TtsUtteranceOutcome.ERROR, completion.outcome)
    }

    @Test
    fun `timeout completes an utterance when callbacks never arrive`() {
        val completion = TtsUtteranceCompletion()

        assertTrue(completion.tryComplete(TtsUtteranceOutcome.TIMEOUT))
        assertEquals(TtsUtteranceOutcome.TIMEOUT, completion.outcome)
    }
}
