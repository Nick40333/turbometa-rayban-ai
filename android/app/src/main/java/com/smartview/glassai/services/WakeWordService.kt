package com.smartview.glassai.services

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaConnectionState
import com.smartview.glassai.alaya.AlayaGatewayClient
import com.smartview.glassai.alaya.AlayaStreamingAsrClient
import com.smartview.glassai.alaya.EncryptedAlayaConnectionStore
import com.smartview.glassai.audio.AndroidPhoneMicrophone
import com.smartview.glassai.audio.CredentialRefreshingPhoneCommandAsr
import com.smartview.glassai.audio.PhoneCaptureEvent
import com.smartview.glassai.audio.PhoneCommandAsr
import com.smartview.glassai.audio.PhoneWakeAndCommandCapture
import com.smartview.glassai.audio.PhoneWakeDetector
import com.smartview.glassai.services.tts.AndroidTtsEngineFactory
import com.smartview.glassai.services.tts.HandlerTtsScheduler
import com.smartview.glassai.services.tts.TtsCoordinator
import com.smartview.glassai.services.tts.TtsEngineCandidate
import com.smartview.glassai.services.tts.TtsEngineSelector
import com.smartview.glassai.services.voice.AlayaConversationClient
import com.smartview.glassai.services.voice.ApplicationVoiceActionOutcomeBus
import com.smartview.glassai.services.voice.AlayaTaskTracker
import com.smartview.glassai.services.voice.CoroutineAlayaTrackingRetryScheduler
import com.smartview.glassai.services.voice.CredentialRefreshingVoiceSessionGateway
import com.smartview.glassai.services.voice.DataStoreAlayaTrackingQueueStore
import com.smartview.glassai.services.voice.DataStoreVoiceShortcutStore
import com.smartview.glassai.services.voice.ManagedVoiceSessionTts
import com.smartview.glassai.services.voice.VoiceActionDispatcher
import com.smartview.glassai.services.voice.VoiceSessionActionDispatcher
import com.smartview.glassai.services.voice.VoiceSessionCapture
import com.smartview.glassai.services.voice.VoiceSessionGate
import com.smartview.glassai.services.voice.VoiceSessionRuntime
import com.smartview.glassai.services.voice.VoiceSessionTracker
import com.smartview.glassai.services.voice.VoiceSessionNotificationPresenter
import com.smartview.glassai.services.wakeword.ApplicationVoiceAudioOwnershipController
import com.smartview.glassai.services.wakeword.SherpaWakeWordEngine
import com.smartview.glassai.services.wakeword.DetachedVoicePipeline
import com.smartview.glassai.services.wakeword.VoicePipelineLifecycle
import com.smartview.glassai.services.wakeword.VoicePipelineStopResult
import com.smartview.glassai.services.wakeword.VoiceServiceStopController
import com.smartview.glassai.services.wakeword.WakeWord
import com.smartview.glassai.services.wakeword.WakeWordEngine
import com.smartview.glassai.services.wakeword.WakeWordGate
import com.smartview.glassai.services.wakeword.WakeWordGateDecision
import com.smartview.glassai.services.wakeword.WakeWordListeningStatus
import com.smartview.glassai.services.wakeword.WakeAudioRoute
import com.smartview.glassai.services.wakeword.WAKE_WORD_ENABLED_KEY
import com.smartview.glassai.services.wakeword.WAKE_WORD_PREFS_NAME
import com.smartview.glassai.services.wakeword.WAKE_WORD_STATUS_KEY
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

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
        private const val TTS_INITIALIZATION_TIMEOUT_MS = 10_000L
        private const val TTS_UTTERANCE_TIMEOUT_MS = 30_000L
        private const val DESTROY_CLEANUP_TIMEOUT_MS = 1_500L

        private val sharedPipelineLifecycle = VoicePipelineLifecycle()

        const val ACTION_WAKE_WORD_DETECTED = "com.smartview.glassai.WAKE_WORD_DETECTED"
        const val EXTRA_WAKE_WORD = "wake_word"
        const val ACTION_START = "com.smartview.glassai.START_WAKE_WORD"
        const val ACTION_STOP = "com.smartview.glassai.STOP_WAKE_WORD"
        const val ACTION_LISTENING_STATUS_CHANGED = "com.smartview.glassai.WAKE_WORD_LISTENING_STATUS_CHANGED"
        const val EXTRA_LISTENING_STATUS = "wake_word_listening_status"
    }

    private val gate = WakeWordGate(DEBOUNCE_MS)
    private val lifecycleLock = Any()
    private val pipelineLifecycle = sharedPipelineLifecycle
    private val wakeAudioRoute = object : WakeAudioRoute {
        override suspend fun pauseForLiveAi() {
            startGeneration.incrementAndGet()
            if (::voiceRuntime.isInitialized) {
                voiceRuntime.releaseAudioForLiveAi()
            }
            pipelineLifecycle.stop {
                detachVoicePipeline(includeServiceJobs = false)
            }
            if (!destroyed.get()) {
                publishListeningStatus(WakeWordListeningStatus.PAUSED_FOR_LIVE_AI)
            }
        }

        override suspend fun resumeAfterLiveAiIfEnabled() {
            if (destroyed.get()) return
            val enabled = getSharedPreferences(WAKE_WORD_PREFS_NAME, MODE_PRIVATE)
                .getBoolean(WAKE_WORD_ENABLED_KEY, false)
            if (!enabled) {
                publishListeningStatus(WakeWordListeningStatus.STOPPED)
                return
            }

            val generation = startGeneration.incrementAndGet()
            publishListeningStatus(WakeWordListeningStatus.STARTING)
            val start = pipelineLifecycle.start {
                !destroyed.get() &&
                    startGeneration.get() == generation &&
                    !ApplicationVoiceAudioOwnershipController.instance.isLiveAiActive &&
                    startWakeWordDetection()
            }
            serviceScope.launch {
                val started = runCatching { start.await() }.getOrDefault(false)
                if (!destroyed.get() && startGeneration.get() == generation) {
                    publishListeningStatus(
                        if (started) WakeWordListeningStatus.LISTENING
                        else if (ApplicationVoiceAudioOwnershipController.instance.isLiveAiActive) {
                            WakeWordListeningStatus.PAUSED_FOR_LIVE_AI
                        } else {
                            WakeWordListeningStatus.STOPPED
                        },
                    )
                }
            }
        }
    }
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val teardownJob = SupervisorJob()
    private val teardownScope = CoroutineScope(Dispatchers.IO + teardownJob)
    private val destroyed = AtomicBoolean(false)
    private val startGeneration = AtomicLong(0L)
    private val stopController = VoiceServiceStopController(
        scope = teardownScope,
        mainDispatcher = Dispatchers.Main.immediate,
        teardown = {
            pipelineLifecycle.stop {
                detachVoicePipeline(includeServiceJobs = false)
            }
        },
        finish = { startId ->
            if (destroyed.get()) {
                false
            } else {
                stopSelfResult(startId).also { stopped ->
                    if (stopped) stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        },
    )

    @Volatile
    private var listening = false

    private var engine: WakeWordEngine? = null
    private var capture: PhoneWakeAndCommandCapture? = null
    private var captureEventsJob: Job? = null
    private var captureListeningJob: Job? = null
    private var gatewayStateJob: Job? = null
    private var serviceResourcesDetached = false

    private lateinit var httpClient: OkHttpClient
    private lateinit var connectionStore: EncryptedAlayaConnectionStore
    private lateinit var alayaGateway: AlayaGatewayClient
    private lateinit var ttsCoordinator: TtsCoordinator
    private lateinit var voiceRuntime: VoiceSessionRuntime
    private lateinit var sessionNotificationPresenter: VoiceSessionNotificationPresenter

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        ApplicationVoiceAudioOwnershipController.instance.registerWakeRoute(wakeAudioRoute)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            startGeneration.incrementAndGet()
            publishListeningStatus(
                status = WakeWordListeningStatus.STOPPED,
                desiredEnabled = false,
            )
            stopController.requestStop(startId)
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, createNotification())
        val generation = startGeneration.incrementAndGet()
        try {
            if (!::voiceRuntime.isInitialized) initializeVoiceRuntime()
            if (ApplicationVoiceAudioOwnershipController.instance.isLiveAiActive) {
                publishListeningStatus(WakeWordListeningStatus.PAUSED_FOR_LIVE_AI)
                return START_STICKY
            }
            publishListeningStatus(WakeWordListeningStatus.STARTING)
            val start = pipelineLifecycle.start {
                if (
                    destroyed.get() ||
                    startGeneration.get() != generation ||
                    ApplicationVoiceAudioOwnershipController.instance.isLiveAiActive
                ) {
                    false
                } else {
                    startWakeWordDetection()
                }
            }
            serviceScope.launch {
                val started = runCatching { start.await() }.getOrDefault(false)
                withContext(Dispatchers.Main.immediate) {
                    if (destroyed.get() || startGeneration.get() != generation) return@withContext
                    if (started) {
                        publishListeningStatus(WakeWordListeningStatus.LISTENING)
                    } else if (ApplicationVoiceAudioOwnershipController.instance.isLiveAiActive) {
                        publishListeningStatus(WakeWordListeningStatus.PAUSED_FOR_LIVE_AI)
                    } else {
                        publishListeningStatus(WakeWordListeningStatus.STOPPED)
                        if (stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE)
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Failed to initialize wake word service", error)
            publishListeningStatus(WakeWordListeningStatus.STOPPED)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed.set(true)
        startGeneration.incrementAndGet()
        ApplicationVoiceAudioOwnershipController.instance.unregisterWakeRoute(wakeAudioRoute)
        teardownJob.cancel()
        try {
            val stopResult = runCatching {
                runBlocking {
                    pipelineLifecycle.stop(timeoutMs = DESTROY_CLEANUP_TIMEOUT_MS) {
                        detachVoicePipeline(includeServiceJobs = true, rootJob = serviceJob)
                    }
                }
            }.getOrNull()
            if (stopResult is VoicePipelineStopResult.DeferredCleanup) {
                Log.w(TAG, "Voice pipeline cleanup deferred until the audio producer exits")
            }
            runCatching { publishListeningStatus(WakeWordListeningStatus.STOPPED) }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        } finally {
            super.onDestroy()
        }
    }

    private fun initializeVoiceRuntime() {
        httpClient = OkHttpClient()
        connectionStore = EncryptedAlayaConnectionStore(this)
        alayaGateway = AlayaGatewayClient(httpClient)
        val conversation = AlayaConversationClient(alayaGateway)
        sessionNotificationPresenter = VoiceSessionNotificationPresenter(
            nowMs = SystemClock::elapsedRealtime,
            publish = ::updateSessionNotification,
        )
        val tracker = AlayaTaskTracker(
            conversation = conversation,
            queue = DataStoreAlayaTrackingQueueStore(this),
            retryScheduler = CoroutineAlayaTrackingRetryScheduler(serviceScope),
        )
        initializeTts()

        val capturePort = object : VoiceSessionCapture {
            override fun pauseForTts() {
                capture?.pauseForTts()
            }

            override fun resumeCommandCapture() {
                capture?.resumeCommandCapture()
            }

            override fun finishCurrentCommand() {
                capture?.finishCurrentCommand()
            }

            override fun close() {
                capture?.stop()
            }
        }
        val ttsPort = ManagedVoiceSessionTts(
            enqueue = { text, terminal ->
                ttsCoordinator.speakAndWait(text, Locale.SIMPLIFIED_CHINESE) { terminal() }
            },
            cancel = ttsCoordinator::cancelUtterance,
            destroy = ttsCoordinator::destroy,
        )
        val trackerPort = object : VoiceSessionTracker {
            override suspend fun track(event: com.smartview.glassai.services.voice.AlayaTrackingEvent) {
                tracker.track(event)
            }

            override suspend fun replayPending() {
                tracker.replayPending()
            }

            override suspend fun replayPendingImmediately() {
                tracker.replayPendingImmediately()
            }
        }
        val sharedDispatcher = VoiceActionDispatcher.getInstance(applicationContext)
        val dispatcherPort = VoiceSessionActionDispatcher { action, sessionId ->
            sharedDispatcher.dispatchWithReceipt(action, sessionId)
        }
        val gatewayPort = CredentialRefreshingVoiceSessionGateway(
            credentials = connectionStore::credentials,
            isReady = { alayaGateway.state.value == AlayaConnectionState.READY },
            connectWith = { credentials ->
                val localDeviceId = Settings.Secure.getString(
                    contentResolver,
                    Settings.Secure.ANDROID_ID,
                ) ?: "turbometa-android"
                alayaGateway.connect(credentials, localDeviceId)
            },
            closeWith = alayaGateway::close,
        )

        voiceRuntime = VoiceSessionRuntime(
            shortcutStore = DataStoreVoiceShortcutStore(this),
            conversation = conversation,
            tracker = trackerPort,
            dispatcher = dispatcherPort,
            gateway = gatewayPort,
            capture = capturePort,
            tts = ttsPort,
            gate = VoiceSessionGate { gate.release() },
            actionOutcomes = ApplicationVoiceActionOutcomeBus,
            display = sessionNotificationPresenter,
        )
        voiceRuntime.start()
        gatewayStateJob = serviceScope.launch {
            alayaGateway.state.collect(voiceRuntime::onGatewayState)
        }
    }

    private fun initializeTts() {
        val configuredDefault = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.TTS_DEFAULT_SYNTH,
        )
        val candidates = TtsEngineSelector.orderedCandidates(
            configuredDefaultEngine = configuredDefault,
            installedEngines = discoverTtsEngines(),
        )
        ttsCoordinator = TtsCoordinator(
            candidates = candidates.map(TtsEngineCandidate::packageName),
            factory = AndroidTtsEngineFactory(this),
            scheduler = HandlerTtsScheduler(Handler(Looper.getMainLooper())),
            systemPromptLocale = Locale.SIMPLIFIED_CHINESE,
            outputLocale = Locale.SIMPLIFIED_CHINESE,
            initTimeoutMs = TTS_INITIALIZATION_TIMEOUT_MS,
            utteranceTimeoutMs = TTS_UTTERANCE_TIMEOUT_MS,
            onUnavailable = {
                Log.e(TAG, "No enabled TTS engine supports the voice-session locale")
            },
        )
        ttsCoordinator.start()
    }

    private fun discoverTtsEngines(): List<TtsEngineCandidate> = packageManager
        .queryIntentServices(
            Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
            PackageManager.MATCH_ALL,
        )
        .map { resolveInfo ->
            val serviceInfo = resolveInfo.serviceInfo
            TtsEngineCandidate(
                packageName = serviceInfo.packageName,
                enabled = serviceInfo.enabled && serviceInfo.applicationInfo.enabled,
            )
        }
        .distinctBy(TtsEngineCandidate::packageName)

    private fun startWakeWordDetection(): Boolean = synchronized(lifecycleLock) {
        if (listening) {
            return@synchronized true
        }

        if (
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Microphone permission not granted")
            return@synchronized false
        }

        var wakeWordEngine: WakeWordEngine? = null
        try {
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
            captureEventsJob = serviceScope.launch { collectCaptureEvents(commandCapture) }
            captureListeningJob = serviceScope.launch { commandCapture.startListening() }
            Log.i(TAG, "Single phone microphone wake/command pipeline started")
            true
        } catch (error: Exception) {
            Log.e(TAG, "Failed to start wake word detection", error)
            listening = false
            if (engine === wakeWordEngine) engine = null
            wakeWordEngine?.runCatching { close() }
            false
        }
    }

    private suspend fun collectCaptureEvents(commandCapture: PhoneWakeAndCommandCapture) {
        commandCapture.events.collect { event ->
            when (event) {
                PhoneCaptureEvent.WakeDetected -> {
                    val accepted = gate.tryAcquireWithDecision(SystemClock.elapsedRealtime()) ==
                        WakeWordGateDecision.ACCEPTED
                    if (accepted) {
                        sendBroadcast(
                            Intent(ACTION_WAKE_WORD_DETECTED)
                                .putExtra(EXTRA_WAKE_WORD, WakeWord.XIAO_LE.name)
                                .setPackage(packageName),
                        )
                        voiceRuntime.onWake(UUID.randomUUID().toString())
                    } else {
                        commandCapture.finishCurrentCommand()
                    }
                }
                is PhoneCaptureEvent.CommandFinal -> voiceRuntime.onCommand(event.text)
                PhoneCaptureEvent.NoSpeech -> voiceRuntime.onNoSpeech()
                PhoneCaptureEvent.AsrUnavailable -> voiceRuntime.onAsrUnavailable()
                PhoneCaptureEvent.PhoneMicrophoneUnavailable -> {
                    Log.e(TAG, "Phone microphone unavailable")
                    publishListeningStatus(WakeWordListeningStatus.STOPPED)
                    stopSelf()
                }
            }
        }
    }

    private fun createCommandAsr(): PhoneCommandAsr = CredentialRefreshingPhoneCommandAsr(
        credentials = connectionStore::credentials,
        transcribeWith = { credentials, pcm, sessionId ->
            AlayaStreamingAsrClient(httpClient, credentials).transcribe(pcm, sessionId)
        },
    )

    private fun detachVoicePipeline(
        includeServiceJobs: Boolean,
        rootJob: Job? = null,
    ): DetachedVoicePipeline =
        synchronized(lifecycleLock) {
            listening = false
            val detachedCapture = capture
            val detachedEngine = engine
            val jobs = buildList {
                captureEventsJob?.let(::add)
                captureListeningJob?.let(::add)
                if (includeServiceJobs) {
                    gatewayStateJob?.let(::add)
                    rootJob?.let(::add)
                }
            }
            captureEventsJob = null
            captureListeningJob = null
            if (includeServiceJobs) gatewayStateJob = null
            capture = null
            engine = null
            val unblockActions = buildList {
                detachedCapture?.let { commandCapture ->
                    add { commandCapture.requestMicrophoneStop() }
                }
            }
            val closeActions = buildList<suspend () -> Unit> {
                detachedCapture?.let { commandCapture ->
                    add { commandCapture.stop() }
                }
                detachedEngine?.let { wakeWordEngine ->
                    add { wakeWordEngine.close() }
                }
                if (includeServiceJobs && !serviceResourcesDetached) {
                    serviceResourcesDetached = true
                    if (::voiceRuntime.isInitialized) {
                        val runtime = voiceRuntime
                        add { runtime.close() }
                    } else {
                        if (::alayaGateway.isInitialized) {
                            val gateway = alayaGateway
                            add { gateway.close() }
                        }
                        if (::ttsCoordinator.isInitialized) {
                            val tts = ttsCoordinator
                            add { tts.destroy() }
                        }
                    }
                    if (::httpClient.isInitialized) {
                        val client = httpClient
                        add { client.connectionPool.evictAll() }
                        add { client.dispatcher.executorService.shutdown() }
                    }
                }
            }
            DetachedVoicePipeline(
                unblockActions = unblockActions,
                jobs = jobs,
                closeActions = closeActions,
            )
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

    private fun updateSessionNotification(text: String?) {
        Handler(Looper.getMainLooper()).post {
            if (!destroyed.get()) {
                getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID,
                    createNotification(text),
                )
            }
        }
    }

    private fun createNotification(sessionText: String? = null): Notification {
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
            .setContentTitle(getString(R.string.wakeword_notification_title))
            .setContentText(
                sessionText ?: getString(R.string.wakeword_notification_listening),
            )
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.wakeword_notification_stop), stopIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
