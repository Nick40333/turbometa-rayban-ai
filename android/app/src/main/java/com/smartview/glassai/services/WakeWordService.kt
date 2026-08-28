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

internal fun isTerminalQuickVisionStatus(status: String?): Boolean =
    status == "finished" || status == "error"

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
            if (isTerminalQuickVisionStatus(status)) {
                gate.release()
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
            stopWakeWordDetection()
            return START_NOT_STICKY
        }

        startWakeWordDetection()
        return START_STICKY
    }

    override fun onDestroy() {
        stopListeningResources()
        unregisterQuickVisionStatusReceiver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun startWakeWordDetection() {
        synchronized(lifecycleLock) {
            if (listening) return

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "Microphone permission not granted")
                stopSelf()
                return
            }

            startForeground(NOTIFICATION_ID, createNotification())

            var unownedEngine: WakeWordEngine? = null
            var unownedRecord: AudioRecord? = null
            try {
                val wakeWordEngine = SherpaWakeWordEngine(assets)
                unownedEngine = wakeWordEngine
                val minBufferSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                check(minBufferSize > 0) { "Unable to determine microphone buffer size: $minBufferSize" }

                val record = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBufferSize * 2, CHUNK_SAMPLES * Short.SIZE_BYTES),
                )
                unownedRecord = record
                check(record.state == AudioRecord.STATE_INITIALIZED) { "Unable to initialize microphone" }

                engine = wakeWordEngine
                audioRecord = record
                listening = true
                record.startRecording()
                listeningThread = Thread(
                    { listenForWakeWords(record, wakeWordEngine) },
                    "WakeWordListener",
                ).also(Thread::start)
            } catch (error: Exception) {
                Log.e(TAG, "Failed to start wake word detection", error)
                if (audioRecord !== unownedRecord) unownedRecord?.runCatching { release() }
                if (engine !== unownedEngine) unownedEngine?.runCatching { close() }
                stopListeningResources()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun listenForWakeWords(record: AudioRecord, wakeWordEngine: WakeWordEngine) {
        val pcm = ShortArray(CHUNK_SAMPLES)
        try {
            while (listening) {
                val count = record.read(pcm, 0, pcm.size, AudioRecord.READ_BLOCKING)
                if (count == 0) continue
                if (count < 0) {
                    if (listening) Log.e(TAG, "Wake word microphone read failed: $count")
                    break
                }

                val samples = FloatArray(count) { index -> pcm[index] / 32768.0f }
                val wakeWord = wakeWordEngine.accept(samples) ?: continue
                onWakeWordDetected(wakeWord)
            }
        } catch (error: IllegalStateException) {
            if (listening) Log.e(TAG, "Wake word microphone stopped unexpectedly", error)
        } catch (error: Exception) {
            if (listening) Log.e(TAG, "Wake word listener failed", error)
        }

        if (listening) stopSelf()
    }

    private fun onWakeWordDetected(wakeWord: WakeWord) {
        if (!gate.tryAcquire(SystemClock.elapsedRealtime())) return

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
    }

    private fun stopWakeWordDetection() {
        stopListeningResources()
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
            val wakeWordEngine = engine
            engine = null
            worker to wakeWordEngine
        }

        resources.first?.runCatching { join(WORKER_JOIN_TIMEOUT_MS) }
        resources.second?.runCatching { close() }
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
