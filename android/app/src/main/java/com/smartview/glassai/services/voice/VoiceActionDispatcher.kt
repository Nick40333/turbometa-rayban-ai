package com.smartview.glassai.services.voice

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R

internal const val ACTION_EXECUTE_VOICE_ACTION =
    "com.smartview.glassai.action.EXECUTE_VOICE_ACTION"
internal const val EXTRA_VOICE_ACTION_ID = "com.smartview.glassai.extra.VOICE_ACTION_ID"
internal val VOICE_ACTION_ACTIVITY_FLAGS =
    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
internal val VOICE_ACTION_PENDING_INTENT_FLAGS =
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

internal fun parseVoiceActionId(value: String?): VoiceActionId? =
    runCatching { VoiceActionId.valueOf(value.orEmpty()) }.getOrNull()

internal fun consumeVoiceActionIntent(
    intentAction: String?,
    actionIdValue: String?,
    accept: (VoiceActionId) -> Unit,
    markConsumed: () -> Unit,
): Boolean {
    if (intentAction != ACTION_EXECUTE_VOICE_ACTION) return false
    val action = parseVoiceActionId(actionIdValue) ?: return false
    accept(action)
    markConsumed()
    return true
}

internal fun interface ElapsedClock {
    fun nowMs(): Long
}

internal interface VoiceActionPlatform {
    fun isDeviceLocked(): Boolean
    fun requestActionHost(action: VoiceActionId)
    fun signalPendingAction(action: VoiceActionId)
    fun requestUnlock()
    fun clearPendingDelivery()
}

internal data class PendingVoiceAction(
    val action: VoiceActionId,
    val sessionId: String,
    val createdElapsedMs: Long,
)

internal enum class DispatchResult {
    DeliveryPending,
    PendingUnlock,
    Expired,
    NoPending,
    Ignored,
}

internal class VoiceActionDispatcher(
    private val platform: VoiceActionPlatform,
    private val clock: ElapsedClock,
) {
    private var pending: PendingVoiceAction? = null

    @Synchronized
    fun dispatch(action: VoiceActionId, sessionId: String): DispatchResult {
        if (pending != null) platform.clearPendingDelivery()
        pending = PendingVoiceAction(action, sessionId, clock.nowMs())
        if (platform.isDeviceLocked()) {
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        platform.requestActionHost(action)
        return DispatchResult.DeliveryPending
    }

    @Synchronized
    fun acceptActionIntent(action: VoiceActionId): DispatchResult {
        val current = pending
        if (current != null && isExpired(current)) {
            clearPending()
            return DispatchResult.Expired
        }
        if (current != null && current.action != action) return DispatchResult.Ignored
        if (current == null) {
            pending = PendingVoiceAction(action, sessionId = "", createdElapsedMs = clock.nowMs())
        }
        if (platform.isDeviceLocked()) {
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        platform.signalPendingAction(action)
        return DispatchResult.DeliveryPending
    }

    @Synchronized
    fun resumePendingAfterUnlock(): DispatchResult {
        val action = pending ?: return DispatchResult.NoPending
        if (isExpired(action)) {
            clearPending()
            return DispatchResult.Expired
        }
        if (platform.isDeviceLocked()) return DispatchResult.PendingUnlock

        platform.signalPendingAction(action.action)
        return DispatchResult.DeliveryPending
    }

    @Synchronized
    fun pendingActionForDelivery(): PendingVoiceAction? {
        val action = pending ?: return null
        if (isExpired(action)) {
            clearPending()
            return null
        }
        if (platform.isDeviceLocked()) return null
        return action
    }

    @Synchronized
    fun acknowledgeDelivery(delivered: PendingVoiceAction): Boolean {
        if (pending !== delivered) return false
        clearPending()
        return true
    }

    @Synchronized
    fun pendingAction(): PendingVoiceAction? = pending

    private fun isExpired(action: PendingVoiceAction): Boolean =
        clock.nowMs() - action.createdElapsedMs > PENDING_ACTION_TTL_MS

    private fun clearPending() {
        pending = null
        platform.clearPendingDelivery()
    }

    companion object {
        internal const val PENDING_ACTION_TTL_MS = 60_000L

        @Volatile
        private var instance: VoiceActionDispatcher? = null

        fun getInstance(context: Context): VoiceActionDispatcher = instance ?: synchronized(this) {
            instance ?: VoiceActionDispatcher(
                platform = AndroidVoiceActionPlatform(context.applicationContext),
                clock = ElapsedClock(SystemClock::elapsedRealtime),
            ).also { instance = it }
        }
    }
}

internal class ReliableActionHostLauncher(
    private val launchActivity: (VoiceActionId) -> Unit,
    private val scheduleFallbackNotification: (VoiceActionId) -> Unit,
    private val showFallbackNotification: (VoiceActionId) -> Unit,
) {
    fun request(action: VoiceActionId) {
        try {
            launchActivity(action)
            scheduleFallbackNotification(action)
        } catch (_: RuntimeException) {
            showFallbackNotification(action)
        }
    }
}

private class AndroidVoiceActionPlatform(
    private val context: Context,
) : VoiceActionPlatform {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationManager: NotificationManager
        get() = context.getSystemService(NotificationManager::class.java)
    private var fallbackRunnable: Runnable? = null
    private val hostLauncher = ReliableActionHostLauncher(
        launchActivity = ::launchActionActivity,
        scheduleFallbackNotification = ::scheduleFallbackNotification,
        showFallbackNotification = ::showFallbackNotification,
    )

    override fun isDeviceLocked(): Boolean =
        context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    override fun requestActionHost(action: VoiceActionId) {
        hostLauncher.request(action)
    }

    override fun signalPendingAction(action: VoiceActionId) {
        context.sendBroadcast(
            Intent(ACTION_EXECUTE_VOICE_ACTION)
                .setPackage(context.packageName)
                .putExtra(EXTRA_VOICE_ACTION_ID, action.name)
        )
    }

    override fun requestUnlock() {
        mainHandler.post {
            Toast.makeText(context, R.string.voice_action_unlock_required, Toast.LENGTH_SHORT).show()
        }
    }

    @Synchronized
    override fun clearPendingDelivery() {
        fallbackRunnable?.let(mainHandler::removeCallbacks)
        fallbackRunnable = null
        notificationManager.cancel(VOICE_ACTION_NOTIFICATION_ID)
    }

    private fun launchActionActivity(action: VoiceActionId) {
        context.startActivity(actionActivityIntent(action))
    }

    @Synchronized
    private fun scheduleFallbackNotification(action: VoiceActionId) {
        fallbackRunnable?.let(mainHandler::removeCallbacks)
        val runnable = object : Runnable {
            override fun run() = synchronized(this@AndroidVoiceActionPlatform) {
                if (fallbackRunnable !== this) return@synchronized
                fallbackRunnable = null
                showFallbackNotification(action)
            }
        }
        fallbackRunnable = runnable
        mainHandler.postDelayed(runnable, FALLBACK_NOTIFICATION_DELAY_MS)
    }

    @Synchronized
    private fun showFallbackNotification(action: VoiceActionId) {
        createNotificationChannel()
        val contentIntent = PendingIntent.getActivity(
            context,
            VOICE_ACTION_NOTIFICATION_REQUEST_CODE,
            actionActivityIntent(action),
            VOICE_ACTION_PENDING_INTENT_FLAGS,
        )
        val notification = NotificationCompat.Builder(context, VOICE_ACTION_NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.getString(R.string.voice_action_ready_title))
            .setContentText(context.getString(R.string.voice_action_ready_message))
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(VoiceActionDispatcher.PENDING_ACTION_TTL_MS)
            .build()
        runCatching { notificationManager.notify(VOICE_ACTION_NOTIFICATION_ID, notification) }
    }

    private fun actionActivityIntent(action: VoiceActionId): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_EXECUTE_VOICE_ACTION)
            .addFlags(VOICE_ACTION_ACTIVITY_FLAGS)
            .putExtra(EXTRA_VOICE_ACTION_ID, action.name)

    private fun createNotificationChannel() {
        notificationManager.createNotificationChannel(
            NotificationChannel(
                VOICE_ACTION_NOTIFICATION_CHANNEL_ID,
                context.getString(R.string.voice_action_ready_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
        )
    }

    private companion object {
        const val VOICE_ACTION_NOTIFICATION_CHANNEL_ID = "voice_action_ready"
        const val VOICE_ACTION_NOTIFICATION_ID = 0x5641
        const val VOICE_ACTION_NOTIFICATION_REQUEST_CODE = 0x5641
        const val FALLBACK_NOTIFICATION_DELAY_MS = 1_000L
    }
}
