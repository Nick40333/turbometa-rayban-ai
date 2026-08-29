package com.smartview.glassai.services.voice

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.smartview.glassai.R

internal const val ACTION_EXECUTE_VOICE_ACTION =
    "com.smartview.glassai.action.EXECUTE_VOICE_ACTION"
internal const val EXTRA_VOICE_ACTION_ID = "com.smartview.glassai.extra.VOICE_ACTION_ID"

internal fun interface ElapsedClock {
    fun nowMs(): Long
}

internal interface VoiceActionPlatform {
    fun isDeviceLocked(): Boolean
    fun navigate(action: VoiceActionId)
    fun requestUnlock()
}

internal data class PendingVoiceAction(
    val action: VoiceActionId,
    val sessionId: String,
    val createdElapsedMs: Long,
)

internal enum class DispatchResult {
    Dispatched,
    PendingUnlock,
    Expired,
    NoPending,
}

internal class VoiceActionDispatcher(
    private val platform: VoiceActionPlatform,
    private val clock: ElapsedClock,
) {
    private var pending: PendingVoiceAction? = null

    @Synchronized
    fun dispatch(action: VoiceActionId, sessionId: String): DispatchResult {
        if (platform.isDeviceLocked()) {
            pending = PendingVoiceAction(action, sessionId, clock.nowMs())
            platform.requestUnlock()
            return DispatchResult.PendingUnlock
        }

        pending = null
        platform.navigate(action)
        return DispatchResult.Dispatched
    }

    @Synchronized
    fun resumePendingAfterUnlock(): DispatchResult {
        val action = pending ?: return DispatchResult.NoPending
        if (clock.nowMs() - action.createdElapsedMs > PENDING_ACTION_TTL_MS) {
            pending = null
            return DispatchResult.Expired
        }
        if (platform.isDeviceLocked()) return DispatchResult.PendingUnlock

        pending = null
        platform.navigate(action.action)
        return DispatchResult.Dispatched
    }

    @Synchronized
    fun pendingAction(): PendingVoiceAction? = pending

    companion object {
        private const val PENDING_ACTION_TTL_MS = 60_000L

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

private class AndroidVoiceActionPlatform(
    private val context: Context,
) : VoiceActionPlatform {
    private val keyguardManager: KeyguardManager
        get() = context.getSystemService(KeyguardManager::class.java)

    override fun isDeviceLocked(): Boolean = keyguardManager.isDeviceLocked

    override fun navigate(action: VoiceActionId) {
        context.sendBroadcast(
            Intent(ACTION_EXECUTE_VOICE_ACTION)
                .setPackage(context.packageName)
                .putExtra(EXTRA_VOICE_ACTION_ID, action.name)
        )
    }

    override fun requestUnlock() {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, R.string.voice_action_unlock_required, Toast.LENGTH_SHORT).show()
        }
    }
}
