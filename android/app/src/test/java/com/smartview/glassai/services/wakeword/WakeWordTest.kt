package com.smartview.glassai.services.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordTest {

    @Test
    fun `maps only configured engine labels`() {
        assertEquals(WakeWord.LAKE, WakeWord.fromEngineResult("LAKE"))
        assertEquals(WakeWord.XIAO_LE, WakeWord.fromEngineResult("XIAO_LE"))
        assertEquals(WakeWord.ALAYA, WakeWord.fromEngineResult("ALAYA"))
        assertNull(WakeWord.fromEngineResult("JARVIS"))
        assertNull(WakeWord.fromEngineResult(""))
    }
}
