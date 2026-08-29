package com.smartview.glassai.audio

import com.smartview.glassai.alaya.AsrResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
            capture.resumeCommandCapture()
            capture.pauseForTts()
            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))
            capture.resumeCommandCapture()
            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))
        }
        val detector = FakeWakeDetector()
        val asr = FakeAsr()
        capture = PhoneWakeAndCommandCapture(
            microphone,
            detector,
            asr,
            trailingSilenceSamples = 1,
        )
        capture.startListening()
        capture.stop()
        assertEquals(1, asr.transcriptionCount)
        assertEquals(0, detector.acceptCount)
    }

    @Test fun `tts terminal atomically resumes command capture without a kws window`() {
        val capture = PhoneWakeAndCommandCapture(FakeMicrophone(emptyList()), FakeWakeDetector(), FakeAsr())

        assertTrue(capture.pauseForTts())
        assertEquals(PhoneCaptureState.TTS_PAUSED, capture.captureState)

        assertTrue(capture.resumeCommandCapture())
        assertEquals(PhoneCaptureState.COMMAND_CAPTURING, capture.captureState)
    }

    @Test fun `stale wake result cannot replace a command session resumed after tts`() = runBlocking {
        val detector = BlockingWakeDetector()
        val frameFinished = CountDownLatch(1)
        val microphone = CallbackMicrophone {
            emit(shortArrayOf(20_000))
            frameFinished.countDown()
            awaitCancellation()
        }
        val capture = PhoneWakeAndCommandCapture(microphone, detector, FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }
        val listening = async(Dispatchers.Default) { capture.startListening() }

        assertTrue(detector.entered.await(2, TimeUnit.SECONDS))
        assertTrue(capture.pauseForTts())
        assertTrue(capture.resumeCommandCapture())
        detector.release.countDown()
        assertTrue(frameFinished.await(2, TimeUnit.SECONDS))

        assertEquals(PhoneCaptureState.COMMAND_CAPTURING, capture.captureState)
        listening.cancelAndJoin()
        capture.stop()
        assertTrue(events.await().isEmpty())
    }

    @Test fun `stale wake result is rejected after intervening capture state generations`() = runBlocking {
        val detector = BlockingWakeDetector()
        val frameFinished = CountDownLatch(1)
        val microphone = CallbackMicrophone {
            emit(shortArrayOf(20_000))
            frameFinished.countDown()
            awaitCancellation()
        }
        val capture = PhoneWakeAndCommandCapture(microphone, detector, FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }
        val listening = async(Dispatchers.Default) { capture.startListening() }

        assertTrue(detector.entered.await(2, TimeUnit.SECONDS))
        capture.pauseForTts()
        capture.resumeCommandCapture()
        capture.finishCurrentCommand()
        detector.release.countDown()
        assertTrue(frameFinished.await(2, TimeUnit.SECONDS))

        assertEquals(PhoneCaptureState.KWS_LISTENING, capture.captureState)
        listening.cancelAndJoin()
        capture.stop()
        assertTrue(events.await().isEmpty())
    }

    @Test fun `a second command is emitted only after explicit rearm`() = runBlocking {
        lateinit var capture: PhoneWakeAndCommandCapture
        val asr = FakeAsr()
        val detector = FakeWakeDetector()
        var transcriptionCountBeforeRearm = -1
        val microphone = CallbackMicrophone {
            capture.onWakeDetected()
            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))

            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))
            transcriptionCountBeforeRearm = asr.transcriptionCount

            capture.resumeCommandCapture()
            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))
        }
        capture = PhoneWakeAndCommandCapture(
            microphone,
            detector,
            asr,
            trailingSilenceSamples = 1,
        )
        val events = async { capture.events.toList(mutableListOf()) }

        capture.startListening()
        capture.stop()

        assertEquals(1, transcriptionCountBeforeRearm)
        assertEquals(2, asr.transcriptionCount)
        assertEquals(0, detector.acceptCount)
        assertEquals(2, events.await().count { it is PhoneCaptureEvent.CommandFinal })
    }

    @Test fun `finishing current command returns pipeline to wake detection`() = runBlocking {
        lateinit var capture: PhoneWakeAndCommandCapture
        val detector = FakeWakeDetector()
        val asr = FakeAsr()
        val microphone = CallbackMicrophone {
            capture.resumeCommandCapture()
            capture.finishCurrentCommand()
            emit(shortArrayOf(20_000))
        }
        capture = PhoneWakeAndCommandCapture(microphone, detector, asr)

        capture.startListening()
        capture.stop()

        assertEquals(0, asr.transcriptionCount)
        assertEquals(1, detector.acceptCount)
        assertFalse(capture.isCapturingCommand)
    }

    @Test fun `recorder failure emits unavailable`() = runBlocking {
        val capture = PhoneWakeAndCommandCapture(FailingMicrophone(), FakeWakeDetector(), FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }
        capture.startListening()
        capture.stop()
        assertTrue(events.await().single() is PhoneCaptureEvent.PhoneMicrophoneUnavailable)
    }

    @Test fun `ASR failure emits asr unavailable without impersonating microphone failure`() = runBlocking {
        lateinit var capture: PhoneWakeAndCommandCapture
        val microphone = CallbackMicrophone {
            capture.onWakeDetected()
            emit(shortArrayOf(20_000))
            emit(shortArrayOf(0))
        }
        capture = PhoneWakeAndCommandCapture(
            microphone,
            FakeWakeDetector(),
            FailingAsr(),
            trailingSilenceSamples = 1,
        )
        val events = async { capture.events.toList(mutableListOf()) }

        capture.startListening()
        capture.stop()

        assertTrue(events.await().any { it is PhoneCaptureEvent.AsrUnavailable })
        assertFalse(events.await().any { it is PhoneCaptureEvent.PhoneMicrophoneUnavailable })
    }

    @Test fun `capture cancellation is not reported as microphone failure`() = runBlocking {
        val capture = PhoneWakeAndCommandCapture(CancelledMicrophone(), FakeWakeDetector(), FakeAsr())
        val events = async { capture.events.toList(mutableListOf()) }

        val result = runCatching { capture.startListening() }
        capture.stop()

        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(events.await().isEmpty())
    }

    @Test fun `external microphone stop unblocks a blocking capture read`() = runBlocking {
        val microphone = BlockingMicrophone()
        val capture = PhoneWakeAndCommandCapture(microphone, FakeWakeDetector(), FakeAsr())
        val listening = async(Dispatchers.Default) { capture.startListening() }

        assertTrue(microphone.readEntered.await(2, TimeUnit.SECONDS))
        capture.requestMicrophoneStop()

        repeat(200) {
            if (!listening.isCompleted) delay(10)
        }
        assertTrue("capture read must be unblocked by the external stop signal", listening.isCompleted)
        listening.await()
        assertEquals(1, microphone.stopCount)
        capture.stop()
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

    private class CancelledMicrophone : PhoneMicrophone {
        override val permissionGranted = true
        override fun frames(): Flow<ShortArray> = flow { throw CancellationException("stopped") }
    }

    private class BlockingMicrophone : PhoneMicrophone {
        override val permissionGranted = true
        val readEntered = CountDownLatch(1)
        private val stopped = CountDownLatch(1)
        var stopCount = 0

        override fun frames(): Flow<ShortArray> = flow {
            readEntered.countDown()
            check(stopped.await(2, TimeUnit.SECONDS))
        }

        override fun stop() {
            stopCount += 1
            stopped.countDown()
        }
    }

    private class FakeWakeDetector(private val triggerOnCall: Int = Int.MAX_VALUE) : PhoneWakeDetector {
        var acceptCount = 0
        override fun accept(samples: FloatArray): Boolean = ++acceptCount == triggerOnCall
    }

    private class BlockingWakeDetector : PhoneWakeDetector {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun accept(samples: FloatArray): Boolean {
            entered.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            return true
        }
    }

    private class FakeAsr : PhoneCommandAsr {
        var transcriptionCount = 0

        override suspend fun transcribe(pcm: Flow<ByteArray>, sessionId: String): AsrResult {
            pcm.toList()
            transcriptionCount++
            return AsrResult("command-$transcriptionCount")
        }
    }

    private class FailingAsr : PhoneCommandAsr {
        override suspend fun transcribe(pcm: Flow<ByteArray>, sessionId: String): AsrResult {
            error("ASR offline")
        }
    }
}
