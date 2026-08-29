package com.smartview.glassai.audio

import com.smartview.glassai.alaya.AsrResult
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneWakeAndCommandCaptureTest {
    @Test fun `wake and command frames share one phone recorder`() = runBlocking {
        val microphone = FakeMicrophone(listOf(shortArrayOf(20_000), shortArrayOf(18_000), shortArrayOf(0)))
        val detector = FakeWakeDetector(triggerOnCall = 1)
        val capture = PhoneWakeAndCommandCapture(microphone, detector, FakeAsr(), trailingSilenceSamples = 1)
        val events = async { capture.events.toList(mutableListOf()) }

        capture.startListening()
        capture.stop()

        assertEquals(1, microphone.openCount)
        assertEquals(1, detector.acceptCount)
        assertTrue(events.await().any { it is PhoneCaptureEvent.WakeDetected })
        assertTrue(events.await().any { it is PhoneCaptureEvent.CommandFinal })
    }

    @Test fun `missing permission emits unavailable without opening recorder`() = runBlocking {
        val microphone = FakeMicrophone(emptyList(), permissionGranted = false)
        val capture = PhoneWakeAndCommandCapture(microphone, FakeWakeDetector(), FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }
        capture.startListening()
        capture.stop()
        assertEquals(0, microphone.openCount)
        assertTrue(events.await().single() is PhoneCaptureEvent.PhoneMicrophoneUnavailable)
    }

    @Test fun `silence after wake emits no speech`() = runBlocking {
        val microphone = FakeMicrophone(listOf(shortArrayOf(1), shortArrayOf(0), shortArrayOf(0)))
        val capture = PhoneWakeAndCommandCapture(microphone, FakeWakeDetector(1), FakeAsr(), trailingSilenceSamples = 1)
        val events = async { capture.events.toList(mutableListOf()) }
        capture.startListening()
        capture.stop()
        assertTrue(events.await().any { it is PhoneCaptureEvent.NoSpeech })
    }

    @Test fun `tts pauses samples and listening resumes afterwards`() = runBlocking {
        lateinit var capture: PhoneWakeAndCommandCapture
        val microphone = CallbackMicrophone {
            capture.setTtsSpeaking(true)
            emit(shortArrayOf(20_000))
            capture.setTtsSpeaking(false)
            emit(shortArrayOf(20_000))
        }
        val detector = FakeWakeDetector()
        capture = PhoneWakeAndCommandCapture(microphone, detector, FakeAsr())
        capture.startListening()
        capture.stop()
        assertEquals(1, detector.acceptCount)
    }

    @Test fun `recorder failure emits unavailable`() = runBlocking {
        val capture = PhoneWakeAndCommandCapture(FailingMicrophone(), FakeWakeDetector(), FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }
        capture.startListening()
        capture.stop()
        assertTrue(events.await().single() is PhoneCaptureEvent.PhoneMicrophoneUnavailable)
    }

    private class FakeMicrophone(
        private val chunks: List<ShortArray>,
        override val permissionGranted: Boolean = true,
    ) : PhoneMicrophone {
        var openCount = 0
        override fun frames(): Flow<ShortArray> = flow { openCount++; chunks.forEach { emit(it) } }
    }

    private class CallbackMicrophone(
        private val block: suspend kotlinx.coroutines.flow.FlowCollector<ShortArray>.() -> Unit,
    ) : PhoneMicrophone {
        override val permissionGranted = true
        override fun frames(): Flow<ShortArray> = flow(block)
    }

    private class FailingMicrophone : PhoneMicrophone {
        override val permissionGranted = true
        override fun frames(): Flow<ShortArray> = flow { error("recorder failed") }
    }

    private class FakeWakeDetector(private val triggerOnCall: Int = Int.MAX_VALUE) : PhoneWakeDetector {
        var acceptCount = 0
        override fun accept(samples: FloatArray): Boolean = ++acceptCount == triggerOnCall
    }

    private class FakeAsr : PhoneCommandAsr {
        override suspend fun transcribe(pcm: Flow<ByteArray>, sessionId: String): AsrResult {
            pcm.toList()
            return AsrResult("看看这是什么")
        }
    }
}
