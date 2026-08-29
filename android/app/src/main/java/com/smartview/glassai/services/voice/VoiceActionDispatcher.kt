package com.smartview.glassai.services.voice

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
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
    fun signalPendingAction(action: VoiceActionId, commandId: String)
    fun requestUnlock()
    fun clearPendingDelivery()
}

internal data class PendingVoiceAction(
    val action: VoiceActionId,
    val sessionId: String,
    val createdElapsedMs: Long,
    val commandId: String,
    val awaitingUnlock: Boolean,
)

data class VoiceActionDispatchReceipt(
    val result: DispatchResult,
    val commandId: String,
    val initialOutcomes: List<VoiceActionOutcome>,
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

internal interface VoiceUnlockObserver {
    fun start(onUserPresent: () -> Unit)
    fun stop()
}

private object NoopVoiceUnlockObserver : VoiceUnlockObserver {
    override fun start(onUserPresent: () -> Unit) = Unit
    override fun stop() = Unit
}

internal fun interface VoicePendingActionExpiry {
    fun cancel()
}

internal fun interface VoicePendingActionExpiryScheduler {
    fun schedule(delayMs: Long, operation: () -> Unit): VoicePendingActionExpiry
}

private object NoopVoicePendingActionExpiryScheduler : VoicePendingActionExpiryScheduler {
    override fun schedule(delayMs: Long, operation: () -> Unit) = VoicePendingActionExpiry {}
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
    private val outcomeBus: VoiceActionOutcomeBus = NoopVoiceActionOutcomeBus,
    private val unlockObserver: VoiceUnlockObserver = NoopVoiceUnlockObserver,
    private val expiryScheduler: VoicePendingActionExpiryScheduler = NoopVoicePendingActionExpiryScheduler,
) {
    private var pending: PendingVoiceAction? = null
    private var pendingExpiry: VoicePendingActionExpiry? = null

    @Synchronized
    fun dispatch(action: VoiceActionId, sessionId: String): DispatchResult {
        val receipt = dispatchWithReceipt(action, sessionId)
        receipt.initialOutcomes.forEach(outcomeBus::publish)
        return receipt.result
    }

    @Synchronized
    fun dispatchWithReceipt(action: VoiceActionId, sessionId: String): VoiceActionDispatchReceipt {
        pending?.let { previous ->
            publishOutcome(previous, TrackingPhase.CANCELLED, "replaced_by_new_command")
            clearPending()
        }
        val commandId = commandIdGenerator.nextCommandId()
        val locked = platform.isDeviceLocked()
        val created = PendingVoiceAction(action, sessionId, clock.nowMs(), commandId, awaitingUnlock = locked)
        pending = created
        scheduleExpiry(created)
        if (locked) {
            unlockObserver.start { resumePendingAfterUnlock() }
            platform.requestUnlock()
            return VoiceActionDispatchReceipt(
                DispatchResult.PendingUnlock,
                commandId,
                listOf(outcome(created, TrackingPhase.REQUESTED, "pending_unlock")),
            )
        }

        val result = requestActionHost(created)
        val requested = outcome(created, TrackingPhase.REQUESTED, requestedSummary(result))
        val initial = if (result == DispatchResult.NotificationFallbackFailed) {
            listOf(requested, outcome(created, TrackingPhase.FAILED, "notification_fallback_failed"))
        } else {
            listOf(requested)
        }
        return VoiceActionDispatchReceipt(result, commandId, initial)
    }

    private fun requestedSummary(result: DispatchResult): String = when (result) {
        DispatchResult.ActivityLaunchRequested -> "requested"
        DispatchResult.NotificationFallbackPublished -> "pending_notification_fallback"
        DispatchResult.NotificationPermissionDenied -> "pending_notification_permission_denied"
        DispatchResult.NotificationFallbackFailed -> "requested"
        DispatchResult.DeliveryPending -> "pending_delivery"
        DispatchResult.PendingUnlock -> "pending_unlock"
        DispatchResult.Expired -> "expired"
        DispatchResult.NoPending -> "no_pending_action"
        DispatchResult.Ignored -> "ignored"
    }

    private fun requestActionHost(action: PendingVoiceAction): DispatchResult =
        when (platform.requestActionHost(action.action, action.commandId)) {
            ActionHostRequestResult.ActivityLaunchRequested ->
                DispatchResult.ActivityLaunchRequested
            ActionHostRequestResult.NotificationFallbackPublished ->
                DispatchResult.NotificationFallbackPublished
            ActionHostRequestResult.NotificationPermissionDenied ->
                DispatchResult.NotificationPermissionDenied
            ActionHostRequestResult.NotificationFallbackFailed ->
                DispatchResult.NotificationFallbackFailed
        }

    @Synchronized
    fun acceptActionIntent(action: VoiceActionId, commandId: String): DispatchResult {
        val current = pending
        if (current != null && isExpired(current)) {
            expirePending(current)
            return DispatchResult.Expired
        }
        if (current == null || current.action != action || current.commandId != commandId) {
            return DispatchResult.Ignored
        }
        if (platform.isDeviceLocked()) {
            pending = current.copy(awaitingUnlock = true)
            unlockObserver.start { resumePendingAfterUnlock() }
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        if (current.awaitingUnlock) pending = current.copy(awaitingUnlock = false)
        unlockObserver.stop()
        platform.signalPendingAction(action, commandId)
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
    fun acceptApplicationScopedBroadcast(action: VoiceActionId, commandId: String): DispatchResult {
        val current = pending
        if (current != null && isExpired(current)) {
            expirePending(current)
            return DispatchResult.Expired
        }
        if (current == null || current.action != action || current.commandId != commandId) {
            return DispatchResult.Ignored
        }
        if (platform.isDeviceLocked()) {
            pending = current.copy(awaitingUnlock = true)
            unlockObserver.start { resumePendingAfterUnlock() }
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }
        return DispatchResult.DeliveryPending
    }

    @Synchronized
    fun resumePendingAfterUnlock(): DispatchResult {
        val action = pending ?: return DispatchResult.NoPending
        if (isExpired(action)) {
            expirePending(action)
            return DispatchResult.Expired
        }
        if (platform.isDeviceLocked()) return DispatchResult.PendingUnlock
        if (!action.awaitingUnlock) return DispatchResult.DeliveryPending

        val resumed = action.copy(awaitingUnlock = false)
        pending = resumed
        unlockObserver.stop()
        val result = requestActionHost(resumed)
        if (result == DispatchResult.NotificationFallbackFailed) {
            publishOutcome(resumed, TrackingPhase.FAILED, "notification_fallback_failed")
        }
        return result
    }

    @Synchronized
    fun pendingActionForDelivery(): PendingVoiceAction? {
        val action = pending ?: return null
        if (isExpired(action)) {
            expirePending(action)
            return null
        }
        if (platform.isDeviceLocked()) return null
        return action
    }

    @Synchronized
    fun acknowledgeDelivery(delivered: PendingVoiceAction): Boolean {
        if (pending !== delivered) return false
        publishOutcome(delivered, TrackingPhase.STARTED, "navigation_acknowledged")
        publishOutcome(delivered, TrackingPhase.SUCCEEDED, "navigation_succeeded")
        clearPending()
        return true
    }

    @Synchronized
    fun matchesPendingCommand(action: VoiceActionId, commandId: String): Boolean {
        val current = pending ?: return false
        if (isExpired(current)) {
            expirePending(current)
            return false
        }
        return current.action == action && current.commandId == commandId
    }

    @Synchronized
    fun pendingAction(): PendingVoiceAction? = pending

    private fun isExpired(action: PendingVoiceAction): Boolean =
        clock.nowMs() - action.createdElapsedMs > PENDING_ACTION_TTL_MS

    private fun clearPending() {
        pending = null
        pendingExpiry?.cancel()
        pendingExpiry = null
        unlockObserver.stop()
        platform.clearPendingDelivery()
    }

    private fun expirePending(action: PendingVoiceAction) {
        publishOutcome(action, TrackingPhase.FAILED, "expired")
        clearPending()
    }

    private fun scheduleExpiry(action: PendingVoiceAction) {
        pendingExpiry?.cancel()
        pendingExpiry = expiryScheduler.schedule(PENDING_ACTION_TTL_MS + 1L) {
            expirePendingIfCurrent(action.commandId)
        }
    }

    @Synchronized
    private fun expirePendingIfCurrent(commandId: String) {
        val current = pending?.takeIf { it.commandId == commandId } ?: return
        val remaining = PENDING_ACTION_TTL_MS - (clock.nowMs() - current.createdElapsedMs)
        if (remaining >= 0L) {
            pendingExpiry = expiryScheduler.schedule(remaining + 1L) {
                expirePendingIfCurrent(commandId)
            }
            return
        }
        expirePending(current)
    }

    private fun publishOutcome(action: PendingVoiceAction, phase: TrackingPhase, summary: String) {
        outcomeBus.publish(outcome(action, phase, summary))
    }

    private fun outcome(
        action: PendingVoiceAction,
        phase: TrackingPhase,
        summary: String,
    ): VoiceActionOutcome = VoiceActionOutcome(
        commandId = action.commandId,
        sessionId = action.sessionId,
        action = action.action,
        phase = phase,
        resultSummary = summary,
    )

    companion object {
        internal const val PENDING_ACTION_TTL_MS = 60_000L

        @Volatile
        private var instance: VoiceActionDispatcher? = null

        fun getInstance(context: Context): VoiceActionDispatcher = instance ?: synchronized(this) {
            instance ?: VoiceActionDispatcher(
                platform = AndroidVoiceActionPlatform(context.applicationContext),
                clock = ElapsedClock(SystemClock::elapsedRealtime),
                outcomeBus = ApplicationVoiceActionOutcomeBus,
                unlockObserver = SystemUserPresentObserver(context.applicationContext),
                expiryScheduler = HandlerVoicePendingActionExpiryScheduler(Handler(Looper.getMainLooper())),
            ).also { instance = it }
        }
    }
}

private class HandlerVoicePendingActionExpiryScheduler(
    private val handler: Handler,
) : VoicePendingActionExpiryScheduler {
    override fun schedule(delayMs: Long, operation: () -> Unit): VoicePendingActionExpiry {
        val runnable = Runnable(operation)
        check(handler.postDelayed(runnable, delayMs)) { "Unable to schedule voice action expiry" }
        return VoicePendingActionExpiry { handler.removeCallbacks(runnable) }
    }
}

private class SystemUserPresentObserver(
    private val context: Context,
) : VoiceUnlockObserver {
    private var callback: (() -> Unit)? = null
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) callback?.invoke()
        }
    }

    @Synchronized
    override fun start(onUserPresent: () -> Unit) {
        callback = onUserPresent
        if (registered) return
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_USER_PRESENT),
            ContextCompat.RECEIVER_EXPORTED,
        )
        registered = true
    }

    @Synchronized
    override fun stop() {
        callback = null
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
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

    override fun signalPendingAction(action: VoiceActionId, commandId: String) {
        context.sendBroadcast(
            Intent(ACTION_EXECUTE_VOICE_ACTION)
                .setPackage(context.packageName)
                .putExtra(EXTRA_VOICE_ACTION_ID, action.name)
                .putExtra(EXTRA_VOICE_COMMAND_ID, commandId)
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
