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
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaStreamingAsrClient
import com.smartview.glassai.alaya.AsrResult
import com.smartview.glassai.alaya.EncryptedAlayaConnectionStore
import com.smartview.glassai.audio.AndroidPhoneMicrophone
import com.smartview.glassai.audio.PhoneCaptureEvent
import com.smartview.glassai.audio.PhoneCommandAsr
import com.smartview.glassai.audio.PhoneWakeAndCommandCapture
import com.smartview.glassai.audio.PhoneWakeDetector
import com.smartview.glassai.services.wakeword.SherpaWakeWordEngine
import com.smartview.glassai.services.wakeword.WakeWord
import com.smartview.glassai.services.wakeword.WakeWordEngine
import com.smartview.glassai.services.wakeword.WakeWordGate
import com.smartview.glassai.services.wakeword.WakeWordGateDecision
import com.smartview.glassai.services.wakeword.WakeWordListeningStatus
import com.smartview.glassai.services.wakeword.WAKE_WORD_ENABLED_KEY
import com.smartview.glassai.services.wakeword.WAKE_WORD_PREFS_NAME
import com.smartview.glassai.services.wakeword.WAKE_WORD_STATUS_KEY
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

internal fun isTerminalQuickVisionStatus(status: String?): Boolean =
    status == "finished" || status == "error"

internal fun shouldPauseWakeAudioForQuickVisionStatus(status: String?): Boolean =
    status == "started" || status == "streaming" || status == "analyzing" || status == "complete"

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
        private const val DEBOUNCE_MS = 10_000L

        const val ACTION_WAKE_WORD_DETECTED = "com.smartview.glassai.WAKE_WORD_DETECTED"
        const val EXTRA_WAKE_WORD = "wake_word"
        const val ACTION_START = "com.smartview.glassai.START_WAKE_WORD"
        const val ACTION_STOP = "com.smartview.glassai.STOP_WAKE_WORD"
        const val ACTION_LISTENING_STATUS_CHANGED = "com.smartview.glassai.WAKE_WORD_LISTENING_STATUS_CHANGED"
        const val EXTRA_LISTENING_STATUS = "wake_word_listening_status"
    }

    private val gate = WakeWordGate(DEBOUNCE_MS)
    private val lifecycleLock = Any()
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var listening = false

    private var engine: WakeWordEngine? = null
    private var capture: PhoneWakeAndCommandCapture? = null
    @Volatile private var acceptedWake = false
    private var receiverRegistered = false

    private val quickVisionStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val status = intent?.getStringExtra(QuickVisionService.EXTRA_STATUS)
            capture?.setTtsSpeaking(shouldPauseWakeAudioForQuickVisionStatus(status))
            releaseWakeWordGateForTerminalStatus(gate, status) { terminalStatus ->
                acceptedWake = false
                capture?.setTtsSpeaking(false)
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
        serviceScope.cancel()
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
            try {
                startForeground(NOTIFICATION_ID, createNotification())

                val initializedEngine = SherpaWakeWordEngine(assets)
                wakeWordEngine = initializedEngine
                Log.i(TAG, "Wake word engine initialized")
                engine = initializedEngine
                val commandCapture = PhoneWakeAndCommandCapture(
                    microphone = AndroidPhoneMicrophone(this),
                    wakeDetector = PhoneWakeDetector { samples -> initializedEngine.accept(samples) != null },
                    asr = createCommandAsr(),
                )
                capture = commandCapture
                listening = true
                serviceScope.launch { collectCaptureEvents(commandCapture) }
                serviceScope.launch { commandCapture.startListening() }
                Log.i(TAG, "Single phone microphone wake/command pipeline started")
                publishListeningStatus(WakeWordListeningStatus.LISTENING)
                true
            } catch (error: Exception) {
                Log.e(TAG, "Failed to start wake word detection", error)
                listening = false
                if (engine === wakeWordEngine) engine = null
                wakeWordEngine?.runCatching { close() }
                stopForeground(STOP_FOREGROUND_REMOVE)
                publishListeningStatus(WakeWordListeningStatus.STOPPED)
                stopSelf()
                false
            }
        }

    private suspend fun collectCaptureEvents(commandCapture: PhoneWakeAndCommandCapture) {
        commandCapture.events.collect { event ->
            when (event) {
                PhoneCaptureEvent.WakeDetected -> {
                    acceptedWake = gate.tryAcquireWithDecision(SystemClock.elapsedRealtime()) == WakeWordGateDecision.ACCEPTED
                    if (acceptedWake) sendBroadcast(
                        Intent(ACTION_WAKE_WORD_DETECTED)
                            .putExtra(EXTRA_WAKE_WORD, WakeWord.XIAO_LE.name)
                            .setPackage(packageName),
                    )
                }
                is PhoneCaptureEvent.CommandFinal -> if (acceptedWake) dispatchQuickVision(event.text)
                PhoneCaptureEvent.NoSpeech -> if (acceptedWake) dispatchQuickVision("看看这是什么")
                PhoneCaptureEvent.PhoneMicrophoneUnavailable -> {
                    Log.e(TAG, "Phone microphone unavailable")
                    publishListeningStatus(WakeWordListeningStatus.STOPPED)
                    stopSelf()
                }
            }
        }
    }

    private fun dispatchQuickVision(utterance: String) {
        val quickVisionIntent = Intent(this, QuickVisionService::class.java).apply {
            action = QuickVisionService.ACTION_CAPTURE_AND_ANALYZE
            putExtra(QuickVisionService.EXTRA_UTTERANCE, utterance)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(quickVisionIntent)
        else startService(quickVisionIntent)
    }

    private fun createCommandAsr(): PhoneCommandAsr = PhoneCommandAsr { pcm: Flow<ByteArray>, sessionId: String ->
        val credentials = EncryptedAlayaConnectionStore(this).credentials()
            ?: return@PhoneCommandAsr AsrResult("")
        AlayaStreamingAsrClient(OkHttpClient(), credentials).transcribe(pcm, sessionId)
    }

    private fun stopWakeWordDetection() {
        stopListeningResources()
        publishListeningStatus(WakeWordListeningStatus.STOPPED)
        unregisterQuickVisionStatusReceiver()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopListeningResources() {
        synchronized(lifecycleLock) {
            listening = false
            capture?.stop()
            capture = null
            engine?.runCatching { close() }
            engine = null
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
                    description = "Listening for 小乐"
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
            .setContentText("Listening for 小乐")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
