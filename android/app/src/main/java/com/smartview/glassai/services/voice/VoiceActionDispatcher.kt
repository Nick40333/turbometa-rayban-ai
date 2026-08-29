package com.smartview.glassai.services.voice

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import java.util.UUID

internal const val ACTION_EXECUTE_VOICE_ACTION =
    "com.smartview.glassai.action.EXECUTE_VOICE_ACTION"
internal const val EXTRA_VOICE_ACTION_ID = "com.smartview.glassai.extra.VOICE_ACTION_ID"
internal const val EXTRA_VOICE_COMMAND_ID = "com.smartview.glassai.extra.VOICE_COMMAND_ID"
internal val VOICE_ACTION_ACTIVITY_FLAGS =
    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
internal val VOICE_ACTION_PENDING_INTENT_FLAGS =
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

internal fun parseVoiceActionId(value: String?): VoiceActionId? =
    runCatching { VoiceActionId.valueOf(value.orEmpty()) }.getOrNull()

internal fun interface ElapsedClock {
    fun nowMs(): Long
}

internal interface VoiceActionPlatform {
    fun isDeviceLocked(): Boolean
    fun requestActionHost(action: VoiceActionId, commandId: String): ActionHostRequestResult
    fun signalPendingAction(action: VoiceActionId)
    fun requestUnlock()
    fun clearPendingDelivery()
}

internal data class PendingVoiceAction(
    val action: VoiceActionId,
    val sessionId: String,
    val createdElapsedMs: Long,
    val commandId: String,
)

enum class DispatchResult {
    ActivityLaunchRequested,
    NotificationFallbackPublished,
    NotificationFallbackFailed,
    DeliveryPending,
    PendingUnlock,
    Expired,
    NoPending,
    Ignored,
    NotificationPermissionDenied,
}

internal fun interface VoiceCommandIdGenerator {
    fun nextCommandId(): String
}

internal object RandomVoiceCommandIdGenerator : VoiceCommandIdGenerator {
    override fun nextCommandId(): String = UUID.randomUUID().toString()
}

internal enum class NotificationFallbackResult {
    Published,
    PermissionDenied,
    Failed,
}

internal enum class ActionHostRequestResult {
    ActivityLaunchRequested,
    NotificationFallbackPublished,
    NotificationPermissionDenied,
    NotificationFallbackFailed,
}

internal class VoiceActionDispatcher(
    private val platform: VoiceActionPlatform,
    private val clock: ElapsedClock,
    private val commandIdGenerator: VoiceCommandIdGenerator = RandomVoiceCommandIdGenerator,
) {
    private var pending: PendingVoiceAction? = null

    @Synchronized
    fun dispatch(action: VoiceActionId, sessionId: String): DispatchResult {
        if (pending != null) platform.clearPendingDelivery()
        val commandId = commandIdGenerator.nextCommandId()
        pending = PendingVoiceAction(action, sessionId, clock.nowMs(), commandId)
        if (platform.isDeviceLocked()) {
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        return when (platform.requestActionHost(action, commandId)) {
            ActionHostRequestResult.ActivityLaunchRequested ->
                DispatchResult.ActivityLaunchRequested
            ActionHostRequestResult.NotificationFallbackPublished ->
                DispatchResult.NotificationFallbackPublished
            ActionHostRequestResult.NotificationPermissionDenied ->
                DispatchResult.NotificationPermissionDenied
            ActionHostRequestResult.NotificationFallbackFailed ->
                DispatchResult.NotificationFallbackFailed
        }
    }

    @Synchronized
    fun acceptActionIntent(action: VoiceActionId, commandId: String): DispatchResult {
        val current = pending
        if (current != null && isExpired(current)) {
            clearPending()
            return DispatchResult.Expired
        }
        if (current != null && (current.action != action || current.commandId != commandId)) {
            return DispatchResult.Ignored
        }
        if (current == null) {
            pending = PendingVoiceAction(
                action = action,
                sessionId = "",
                createdElapsedMs = clock.nowMs(),
                commandId = commandId,
            )
        }
        if (platform.isDeviceLocked()) {
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        platform.signalPendingAction(action)
        return DispatchResult.DeliveryPending
    }

    /**
     * Accepts an already application-scoped broadcast from the navigation host.
     *
     * The action is still an enum value parsed by the caller and the registered
     * receiver is non-exported, so this never turns a broadcast extra into an
     * arbitrary route or Intent.
     */
    @Synchronized
    fun acceptApplicationScopedBroadcast(action: VoiceActionId): DispatchResult {
        val current = pending
        if (current != null && isExpired(current)) {
            clearPending()
            return DispatchResult.Expired
        }
        if (current != null && current.action != action) return DispatchResult.Ignored
        if (current == null) {
            pending = PendingVoiceAction(
                action = action,
                sessionId = "",
                createdElapsedMs = clock.nowMs(),
                commandId = commandIdGenerator.nextCommandId(),
            )
        }
        if (platform.isDeviceLocked()) {
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }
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
    private val launchActivity: (VoiceActionId, String) -> Unit,
    private val scheduleFallbackNotification: (VoiceActionId, String) -> Unit,
    private val showFallbackNotification: (VoiceActionId, String) -> NotificationFallbackResult,
) {
    fun request(action: VoiceActionId, commandId: String): ActionHostRequestResult = try {
        launchActivity(action, commandId)
        scheduleFallbackNotification(action, commandId)
        ActionHostRequestResult.ActivityLaunchRequested
    } catch (_: RuntimeException) {
        when (showFallbackNotification(action, commandId)) {
            NotificationFallbackResult.Published ->
                ActionHostRequestResult.NotificationFallbackPublished
            NotificationFallbackResult.PermissionDenied ->
                ActionHostRequestResult.NotificationPermissionDenied
            NotificationFallbackResult.Failed ->
                ActionHostRequestResult.NotificationFallbackFailed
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

    override fun requestActionHost(action: VoiceActionId, commandId: String): ActionHostRequestResult =
        hostLauncher.request(action, commandId)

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

    private fun launchActionActivity(action: VoiceActionId, commandId: String) {
        context.startActivity(actionActivityIntent(action, commandId))
    }

    @Synchronized
    private fun scheduleFallbackNotification(action: VoiceActionId, commandId: String) {
        fallbackRunnable?.let(mainHandler::removeCallbacks)
        val runnable = object : Runnable {
            override fun run() = synchronized(this@AndroidVoiceActionPlatform) {
                if (fallbackRunnable !== this) return@synchronized
                fallbackRunnable = null
                showFallbackNotification(action, commandId)
            }
        }
        fallbackRunnable = runnable
        mainHandler.postDelayed(runnable, FALLBACK_NOTIFICATION_DELAY_MS)
    }

    @Synchronized
    private fun showFallbackNotification(
        action: VoiceActionId,
        commandId: String,
    ): NotificationFallbackResult {
        if (!canPostNotifications()) {
            Log.w(TAG, "Voice action fallback notification unavailable: permission denied; pending retained")
            return NotificationFallbackResult.PermissionDenied
        }
        createNotificationChannel()
        val contentIntent = PendingIntent.getActivity(
            context,
            VOICE_ACTION_NOTIFICATION_REQUEST_CODE,
            actionActivityIntent(action, commandId),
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
        return try {
            notificationManager.notify(VOICE_ACTION_NOTIFICATION_ID, notification)
            NotificationFallbackResult.Published
        } catch (error: RuntimeException) {
            Log.e(TAG, "Unable to publish voice action fallback notification; pending retained", error)
            NotificationFallbackResult.Failed
        }
    }

    private fun actionActivityIntent(action: VoiceActionId, commandId: String): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_EXECUTE_VOICE_ACTION)
            .addFlags(VOICE_ACTION_ACTIVITY_FLAGS)
            .putExtra(EXTRA_VOICE_ACTION_ID, action.name)
            .putExtra(EXTRA_VOICE_COMMAND_ID, commandId)

    private fun canPostNotifications(): Boolean =
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) && notificationManager.areNotificationsEnabled()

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
        const val TAG = "VoiceActionDispatcher"
        const val VOICE_ACTION_NOTIFICATION_CHANNEL_ID = "voice_action_ready"
        const val VOICE_ACTION_NOTIFICATION_ID = 0x5641
        const val VOICE_ACTION_NOTIFICATION_REQUEST_CODE = 0x5641
        const val FALLBACK_NOTIFICATION_DELAY_MS = 1_000L
    }
}
