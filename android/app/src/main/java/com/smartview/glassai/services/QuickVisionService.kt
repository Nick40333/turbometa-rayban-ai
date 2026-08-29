package com.smartview.glassai.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.core.app.NotificationCompat
import com.meta.wearable.dat.camera.StreamSession
import com.meta.wearable.dat.camera.startStreamSession
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamSessionState
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaConnectionState
import com.smartview.glassai.alaya.AlayaGatewayClient
import com.smartview.glassai.alaya.AlayaVisionOrchestrator
import com.smartview.glassai.alaya.AndroidBitmapImageEncoder
import com.smartview.glassai.alaya.EncryptedAlayaConnectionStore
import com.smartview.glassai.alaya.GatewayAlayaVisionPort
import com.smartview.glassai.alaya.TurboMetaFallbackVisionAdapter
import com.smartview.glassai.alaya.VisionTierRouter
import com.smartview.glassai.data.QuickVisionStorage
import com.smartview.glassai.managers.APIProviderManager
import com.smartview.glassai.managers.QuickVisionModeManager
import com.smartview.glassai.services.tts.AndroidTtsEngineFactory
import com.smartview.glassai.services.tts.HandlerTtsScheduler
import com.smartview.glassai.services.tts.TtsCoordinator
import com.smartview.glassai.services.tts.TtsEngineCandidate
import com.smartview.glassai.services.tts.TtsEngineSelector
import com.smartview.glassai.services.tts.TtsEvent
import com.smartview.glassai.services.tts.TtsStatus
import com.smartview.glassai.services.tts.TtsUtteranceOutcome
import com.smartview.glassai.utils.APIKeyManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Quick Vision Service
 * Background service for capturing and analyzing images from the glasses camera
 * Flow: Start stream → Capture photo → Stop stream → Analyze with Vision API → TTS announce
 * 1:1 port from iOS QuickVisionService
 */
class QuickVisionService : Service() {

    companion object {
        private const val TAG = "QuickVisionService"
        private const val NOTIFICATION_ID = 1002
        private const val CHANNEL_ID = "quick_vision_channel"
        private const val TTS_INITIALIZATION_TIMEOUT_MS = 10_000L
        private const val TTS_UTTERANCE_TIMEOUT_MS = 30_000L

        // Service actions
        const val ACTION_CAPTURE_AND_ANALYZE = "com.smartview.glassai.CAPTURE_AND_ANALYZE"
        const val ACTION_STOP = "com.smartview.glassai.STOP_QUICK_VISION"

        // Broadcast actions
        const val ACTION_ANALYSIS_COMPLETE = "com.smartview.glassai.ANALYSIS_COMPLETE"
        const val ACTION_QUICK_VISION_STATUS = "com.smartview.glassai.QUICK_VISION_STATUS"
        const val EXTRA_RESULT = "analysis_result"
        const val EXTRA_ERROR = "analysis_error"
        const val EXTRA_STATUS = "status"
        const val EXTRA_UTTERANCE = "utterance"
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var ttsCoordinator: TtsCoordinator
    private var serviceDestroyed = false
    private lateinit var apiKeyManager: APIKeyManager
    private lateinit var providerManager: APIProviderManager
    private lateinit var visionService: VisionAPIService
    private lateinit var quickVisionStorage: QuickVisionStorage
    private lateinit var modeManager: QuickVisionModeManager
    private lateinit var alayaStore: EncryptedAlayaConnectionStore
    private lateinit var alayaHttpClient: OkHttpClient
    private lateinit var alayaGateway: AlayaGatewayClient
    private lateinit var alayaResources: QuickVisionAlayaResources
    private lateinit var analysisCoordinator: QuickVisionAnalysisCoordinator<Bitmap>
    private val mainHandler = Handler(Looper.getMainLooper())
    private var systemLocale: Locale = Locale.getDefault()  // 系统语言，用于状态提示
    private var outputLocale: Locale = Locale.US  // 输出语言，用于AI回复

    // DAT SDK components
    private val deviceSelector = AutoDeviceSelector()
    private var streamSession: StreamSession? = null
    private var videoJob: Job? = null
    private var stateJob: Job? = null
    private var capturedFrame: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service onCreate")
        createNotificationChannel()

        apiKeyManager = APIKeyManager.getInstance(this)
        providerManager = APIProviderManager.getInstance(this)
        visionService = VisionAPIService(apiKeyManager, providerManager, this)
        quickVisionStorage = QuickVisionStorage.getInstance(this)
        modeManager = QuickVisionModeManager.getInstance(this)
        alayaStore = EncryptedAlayaConnectionStore(this)
        alayaHttpClient = OkHttpClient()
        alayaGateway = AlayaGatewayClient(alayaHttpClient)
        alayaResources = QuickVisionAlayaResources(
            closeGateway = { alayaGateway.close() },
            evictConnections = { alayaHttpClient.connectionPool.evictAll() },
            shutdownDispatcher = { alayaHttpClient.dispatcher.executorService.shutdown() },
        )
        val alayaPort = GatewayAlayaVisionPort(alayaGateway)
        val orchestrator = AlayaVisionOrchestrator(
            VisionTierRouter(),
            alayaStore,
            alayaPort,
            TurboMetaFallbackVisionAdapter(visionService),
            AndroidBitmapImageEncoder(),
        )
        analysisCoordinator = QuickVisionAnalysisCoordinator(
            AlayaOrchestratorQuickVisionAnalyzer(orchestrator),
        ) { providerManager.selectedModel.value }

        systemLocale = Locale.getDefault()
        outputLocale = outputLocaleFor(apiKeyManager.getOutputLanguage())
        initializeTts()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "onStartCommand with action: ${intent?.action}")
        startForeground(NOTIFICATION_ID, createNotification(getLocalizedString("looking")))

        broadcastStatus("started")

        when (intent?.action) {
            ACTION_CAPTURE_AND_ANALYZE -> captureAndAnalyze(intent.getStringExtra(EXTRA_UTTERANCE))
            ACTION_STOP -> stopService()
            else -> captureAndAnalyze(intent?.getStringExtra(EXTRA_UTTERANCE))
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "Service onDestroy")
        serviceDestroyed = true
        scope.cancel()
        runBlocking(Dispatchers.IO) { closeAlayaResources() }
        if (::ttsCoordinator.isInitialized) ttsCoordinator.destroy()
        cleanup()

        // Keep the existing completion broadcast available to Quick Vision observers.
        broadcastStatus("finished")
        super.onDestroy()
    }

    private fun cleanup() {
        videoJob?.cancel()
        videoJob = null
        stateJob?.cancel()
        stateJob = null
        streamSession?.close()
        streamSession = null
        capturedFrame = null
    }

    private fun captureAndAnalyze(intentUtterance: String?) {
        Log.d(TAG, "captureAndAnalyze called")

        scope.launch {
            try {
                awaitTtsReady(TTS_INITIALIZATION_TIMEOUT_MS)

                // 1. Announce "正在识别"
                val lookingText = getLocalizedString("looking")
                Log.d(TAG, "Speaking: $lookingText")
                speak(lookingText)

                // 2. Check if device is available
                val hasDevice = deviceSelector.activeDevice(Wearables.devices).first() != null
                if (!hasDevice) {
                    Log.e(TAG, "No device connected")
                    speakAndWait(getLocalizedString("no_device"))
                    broadcastStatus("error")
                    finishService()
                    return@launch
                }

                // 3. Start stream
                Log.d(TAG, "Starting stream session...")
                broadcastStatus("streaming")

                val session = Wearables.startStreamSession(
                    this@QuickVisionService,
                    deviceSelector,
                    StreamConfiguration(videoQuality = VideoQuality.MEDIUM, 24)
                ).also { streamSession = it }

                // 4. Wait for streaming state
                var isStreaming = false
                var frameReceived = false

                stateJob = launch {
                    session.state.collect { state ->
                        Log.d(TAG, "Stream state: $state")
                        if (state == StreamSessionState.STREAMING) {
                            isStreaming = true
                        }
                    }
                }

                videoJob = launch {
                    session.videoStream.collect { videoFrame ->
                        if (!frameReceived && isStreaming) {
                            Log.d(TAG, "First frame received, capturing...")
                            capturedFrame = convertVideoFrameToBitmap(videoFrame)
                            frameReceived = true
                        }
                    }
                }

                // Wait for stream to be ready and capture frame
                val timeout = 8000L
                val startTime = System.currentTimeMillis()
                while (!frameReceived && System.currentTimeMillis() - startTime < timeout) {
                    delay(100)
                }

                // 5. Stop stream
                Log.d(TAG, "Stopping stream...")
                videoJob?.cancel()
                stateJob?.cancel()
                session.close()
                streamSession = null

                // 6. Analyze the captured frame
                val image = capturedFrame
                if (image != null) {
                    Log.d(TAG, "Analyzing captured image: ${image.width}x${image.height}")
                    broadcastStatus("analyzing")
                    updateNotification(getLocalizedString("analyzing"))

                    val language = apiKeyManager.getOutputLanguage()
                    ensureAlayaConnected()
                    val utterance = intentUtterance?.takeIf(String::isNotBlank) ?: "看看这是什么"
                    val analysis = analysisCoordinator.analyze(image, utterance, language)
                    Log.d(TAG, "Analysis completed with model=${analysis.modelLabel}")

                    quickVisionStorage.saveRecord(
                        bitmap = image,
                        prompt = utterance,
                        result = analysis.resultText,
                        mode = modeManager.currentMode.value,
                        visionModel = analysis.modelLabel,
                    )
                    broadcastResult(analysis.resultText)
                    broadcastStatus("complete")
                    speakAndWait(analysis.spokenText, useOutputLocale = true)
                } else {
                    Log.e(TAG, "No frame captured")
                    speakAndWait(getLocalizedString("no_image"))
                    broadcastStatus("error")
                }

                delay(500)
                finishService()

            } catch (e: Exception) {
                Log.e(TAG, "Error in captureAndAnalyze: ${e.message}", e)
                speakAndWait(getLocalizedString("error"))
                broadcastStatus("error")
                finishService()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    closeAlayaResources()
                }
            }
        }
    }

    private suspend fun closeAlayaResources() {
        if (::alayaResources.isInitialized) alayaResources.close()
    }

    private suspend fun ensureAlayaConnected() {
        if (alayaGateway.state.value == AlayaConnectionState.READY) return
        val credentials = alayaStore.credentials() ?: return
        val localDeviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: "turbometa-android"
        runCatching { alayaGateway.connect(credentials, localDeviceId) }
            .onFailure { Log.w(TAG, "Alaya Gateway unavailable; provider fallback will be used") }
    }

    private fun convertVideoFrameToBitmap(videoFrame: VideoFrame): Bitmap? {
        return try {
            val buffer = videoFrame.buffer
            val dataSize = buffer.remaining()
            val byteArray = ByteArray(dataSize)
            val originalPosition = buffer.position()
            buffer.get(byteArray)
            buffer.position(originalPosition)

            // Convert I420 to NV21
            val nv21 = convertI420toNV21(byteArray, videoFrame.width, videoFrame.height)
            val image = YuvImage(nv21, ImageFormat.NV21, videoFrame.width, videoFrame.height, null)

            val jpegBytes = ByteArrayOutputStream().use { stream ->
                image.compressToJpeg(Rect(0, 0, videoFrame.width, videoFrame.height), 85, stream)
                stream.toByteArray()
            }

            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        } catch (e: Exception) {
            Log.e(TAG, "Error converting video frame: ${e.message}")
            null
        }
    }

    private fun convertI420toNV21(input: ByteArray, width: Int, height: Int): ByteArray {
        val output = ByteArray(input.size)
        val size = width * height
        val quarter = size / 4

        input.copyInto(output, 0, 0, size)

        for (n in 0 until quarter) {
            output[size + n * 2] = input[size + quarter + n]
            output[size + n * 2 + 1] = input[size + n]
        }
        return output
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
        Log.i(TAG, "TTS configured default package=${configuredDefault ?: "none"}")
        ttsCoordinator = TtsCoordinator(
            candidates = candidates.map(TtsEngineCandidate::packageName),
            factory = AndroidTtsEngineFactory(this),
            scheduler = HandlerTtsScheduler(mainHandler),
            systemPromptLocale = systemLocale,
            outputLocale = outputLocale,
            initTimeoutMs = TTS_INITIALIZATION_TIMEOUT_MS,
            utteranceTimeoutMs = TTS_UTTERANCE_TIMEOUT_MS,
            onEvent = ::logTtsEvent,
            onUnavailable = {
                Log.e(TAG, "No enabled TTS engine initialized; enable a Text-to-Speech engine in Android settings")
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

    private suspend fun awaitTtsReady(timeoutMs: Long): Boolean {
        if (ttsCoordinator.isReady) return true
        return withTimeoutOrNull(timeoutMs) {
            while (!ttsCoordinator.isReady && !serviceDestroyed) delay(25)
            ttsCoordinator.isReady
        } ?: false
    }

    private fun outputLocaleFor(language: String): Locale = when (language) {
        "zh-CN" -> Locale.SIMPLIFIED_CHINESE
        "en-US" -> Locale.US
        "ja-JP" -> Locale.JAPANESE
        "ko-KR" -> Locale.KOREAN
        "es-ES" -> Locale("es", "ES")
        "fr-FR" -> Locale.FRENCH
        else -> Locale.US
    }

    private fun speak(text: String, useOutputLocale: Boolean = false) {
        if (text.isBlank() || !ttsCoordinator.isReady) return
        ttsCoordinator.speak(text, if (useOutputLocale) outputLocale else systemLocale)
    }

    private suspend fun speakAndWait(text: String, useOutputLocale: Boolean = false) {
        if (text.isBlank() || (!ttsCoordinator.isReady && !awaitTtsReady(TTS_INITIALIZATION_TIMEOUT_MS))) return
        suspendCancellableCoroutine<Unit> { continuation ->
            var utteranceId: String? = null
            continuation.invokeOnCancellation {
                utteranceId?.let(ttsCoordinator::cancelUtterance)
            }
            utteranceId = ttsCoordinator.speakAndWait(
                text = text,
                locale = if (useOutputLocale) outputLocale else systemLocale,
            ) {
                if (continuation.isActive) continuation.resume(Unit)
            }
            if (utteranceId == null && continuation.isActive) continuation.resume(Unit)
        }
    }

    private fun logTtsEvent(event: TtsEvent) {
        when (event) {
            is TtsEvent.InitStarted -> Log.i(TAG, "TTS initializing package=${event.packageName}")
            is TtsEvent.InitStatus -> Log.i(TAG, "TTS init status=${event.status} package=${event.packageName}")
            is TtsEvent.InitTimedOut -> Log.w(TAG, "TTS init timeout package=${event.packageName}")
            is TtsEvent.CandidateRejected -> Log.w(TAG, "TTS candidate rejected package=${event.packageName} reason=${event.reason}")
            is TtsEvent.LanguageAvailability -> Log.i(
                TAG,
                "TTS language availability package=${event.packageName} locale=${event.locale} result=${event.result} available=${event.result >= TtsStatus.AVAILABLE}",
            )
            is TtsEvent.Selected -> Log.i(TAG, "TTS selected package=${event.packageName}")
            TtsEvent.Unavailable -> Unit
            is TtsEvent.SpeakEnqueue -> {
                Log.i(TAG, "TTS speak enqueue result=${event.result} package=${event.packageName}")
                if (event.result != TtsStatus.SUCCESS) Log.e(TAG, "TTS speak enqueue failed package=${event.packageName}")
            }
            is TtsEvent.UtteranceTerminal -> when (event.outcome) {
                TtsUtteranceOutcome.DONE -> Log.i(TAG, "TTS utterance done package=${event.packageName}")
                TtsUtteranceOutcome.ERROR -> Log.e(TAG, "TTS utterance error package=${event.packageName}")
                TtsUtteranceOutcome.TIMEOUT -> Log.w(TAG, "TTS utterance timeout package=${event.packageName}")
                TtsUtteranceOutcome.ENQUEUE_ERROR -> Unit
                TtsUtteranceOutcome.CANCELLED -> Log.i(TAG, "TTS utterance cancelled package=${event.packageName}")
            }
        }
    }

    private fun getLocalizedString(key: String): String {
        // 使用系统语言来显示状态提示
        val isChinese = systemLocale.language == "zh"
        val isJapanese = systemLocale.language == "ja"
        val isKorean = systemLocale.language == "ko"

        return when (key) {
            "looking" -> when {
                isChinese -> "正在识别"
                isJapanese -> "確認中"
                isKorean -> "확인 중"
                else -> "Looking"
            }
            "analyzing" -> when {
                isChinese -> "正在分析..."
                isJapanese -> "分析中..."
                isKorean -> "분석 중..."
                else -> "Analyzing..."
            }
            "no_device" -> when {
                isChinese -> "眼镜未连接"
                isJapanese -> "メガネが接続されていません"
                isKorean -> "안경이 연결되어 있지 않습니다"
                else -> "Glasses not connected"
            }
            "no_image" -> when {
                isChinese -> "无法获取图像"
                isJapanese -> "画像を取得できません"
                isKorean -> "이미지를 캡처할 수 없습니다"
                else -> "Unable to capture image"
            }
            "error" -> when {
                isChinese -> "发生错误"
                isJapanese -> "エラーが発生しました"
                isKorean -> "오류가 발생했습니다"
                else -> "An error occurred"
            }
            "analysis_failed" -> when {
                isChinese -> "图像分析失败"
                isJapanese -> "画像分析に失敗しました"
                isKorean -> "이미지 분석 실패"
                else -> "Image analysis failed"
            }
            else -> key
        }
    }

    private fun broadcastStatus(status: String) {
        val intent = Intent(ACTION_QUICK_VISION_STATUS).apply {
            putExtra(EXTRA_STATUS, status)
            setPackage(packageName)
        }
        sendBroadcast(intent)
        Log.d(TAG, "Broadcast status: $status")
    }

    private fun broadcastResult(result: String) {
        val intent = Intent(ACTION_ANALYSIS_COMPLETE).apply {
            putExtra(EXTRA_RESULT, result)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun broadcastError(error: String) {
        val intent = Intent(ACTION_ANALYSIS_COMPLETE).apply {
            putExtra(EXTRA_ERROR, error)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun stopService() {
        finishService()
    }

    private fun finishService() {
        Log.d(TAG, "Finishing service")
        cleanup()
        broadcastStatus("finished")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification(message: String) {
        mainHandler.post {
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.notify(NOTIFICATION_ID, createNotification(message))
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Quick Vision",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Quick Vision image analysis"
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 200)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(message: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Quick Vision")
            .setContentText(message)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }
}
