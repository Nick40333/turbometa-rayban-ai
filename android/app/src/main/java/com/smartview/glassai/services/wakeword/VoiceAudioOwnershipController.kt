package com.smartview.glassai.services.wakeword

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface WakeAudioRoute {
    suspend fun pauseForLiveAi()
    suspend fun resumeAfterLiveAiIfEnabled()
}

/**
 * Application-level owner for the phone microphone. Live AI must acquire this owner before opening
 * either provider's AudioRecord, and release it only after that recorder has been closed.
 */
internal class VoiceAudioOwnershipController {
    private val transitionMutex = Mutex()
    private val stateLock = Any()
    private var wakeRoute: WakeAudioRoute? = null
    private var liveAiOwner: Any? = null

    val isLiveAiActive: Boolean
        get() = synchronized(stateLock) { liveAiOwner != null }

    fun registerWakeRoute(route: WakeAudioRoute) {
        synchronized(stateLock) {
            wakeRoute = route
        }
    }

    fun unregisterWakeRoute(route: WakeAudioRoute) {
        synchronized(stateLock) {
            if (wakeRoute === route) wakeRoute = null
        }
    }

    suspend fun acquireLiveAi(owner: Any): Boolean = transitionMutex.withLock {
        val route = synchronized(stateLock) {
            when {
                liveAiOwner === owner -> return@withLock true
                liveAiOwner != null -> return@withLock false
                else -> {
                    liveAiOwner = owner
                    wakeRoute
                }
            }
        }
        try {
            route?.pauseForLiveAi()
            true
        } catch (error: Throwable) {
            synchronized(stateLock) {
                if (liveAiOwner === owner) liveAiOwner = null
            }
            throw error
        }
    }

    suspend fun releaseLiveAi(owner: Any): Boolean = transitionMutex.withLock {
        val route = synchronized(stateLock) {
            if (liveAiOwner !== owner) return@withLock false
            liveAiOwner = null
            wakeRoute
        }
        route?.resumeAfterLiveAiIfEnabled()
        true
    }
}

internal object ApplicationVoiceAudioOwnershipController {
    val instance = VoiceAudioOwnershipController()
}

internal enum class LiveAiMicrophoneProvider {
    OMNI,
    GEMINI,
}

/** Serializes the two Live AI entry points and preserves stop-recorder-before-resume ordering. */
internal class LiveAiMicrophoneRoute(
    private val ownership: VoiceAudioOwnershipController,
    private val startRecorder: (LiveAiMicrophoneProvider) -> Boolean,
    private val stopRecorder: (LiveAiMicrophoneProvider) -> Unit,
) {
    private val transitionMutex = Mutex()
    private val ownerToken = Any()
    private var activeProvider: LiveAiMicrophoneProvider? = null

    suspend fun start(provider: LiveAiMicrophoneProvider): Boolean = transitionMutex.withLock {
        if (activeProvider == provider) return@withLock true
        if (activeProvider != null) return@withLock false
        if (!ownership.acquireLiveAi(ownerToken)) return@withLock false
        try {
            if (!startRecorder(provider)) {
                ownership.releaseLiveAi(ownerToken)
                return@withLock false
            }
            activeProvider = provider
            true
        } catch (error: Throwable) {
            ownership.releaseLiveAi(ownerToken)
            throw error
        }
    }

    suspend fun stop(): Boolean = transitionMutex.withLock {
        val provider = activeProvider ?: return@withLock false
        try {
            stopRecorder(provider)
        } finally {
            activeProvider = null
            ownership.releaseLiveAi(ownerToken)
        }
        true
    }

    suspend fun restartActive(
        provider: LiveAiMicrophoneProvider,
        restartRecorder: () -> Boolean,
    ): Boolean = transitionMutex.withLock {
        val current = activeProvider
        if (current != null && current != provider) return@withLock false
        if (restartRecorder()) return@withLock true
        if (current == provider) {
            activeProvider = null
            ownership.releaseLiveAi(ownerToken)
        }
        false
    }
}
