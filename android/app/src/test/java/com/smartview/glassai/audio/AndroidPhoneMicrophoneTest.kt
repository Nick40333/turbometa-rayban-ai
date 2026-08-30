package com.smartview.glassai.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidPhoneMicrophoneTest {
    @Test
    fun `active recorder stop is thread safe and releases a blocking read exactly once`() = runBlocking {
        val recorder = BlockingPhoneAudioRecorder()
        val microphone = AndroidPhoneMicrophone(
            permissionGranted = { true },
            recorderFactory = { recorder },
        )
        val collecting = async(Dispatchers.Default) { microphone.frames().collect() }

        assertTrue(recorder.readEntered.await(2, TimeUnit.SECONDS))
        List(8) { async(Dispatchers.Default) { microphone.stop() } }.awaitAll()

        withTimeout(2_000) { collecting.await() }
        assertEquals(1, recorder.stopCount)
        assertEquals(1, recorder.releaseCount)

        microphone.stop()
        assertEquals(1, recorder.stopCount)
        assertEquals(1, recorder.releaseCount)
    }

    private class BlockingPhoneAudioRecorder : PhoneAudioRecorder {
        override val initialized = true
        val readEntered = CountDownLatch(1)
        private val stopped = CountDownLatch(1)
        var stopCount = 0
        var releaseCount = 0

        override fun start() = Unit

        override fun read(buffer: ShortArray): Int {
            readEntered.countDown()
            check(stopped.await(2, TimeUnit.SECONDS))
            return -1
        }

        override fun stop() {
            stopCount += 1
            stopped.countDown()
        }

        override fun release() {
            releaseCount += 1
        }
    }
}
