package com.smartview.glassai.services

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import com.smartview.glassai.services.wakeword.SherpaWakeWordEngine
import com.smartview.glassai.services.wakeword.WakeWord
import com.smartview.glassai.services.wakeword.WakeWordEngine
import com.smartview.glassai.services.wakeword.WakeWordGate
import com.smartview.glassai.services.wakeword.WakeWordGateDecision
import com.smartview.glassai.services.wakeword.WakeWordListeningStatus
import com.smartview.glassai.services.wakeword.WAKE_WORD_ENABLED_KEY
import com.smartview.glassai.services.wakeword.WAKE_WORD_PREFS_NAME
import com.smartview.glassai.services.wakeword.WAKE_WORD_STATUS_KEY

internal fun isTerminalQuickVisionStatus(status: String?): Boolean =
    status == "finished" || status == "error"

internal fun releaseWakeWordGateForTerminalStatus(
    gate: WakeWordGate,
    status: String?,
    onReleased: (String) -> Unit = {},
): Boolean {
    val terminalStatus = status ?: return false
    if (!isTerminalQuickVisionStatus(terminalStatus)) return false
    if (!gate.release()) return false
    onReleased(terminalStatus)
    return true
}

internal fun dispatchWakeWord(
    gate: WakeWordGate,
    nowMs: Long,
    dispatch: () -> Unit,
    onGateDecision: (WakeWordGateDecision) -> Unit = {},
    onSuccess: () -> Unit = {},
    onFailure: (Exception) -> Unit = {},
): Boolean {
    val decision = gate.tryAcquireWithDecision(nowMs)
    onGateDecision(decision)
    if (decision != WakeWordGateDecision.ACCEPTED) return false

    return try {
        dispatch()
        onSuccess()
        true
    } catch (error: Exception) {
        gate.release()
        onFailure(error)
        false
    }
}

internal class ZeroReadBackoff(private val maxDelayMs: Long = 64L) {
    private var nextDelayMs = 1L

    init {
        require(maxDelayMs > 0) { "maxDelayMs must be positive" }
    }

    fun nextDelayMs(): Long = nextDelayMs.also {
        nextDelayMs = (nextDelayMs * 2).coerceAtMost(maxDelayMs)
    }

    fun reset() {
        nextDelayMs = 1L
    }
}

class WakeWordService : Service() {

    companion object {
        private const val TAG = "WakeWordService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "wake_word_channel"
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 1_600
        private const val DEBOUNCE_MS = 10_000L
        private const val WORKER_JOIN_TIMEOUT_MS = 2_000L

        const val ACTION_WAKE_WORD_DETECTED = "com.smartview.glassai.WAKE_WORD_DETECTED"
        const val EXTRA_WAKE_WORD = "wake_word"
        const val ACTION_START = "com.smartview.glassai.START_WAKE_WORD"
        const val ACTION_STOP = "com.smartview.glassai.STOP_WAKE_WORD"
        const val ACTION_LISTENING_STATUS_CHANGED = "com.smartview.glassai.WAKE_WORD_LISTENING_STATUS_CHANGED"
        const val EXTRA_LISTENING_STATUS = "wake_word_listening_status"
    }

    private val gate = WakeWordGate(DEBOUNCE_MS)
    private val lifecycleLock = Any()

    @Volatile
    private var listening = false

    private var audioRecord: AudioRecord? = null
    private var engine: WakeWordEngine? = null
    private var listeningThread: Thread? = null
    private var receiverRegistered = false

    private val quickVisionStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val status = intent?.getStringExtra(QuickVisionService.EXTRA_STATUS)
            releaseWakeWordGateForTerminalStatus(gate, status) { terminalStatus ->
                Log.i(TAG, "Wake word gate released after Quick Vision status=$terminalStatus")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerQuickVisionStatusReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            publishListeningStatus(
                status = WakeWordListeningStatus.STOPPED,
                desiredEnabled = false,
            )
            stopWakeWordDetection()
            return START_NOT_STICKY
        }

        return if (startWakeWordDetection()) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        stopListeningResources()
        publishListeningStatus(WakeWordListeningStatus.STOPPED)
        unregisterQuickVisionStatusReceiver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startWakeWordDetection(): Boolean = synchronized(lifecycleLock) {
            if (listening) {
                publishListeningStatus(WakeWordListeningStatus.LISTENING)
                return@synchronized true
            }

            publishListeningStatus(WakeWordListeningStatus.STARTING)

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "Microphone permission not granted")
                publishListeningStatus(WakeWordListeningStatus.STOPPED)
                stopSelf()
                return@synchronized false
            }

            var wakeWordEngine: WakeWordEngine? = null
            var record: AudioRecord? = null
            try {
                startForeground(NOTIFICATION_ID, createNotification())

                val initializedEngine = SherpaWakeWordEngine(assets)
                wakeWordEngine = initializedEngine
                Log.i(TAG, "Wake word engine initialized")
                val minBufferSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                check(minBufferSize > 0) { "Unable to determine microphone buffer size: $minBufferSize" }

                val initializedRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBufferSize * 2, CHUNK_SAMPLES * Short.SIZE_BYTES),
                )
                record = initializedRecord
                check(initializedRecord.state == AudioRecord.STATE_INITIALIZED) { "Unable to initialize microphone" }

                initializedRecord.startRecording()
                Log.i(TAG, "Wake word AudioRecord initialized and started")
                engine = initializedEngine
                audioRecord = initializedRecord
                listening = true
                listeningThread = Thread(
                    { listenForWakeWords(initializedRecord, initializedEngine) },
                    "WakeWordListener",
                ).also(Thread::start)
                Log.i(TAG, "Wake word listener worker started")
                publishListeningStatus(WakeWordListeningStatus.LISTENING)
                true
            } catch (error: Exception) {
                Log.e(TAG, "Failed to start wake word detection", error)
                listening = false
                if (audioRecord === record) audioRecord = null
                if (engine === wakeWordEngine) engine = null
                listeningThread = null
                record?.runCatching { stop() }
                record?.runCatching { release() }
                wakeWordEngine?.runCatching { close() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                publishListeningStatus(WakeWordListeningStatus.STOPPED)
                stopSelf()
                false
            }
        }

    private fun listenForWakeWords(record: AudioRecord, wakeWordEngine: WakeWordEngine) {
        val pcm = ShortArray(CHUNK_SAMPLES)
        val zeroReadBackoff = ZeroReadBackoff()
        try {
            while (listening) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count == 0) {
                    try {
                        Thread.sleep(zeroReadBackoff.nextDelayMs())
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                    continue
                }
                if (count < 0) {
                    if (listening) Log.e(TAG, "Wake word microphone read failed: $count")
                    break
                }
                zeroReadBackoff.reset()

                val samples = FloatArray(count) { index -> pcm[index] / 32768.0f }
                val wakeWord = wakeWordEngine.accept(samples) ?: continue
                onWakeWordDetected(wakeWord)
            }
        } catch (error: IllegalStateException) {
            if (listening) Log.e(TAG, "Wake word microphone stopped unexpectedly", error)
        } catch (error: Exception) {
            if (listening) Log.e(TAG, "Wake word listener failed", error)
        } finally {
            wakeWordEngine.runCatching { close() }
                .onFailure { Log.e(TAG, "Failed to close wake word engine", it) }
        }

        if (listening) stopSelf()
    }

    private fun onWakeWordDetected(wakeWord: WakeWord) {
        dispatchWakeWord(
            gate = gate,
            nowMs = SystemClock.elapsedRealtime(),
            dispatch = {
                sendBroadcast(
                    Intent(ACTION_WAKE_WORD_DETECTED)
                        .putExtra(EXTRA_WAKE_WORD, wakeWord.name)
                        .setPackage(packageName),
                )

                val quickVisionIntent = Intent(this, QuickVisionService::class.java).apply {
                    action = QuickVisionService.ACTION_CAPTURE_AND_ANALYZE
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(quickVisionIntent)
                } else {
                    startService(quickVisionIntent)
                }
            },
            onGateDecision = { decision ->
                if (decision == WakeWordGateDecision.ACCEPTED) {
                    Log.i(TAG, "Wake word gate accepted label=${wakeWord.name}")
                } else {
                    Log.i(TAG, "Wake word gate rejected label=${wakeWord.name} reason=$decision")
                }
            },
            onSuccess = {
                Log.i(TAG, "Wake word Quick Vision dispatch succeeded label=${wakeWord.name}")
            },
            onFailure = { error ->
                Log.e(TAG, "Wake word Quick Vision dispatch failed label=${wakeWord.name}", error)
            },
        )
    }

    private fun stopWakeWordDetection() {
        stopListeningResources()
        publishListeningStatus(WakeWordListeningStatus.STOPPED)
        unregisterQuickVisionStatusReceiver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopListeningResources() {
        val resources = synchronized(lifecycleLock) {
            listening = false
            val record = audioRecord
            audioRecord = null
            record?.runCatching { stop() }
            record?.runCatching { release() }

            val worker = listeningThread
            listeningThread = null
            engine = null
            worker
        }

        resources?.let { worker ->
            val completed = runCatching {
                worker.join(WORKER_JOIN_TIMEOUT_MS)
                !worker.isAlive
            }.getOrElse {
                Log.e(TAG, "Interrupted while waiting for wake word worker", it)
                false
            }
            if (!completed) Log.w(TAG, "Wake word worker did not stop before timeout")
        }
    }

    private fun registerQuickVisionStatusReceiver() {
        val filter = IntentFilter(QuickVisionService.ACTION_QUICK_VISION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(quickVisionStatusReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(quickVisionStatusReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun unregisterQuickVisionStatusReceiver() {
        if (!receiverRegistered) return
        unregisterReceiver(quickVisionStatusReceiver)
        receiverRegistered = false
    }

    private fun publishListeningStatus(
        status: WakeWordListeningStatus,
        desiredEnabled: Boolean? = null,
    ) {
        val preferences = getSharedPreferences(WAKE_WORD_PREFS_NAME, MODE_PRIVATE)
        preferences.edit().apply {
            putString(WAKE_WORD_STATUS_KEY, status.name)
            desiredEnabled?.let { putBoolean(WAKE_WORD_ENABLED_KEY, it) }
        }.apply()

        sendBroadcast(
            Intent(ACTION_LISTENING_STATUS_CHANGED)
                .putExtra(EXTRA_LISTENING_STATUS, status.name)
                .setPackage(packageName),
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Wake word listening",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Listening for Lake, 小乐, or alaya"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun createNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Quick Vision Active")
            .setContentText("Listening for Lake / 小乐 / alaya")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
