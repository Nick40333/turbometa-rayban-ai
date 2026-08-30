package com.smartview.glassai.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.smartview.glassai.services.wakeword.SherpaWakeWordEngine
import java.util.concurrent.atomic.AtomicBoolean

data class ProbeReport(
    val routeType: Int?,
    val wakeAttempts: Int,
    val wakeSuccesses: Int,
    val cameraAttempts: Int,
    val cameraSuccesses: Int,
    val criticalStreamFailures: Int,
    val unexpectedInputChanges: Int,
    val phoneBatteryDelta: Int?,
    val glassesBatteryDelta: Int?,
    val elapsedMillis: Long,
    val passed: Boolean,
)

class GlassesMicProbeState(private val startedAtMillis: Long) {
    private var routeType: Int? = null
    private var wakeAttempts = 0
    private var wakeSuccesses = 0
    private var cameraAttempts = 0
    private var cameraSuccesses = 0
    private var criticalStreamFailures = 0
    private var unexpectedInputChanges = 0
    private var phoneBatteryDelta: Int? = null
    private var glassesBatteryDelta: Int? = null

    var isAborted: Boolean = false
        private set

    @Synchronized
    fun onInputRoute(type: Int?) {
        if (type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            if (routeType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) unexpectedInputChanges++
            isAborted = true
        }
        routeType = type
    }

    @Synchronized
    fun recordWakeAttempt(success: Boolean) {
        wakeAttempts++
        if (success) wakeSuccesses++
    }

    @Synchronized
    fun recordCameraAttempt(success: Boolean) {
        cameraAttempts++
        if (success) cameraSuccesses++
    }

    @Synchronized
    fun recordCriticalStreamFailure() {
        criticalStreamFailures++
    }

    @Synchronized
    fun setBatteryDeltas(phoneDelta: Int?, glassesDelta: Int?) {
        phoneBatteryDelta = phoneDelta
        glassesBatteryDelta = glassesDelta
    }

    @Synchronized
    fun report(nowMillis: Long): ProbeReport {
        val elapsed = (nowMillis - startedAtMillis).coerceAtLeast(0)
        val passed = !isAborted &&
            routeType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
            elapsed >= MIN_DURATION_MILLIS &&
            wakeAttempts >= MIN_WAKE_ATTEMPTS &&
            wakeSuccesses * 10 >= wakeAttempts * 9 &&
            cameraAttempts >= MIN_CAMERA_ATTEMPTS &&
            cameraSuccesses == cameraAttempts &&
            criticalStreamFailures == 0 &&
            unexpectedInputChanges == 0
        return ProbeReport(
            routeType,
            wakeAttempts,
            wakeSuccesses,
            cameraAttempts,
            cameraSuccesses,
            criticalStreamFailures,
            unexpectedInputChanges,
            phoneBatteryDelta,
            glassesBatteryDelta,
            elapsed,
            passed,
        )
    }

    private companion object {
        const val MIN_DURATION_MILLIS = 10 * 60 * 1_000L
        const val MIN_WAKE_ATTEMPTS = 10
        const val MIN_CAMERA_ATTEMPTS = 10
    }
}

/** Debug-only runtime probe. It aborts instead of ever accepting a phone microphone route. */
class GlassesMicProbe(
    private val context: Context,
    private val onReport: (ProbeReport) -> Unit,
) : AutoCloseable {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val state = GlassesMicProbeState(SystemClock.elapsedRealtime())
    private val running = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var worker: Thread? = null
    private var pendingWakeAttempt = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val routeCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = verifyRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = verifyRoute()
    }

    fun start(): Result<Unit> = runCatching {
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "RECORD_AUDIO permission is required"
        }
        val sco = audioManager.availableCommunicationDevices
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: error("Ray-Ban Bluetooth SCO communication device is unavailable")
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        check(audioManager.setCommunicationDevice(sco)) { "Unable to select Bluetooth SCO communication device" }
        val modernRouteActive = waitForScoRoute(MODERN_SCO_ROUTE_TIMEOUT_MILLIS)
        if (!modernRouteActive) startLegacyScoCompatibilityRoute()
        check(waitForScoRoute(LEGACY_SCO_ROUTE_TIMEOUT_MILLIS)) {
            "Bluetooth SCO route did not become active through modern or ColorOS compatibility routing"
        }
        state.onInputRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)

        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minBuffer > 0) { "Invalid AudioRecord buffer size: $minBuffer" }
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuffer * 2, CHUNK_SAMPLES * Short.SIZE_BYTES))
            .build()
        check(record.state == AudioRecord.STATE_INITIALIZED) { "Unable to initialize glasses AudioRecord" }
        check(record.setPreferredDevice(sco)) { "Unable to bind AudioRecord to Bluetooth SCO" }
        audioManager.registerAudioDeviceCallback(routeCallback, Handler(Looper.getMainLooper()))
        wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TurboMeta:GlassesMicProbe")
            .apply { acquire(MAX_PROBE_DURATION_MILLIS) }
        audioRecord = record
        running.set(true)
        record.startRecording()
        verifyRoute()
        check(!state.isAborted) { "AudioRecord did not route to Bluetooth SCO" }
        worker = Thread({ listen(record) }, "GlassesMicProbe").also(Thread::start)
        publish()
    }.onFailure { close() }

    @Synchronized
    fun beginWakeAttempt() {
        if (pendingWakeAttempt) state.recordWakeAttempt(success = false)
        pendingWakeAttempt = true
        publish()
    }

    fun recordCameraAttempt(success: Boolean, criticalFailure: Boolean = false) {
        state.recordCameraAttempt(success)
        if (criticalFailure) state.recordCriticalStreamFailure()
        verifyRoute()
        publish()
    }

    fun currentReport(): ProbeReport = state.report(SystemClock.elapsedRealtime())

    private fun listen(record: AudioRecord) {
        val engine = SherpaWakeWordEngine(context.assets)
        val pcm = ShortArray(CHUNK_SAMPLES)
        try {
            while (running.get() && !state.isAborted) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count <= 0) {
                    if (count < 0) state.recordCriticalStreamFailure()
                    continue
                }
                verifyRoute()
                val wake = engine.accept(FloatArray(count) { pcm[it] / 32768f })
                if (wake != null) {
                    synchronized(this) {
                        if (pendingWakeAttempt) {
                            state.recordWakeAttempt(success = true)
                            pendingWakeAttempt = false
                        }
                    }
                    publish()
                }
            }
        } finally {
            engine.close()
        }
    }

    @Synchronized
    fun finishPendingWakeAttemptAsMiss() {
        if (!pendingWakeAttempt) return
        state.recordWakeAttempt(success = false)
        pendingWakeAttempt = false
        publish()
    }

    private fun verifyRoute() {
        val route = audioRecord?.routedDevice?.type ?: audioManager.communicationDevice?.type
        state.onInputRoute(route)
        if (state.isAborted) running.set(false)
        publish()
    }

    private fun waitForScoRoute(timeoutMillis: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            if (audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true
            SystemClock.sleep(SCO_ROUTE_POLL_MILLIS)
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun startLegacyScoCompatibilityRoute() {
        audioManager.startBluetoothSco()
        audioManager.isBluetoothScoOn = true
    }

    private fun publish() = onReport(currentReport())

    override fun close() {
        running.set(false)
        audioRecord?.runCatching { stop() }
        worker?.runCatching { join(1_000) }
        worker = null
        audioRecord?.release()
        audioRecord = null
        runCatching { audioManager.unregisterAudioDeviceCallback(routeCallback) }
        audioManager.clearCommunicationDevice()
        @Suppress("DEPRECATION")
        runCatching {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
        }
        audioManager.mode = AudioManager.MODE_NORMAL
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        publish()
    }

    private companion object {
        const val SAMPLE_RATE = 16_000
        const val CHUNK_SAMPLES = 1_600
        const val MAX_PROBE_DURATION_MILLIS = 15 * 60 * 1_000L
        const val MODERN_SCO_ROUTE_TIMEOUT_MILLIS = 2_500L
        const val LEGACY_SCO_ROUTE_TIMEOUT_MILLIS = 5_000L
        const val SCO_ROUTE_POLL_MILLIS = 100L
    }
}
