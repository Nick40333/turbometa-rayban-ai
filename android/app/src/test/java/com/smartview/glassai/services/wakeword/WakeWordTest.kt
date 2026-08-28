package com.smartview.glassai.services.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordTest {

    @Test
    fun `maps only the configured Xiao Le engine label`() {
        assertEquals(listOf(WakeWord.XIAO_LE), WakeWord.entries.toList())
        assertEquals(WakeWord.XIAO_LE, WakeWord.fromEngineResult("XIAO_LE"))
        assertNull(WakeWord.fromEngineResult("LAKE"))
        assertNull(WakeWord.fromEngineResult("ALAYA"))
        assertNull(WakeWord.fromEngineResult("JARVIS"))
        assertNull(WakeWord.fromEngineResult(""))
    }
}
