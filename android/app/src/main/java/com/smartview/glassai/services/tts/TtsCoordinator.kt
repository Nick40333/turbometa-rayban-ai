package com.smartview.glassai.services.tts

import java.util.Locale

object TtsStatus {
    const val SUCCESS = 0
    const val ERROR = -1
    const val LANGUAGE_NOT_SUPPORTED = -2
    const val AVAILABLE = 0
}

interface TtsUtteranceListener {
    fun onDone(utteranceId: String)
    fun onError(utteranceId: String)
}

interface TtsEngine {
    val currentEngine: String?
    var utteranceListener: TtsUtteranceListener?

    fun setLanguage(locale: Locale): Int
    fun setSpeechRate(rate: Float)
    fun speak(text: String, utteranceId: String): Int
    fun stop()
    fun shutdown()
}

interface TtsEngineFactory {
    fun create(requestedPackage: String, onInit: (Int) -> Unit): TtsEngine
}

interface TtsScheduledTask {
    fun cancel()
}

interface TtsScheduler {
    fun schedule(delayMs: Long, action: () -> Unit): TtsScheduledTask
}

sealed interface TtsEvent {
    data class InitStarted(val packageName: String) : TtsEvent
    data class InitStatus(val packageName: String, val status: Int) : TtsEvent
    data class InitTimedOut(val packageName: String) : TtsEvent
    data class CandidateRejected(val packageName: String, val reason: String) : TtsEvent
    data class LanguageAvailability(val packageName: String, val locale: Locale, val result: Int) : TtsEvent
    data class Selected(val packageName: String) : TtsEvent
    data object Unavailable : TtsEvent
    data class SpeakEnqueue(val packageName: String, val result: Int) : TtsEvent
    data class UtteranceTerminal(val packageName: String, val outcome: TtsUtteranceOutcome) : TtsEvent
}

class TtsCoordinator(
    private val candidates: List<String>,
    private val factory: TtsEngineFactory,
    private val scheduler: TtsScheduler,
    private val systemPromptLocale: Locale,
    private val outputLocale: Locale,
    private val initTimeoutMs: Long,
    private val utteranceTimeoutMs: Long,
    private val onEvent: (TtsEvent) -> Unit = {},
    private val onUnavailable: () -> Unit = {},
) {
    private data class Attempt(
        val generation: Long,
        val requestedPackage: String,
        var engine: TtsEngine? = null,
        var pendingStatus: Int? = null,
        var timeout: TtsScheduledTask? = null,
        var retired: Boolean = false,
    )

    private data class PendingUtterance(
        val id: String,
        val completion: (TtsUtteranceOutcome) -> Unit,
        var timeout: TtsScheduledTask? = null,
        var completed: Boolean = false,
    )

    private var destroyed = false
    private var generation = 0L
    private var utteranceGeneration = 0L
    private var nextCandidateIndex = 0
    private var activeAttempt: Attempt? = null
    private var readyEngine: TtsEngine? = null
    private var readyEngineStopIssued = false
    private var pendingUtterance: PendingUtterance? = null

    @Volatile
    var isReady: Boolean = false
        private set
    @Volatile
    var selectedPackage: String? = null
        private set

    @Synchronized
    fun start() {
        if (destroyed || activeAttempt != null || isReady) return
        startNextCandidate()
    }

    @Synchronized
    fun destroy() {
        if (destroyed) return
        destroyed = true
        generation += 1
        activeAttempt?.let(::retireAttempt)
        activeAttempt = null
        val cancelledPending = pendingUtterance != null
        pendingUtterance?.let { completeUtterance(it, TtsUtteranceOutcome.CANCELLED) }
        if (!cancelledPending) stopReadyEngineOnce()
        runCatching { readyEngine?.shutdown() }
        readyEngine = null
        readyEngineStopIssued = false
        isReady = false
        selectedPackage = null
    }

    @Synchronized
    fun speak(text: String, locale: Locale): Int {
        val engine = readyEngine ?: return TtsStatus.ERROR
        if (!supportsLocale(engine, selectedPackage ?: return TtsStatus.ERROR, locale)) return TtsStatus.ERROR
        readyEngineStopIssued = false
        val result = engine.speak(text, nextUtteranceId())
        onEvent(TtsEvent.SpeakEnqueue(requireNotNull(selectedPackage), result))
        return result
    }

    @Synchronized
    fun speakAndWait(
        text: String,
        locale: Locale,
        completion: (TtsUtteranceOutcome) -> Unit,
    ): String? {
        val engine = readyEngine ?: return null
        val packageName = selectedPackage ?: return null
        if (!supportsLocale(engine, packageName, locale)) return null

        pendingUtterance?.let { completeUtterance(it, TtsUtteranceOutcome.CANCELLED) }
        val pending = PendingUtterance(nextUtteranceId(), completion)
        pendingUtterance = pending
        readyEngineStopIssued = false
        val result = engine.speak(text, pending.id)
        onEvent(TtsEvent.SpeakEnqueue(packageName, result))
        if (result != TtsStatus.SUCCESS) {
            completeUtterance(pending, TtsUtteranceOutcome.ENQUEUE_ERROR)
            return pending.id
        }

        if (pendingUtterance === pending && !pending.completed) {
            pending.timeout = scheduler.schedule(utteranceTimeoutMs) {
                completeUtterance(pending, TtsUtteranceOutcome.TIMEOUT)
            }
        }
        return pending.id
    }

    @Synchronized
    fun cancelUtterance(utteranceId: String) {
        pendingUtterance
            ?.takeIf { it.id == utteranceId }
            ?.let { completeUtterance(it, TtsUtteranceOutcome.CANCELLED) }
    }

    private fun startNextCandidate() {
        if (destroyed) return
        val requestedPackage = candidates.getOrNull(nextCandidateIndex++)
        if (requestedPackage == null) {
            onEvent(TtsEvent.Unavailable)
            onUnavailable()
            return
        }

        val attempt = Attempt(generation = ++generation, requestedPackage = requestedPackage)
        activeAttempt = attempt
        onEvent(TtsEvent.InitStarted(requestedPackage))
        attempt.timeout = scheduler.schedule(initTimeoutMs) { onAttemptTimeout(attempt) }

        val engine = factory.create(requestedPackage) { status -> onInit(attempt, status) }
        if (!isCurrent(attempt)) {
            engine.shutdown()
            return
        }

        attempt.engine = engine
        attempt.pendingStatus?.let { status -> processInit(attempt, status) }
    }

    @Synchronized
    private fun onAttemptTimeout(attempt: Attempt) {
        if (!isCurrent(attempt)) return
        onEvent(TtsEvent.InitTimedOut(attempt.requestedPackage))
        rejectAttempt(attempt, "init_timeout")
    }

    @Synchronized
    private fun onInit(attempt: Attempt, status: Int) {
        if (!isCurrent(attempt)) return
        onEvent(TtsEvent.InitStatus(attempt.requestedPackage, status))
        if (attempt.engine == null) {
            attempt.pendingStatus = status
            return
        }
        processInit(attempt, status)
    }

    private fun processInit(attempt: Attempt, status: Int) {
        if (!isCurrent(attempt)) return
        val engine = attempt.engine ?: return
        attempt.pendingStatus = null
        if (status != TtsStatus.SUCCESS) {
            rejectAttempt(attempt, "init_status_$status")
            return
        }
        if (engine.currentEngine != null && engine.currentEngine != attempt.requestedPackage) {
            rejectAttempt(attempt, "current_engine_mismatch")
            return
        }
        if (!supportsLocale(engine, attempt.requestedPackage, systemPromptLocale) ||
            !supportsLocale(engine, attempt.requestedPackage, outputLocale)
        ) {
            rejectAttempt(attempt, "required_language_unavailable")
            return
        }

        attempt.timeout?.cancel()
        activeAttempt = null
        readyEngine = engine
        readyEngineStopIssued = false
        selectedPackage = attempt.requestedPackage
        isReady = true
        engine.setSpeechRate(1.1f)
        engine.utteranceListener = object : TtsUtteranceListener {
            override fun onDone(utteranceId: String) {
                onUtteranceDone(utteranceId)
            }

            override fun onError(utteranceId: String) {
                onUtteranceError(utteranceId)
            }
        }
        onEvent(TtsEvent.Selected(attempt.requestedPackage))
    }

    private fun supportsLocale(engine: TtsEngine, packageName: String, locale: Locale): Boolean {
        val result = engine.setLanguage(locale)
        onEvent(TtsEvent.LanguageAvailability(packageName, locale, result))
        return result >= TtsStatus.AVAILABLE
    }

    private fun rejectAttempt(attempt: Attempt, reason: String) {
        if (!isCurrent(attempt)) return
        onEvent(TtsEvent.CandidateRejected(attempt.requestedPackage, reason))
        retireAttempt(attempt)
        activeAttempt = null
        startNextCandidate()
    }

    private fun retireAttempt(attempt: Attempt) {
        attempt.retired = true
        attempt.timeout?.cancel()
        attempt.engine?.shutdown()
    }

    private fun isCurrent(attempt: Attempt): Boolean =
        !destroyed && activeAttempt === attempt && !attempt.retired

    @Synchronized
    private fun onUtteranceDone(utteranceId: String) {
        pendingUtterance
            ?.takeIf { it.id == utteranceId }
            ?.let { completeUtterance(it, TtsUtteranceOutcome.DONE) }
    }

    @Synchronized
    private fun onUtteranceError(utteranceId: String) {
        pendingUtterance
            ?.takeIf { it.id == utteranceId }
            ?.let { completeUtterance(it, TtsUtteranceOutcome.ERROR) }
    }

    @Synchronized
    private fun completeUtterance(pending: PendingUtterance, outcome: TtsUtteranceOutcome) {
        if (pendingUtterance !== pending || pending.completed) return
        pending.completed = true
        pending.timeout?.cancel()
        pendingUtterance = null
        if (outcome == TtsUtteranceOutcome.CANCELLED || outcome == TtsUtteranceOutcome.TIMEOUT) {
            stopReadyEngineOnce()
        }
        selectedPackage?.let { packageName -> onEvent(TtsEvent.UtteranceTerminal(packageName, outcome)) }
        pending.completion(outcome)
    }

    private fun stopReadyEngineOnce() {
        val engine = readyEngine ?: return
        if (readyEngineStopIssued) return
        readyEngineStopIssued = true
        runCatching { engine.stop() }
    }

    private fun nextUtteranceId(): String = "qv_${++utteranceGeneration}"
}
