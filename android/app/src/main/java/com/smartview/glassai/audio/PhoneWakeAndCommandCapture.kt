package com.smartview.glassai.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.smartview.glassai.alaya.AlayaStreamingAsrClient
import com.smartview.glassai.alaya.AsrResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.UUID
import kotlin.math.abs

interface PhoneMicrophone {
    val permissionGranted: Boolean
    fun frames(): Flow<ShortArray>
}

fun interface PhoneWakeDetector {
    fun accept(samples: FloatArray): Boolean
}

fun interface PhoneCommandAsr {
    suspend fun transcribe(pcm: Flow<ByteArray>, sessionId: String): AsrResult
}

sealed interface PhoneCaptureEvent {
    data object WakeDetected : PhoneCaptureEvent
    data class CommandFinal(val text: String) : PhoneCaptureEvent
    data object NoSpeech : PhoneCaptureEvent
    data object PhoneMicrophoneUnavailable : PhoneCaptureEvent
}

class PhoneWakeAndCommandCapture(
    private val microphone: PhoneMicrophone,
    private val wakeDetector: PhoneWakeDetector,
    private val asr: PhoneCommandAsr,
    private val trailingSilenceSamples: Int = SAMPLE_RATE * 12 / 10,
    private val speechThreshold: Int = 900,
) {
    private val eventChannel = Channel<PhoneCaptureEvent>(Channel.UNLIMITED)
    val events: Flow<PhoneCaptureEvent> = eventChannel.receiveAsFlow()

    private val commandLock = Any()
    @Volatile private var ttsSpeaking = false
    private var capturingCommand = false
    private var commandHasSpeech = false
    private var trailingSilence = 0
    private val commandPcm = mutableListOf<ByteArray>()

    val isCapturingCommand: Boolean
        get() = synchronized(commandLock) { capturingCommand }

    suspend fun startListening() {
        if (!microphone.permissionGranted) {
            eventChannel.send(PhoneCaptureEvent.PhoneMicrophoneUnavailable)
            return
        }
        try {
            microphone.frames().collect { frame ->
                if (ttsSpeaking) return@collect
                if (!isCapturingCommand) {
                    val normalized = FloatArray(frame.size) { frame[it] / 32768f }
                    if (wakeDetector.accept(normalized)) onWakeDetected()
                } else {
                    acceptCommandFrame(frame)
                }
            }
            completeCurrentCommand()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            finishCurrentCommand()
            eventChannel.send(PhoneCaptureEvent.PhoneMicrophoneUnavailable)
        }
    }

    suspend fun onWakeDetected() {
        if (!beginCommandCapture()) return
        eventChannel.send(PhoneCaptureEvent.WakeDetected)
    }

    fun beginCommandCapture(): Boolean = synchronized(commandLock) {
        if (capturingCommand || ttsSpeaking) return false
        capturingCommand = true
        commandHasSpeech = false
        trailingSilence = 0
        commandPcm.clear()
        true
    }

    fun finishCurrentCommand() {
        synchronized(commandLock) { resetCommandLocked() }
    }

    fun setTtsSpeaking(speaking: Boolean) {
        ttsSpeaking = speaking
    }

    fun stop() {
        finishCurrentCommand()
        eventChannel.close()
    }

    private suspend fun acceptCommandFrame(frame: ShortArray) {
        val shouldComplete = synchronized(commandLock) {
            if (!capturingCommand) return
            commandPcm += frame.toLittleEndianBytes()
            val speech = frame.any { abs(it.toInt()) >= speechThreshold }
            if (speech) {
                commandHasSpeech = true
                trailingSilence = 0
                false
            } else {
                trailingSilence += frame.size
                trailingSilence >= trailingSilenceSamples
            }
        }
        if (shouldComplete) completeCurrentCommand()
    }

    private suspend fun completeCurrentCommand() {
        val command = synchronized(commandLock) {
            if (!capturingCommand) return
            CommandAudio(commandHasSpeech, commandPcm.toList()).also { resetCommandLocked() }
        }
        if (!command.hasSpeech) {
            eventChannel.send(PhoneCaptureEvent.NoSpeech)
        } else {
            val result = asr.transcribe(flowOf(*command.pcm.toTypedArray()), UUID.randomUUID().toString())
            eventChannel.send(PhoneCaptureEvent.CommandFinal(result.text))
        }
    }

    private fun resetCommandLocked() {
        capturingCommand = false
        commandHasSpeech = false
        trailingSilence = 0
        commandPcm.clear()
    }

    private data class CommandAudio(
        val hasSpeech: Boolean,
        val pcm: List<ByteArray>,
    )

    private fun ShortArray.toLittleEndianBytes(): ByteArray = ByteArray(size * 2).also { bytes ->
        forEachIndexed { index, sample ->
            bytes[index * 2] = (sample.toInt() and 0xff).toByte()
            bytes[index * 2 + 1] = ((sample.toInt() ushr 8) and 0xff).toByte()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
    }
}

class AlayaPhoneCommandAsr(
    private val client: AlayaStreamingAsrClient,
) : PhoneCommandAsr {
    override suspend fun transcribe(pcm: Flow<ByteArray>, sessionId: String): AsrResult =
        client.transcribe(pcm, sessionId)
}

class AndroidPhoneMicrophone(private val context: Context) : PhoneMicrophone {
    override val permissionGranted: Boolean
        get() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun frames(): Flow<ShortArray> = flow {
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minimum > 0) { "Unable to determine microphone buffer size" }
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimum * 2, FRAME_SAMPLES * Short.SIZE_BYTES),
        )
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "Unable to initialize phone microphone" }
        val buffer = ShortArray(FRAME_SAMPLES)
        try {
            recorder.startRecording()
            while (true) {
                val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                check(count >= 0) { "Phone microphone read failed: $count" }
                if (count > 0) emit(buffer.copyOf(count))
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 1_600
    }
}
