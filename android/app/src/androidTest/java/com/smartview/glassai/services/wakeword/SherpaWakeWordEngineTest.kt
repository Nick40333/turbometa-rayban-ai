package com.smartview.glassai.services.wakeword

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SherpaWakeWordEngineTest {
    @Test
    fun loadsBundledModelAndAcceptsSilence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        SherpaWakeWordEngine(context.assets).use { engine ->
            assertNull(engine.accept(FloatArray(1600)))
        }
    }
}
