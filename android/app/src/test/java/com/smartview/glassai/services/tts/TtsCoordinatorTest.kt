package com.smartview.glassai.services.tts

import com.smartview.glassai.services.voice.ManagedVoiceSessionTts
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsCoordinatorTest {

    @Test
    fun `immediate init callback before factory returns owns the requested engine`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val factory = FakeFactory(listOf(engine), invokeInitBeforeReturn = true)
        val coordinator = coordinator(factory, scheduler, listOf("engine.a"))

        coordinator.start()

        assertTrue(coordinator.isReady)
        assertEquals("engine.a", coordinator.selectedPackage)
        assertFalse(engine.shutdownCalled)
    }

    @Test
    fun `stale callback cannot replace a newer ready engine`() {
        val scheduler = FakeScheduler()
        val first = FakeEngine("engine.first")
        val second = FakeEngine("engine.second")
        val factory = FakeFactory(listOf(first, second))
        val coordinator = coordinator(factory, scheduler, listOf("engine.first", "engine.second"))

        coordinator.start()
        factory.init("engine.first", TtsStatus.ERROR)
        factory.init("engine.second", TtsStatus.SUCCESS)
        factory.init("engine.first", TtsStatus.SUCCESS)

        assertTrue(coordinator.isReady)
        assertEquals("engine.second", coordinator.selectedPackage)
        assertTrue(first.shutdownCalled)
        assertFalse(second.shutdownCalled)
    }

    @Test
    fun `hung candidate times out and deterministically advances to the next engine`() {
        val scheduler = FakeScheduler()
        val first = FakeEngine("engine.first")
        val second = FakeEngine("engine.second")
        val factory = FakeFactory(listOf(first, second))
        val coordinator = coordinator(factory, scheduler, listOf("engine.first", "engine.second"))

        coordinator.start()
        scheduler.runNext()
        factory.init("engine.second", TtsStatus.SUCCESS)

        assertTrue(first.shutdownCalled)
        assertEquals(listOf("engine.first", "engine.second"), factory.requestedPackages)
        assertEquals("engine.second", coordinator.selectedPackage)
    }

    @Test
    fun `engine that internally falls back to another package is rejected`() {
        val scheduler = FakeScheduler()
        val mismatched = FakeEngine("engine.requested", currentEngine = "engine.fallback")
        val selected = FakeEngine("engine.selected")
        val factory = FakeFactory(listOf(mismatched, selected))
        val coordinator = coordinator(factory, scheduler, listOf("engine.requested", "engine.selected"))

        coordinator.start()
        factory.init("engine.requested", TtsStatus.SUCCESS)
        factory.init("engine.selected", TtsStatus.SUCCESS)

        assertTrue(mismatched.shutdownCalled)
        assertEquals("engine.selected", coordinator.selectedPackage)
    }

    @Test
    fun `unknown engine identity accepts a successful explicit candidate`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a", currentEngine = null)
        val factory = FakeFactory(listOf(engine))
        val coordinator = coordinator(factory, scheduler, listOf("engine.a"))

        coordinator.start()
        factory.init("engine.a", TtsStatus.SUCCESS)

        assertTrue(coordinator.isReady)
        assertEquals("engine.a", coordinator.selectedPackage)
        assertFalse(engine.shutdownCalled)
    }

    @Test
    fun `destroy during initialization invalidates timer and late callback`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val factory = FakeFactory(listOf(engine))
        val coordinator = coordinator(factory, scheduler, listOf("engine.a"))

        coordinator.start()
        coordinator.destroy()
        factory.init("engine.a", TtsStatus.SUCCESS)
        scheduler.runAll()

        assertFalse(coordinator.isReady)
        assertNull(coordinator.selectedPackage)
        assertTrue(engine.shutdownCalled)
        assertTrue(scheduler.tasks.all(FakeScheduler.Task::cancelled))
    }

    @Test
    fun `candidate must support both system prompt and configured output locales`() {
        val scheduler = FakeScheduler()
        val unsupportedOutput = FakeEngine("engine.a").apply {
            languageResults[Locale.US] = TtsStatus.AVAILABLE
            languageResults[Locale.SIMPLIFIED_CHINESE] = TtsStatus.LANGUAGE_NOT_SUPPORTED
        }
        val factory = FakeFactory(listOf(unsupportedOutput))
        var unavailable = false
        val coordinator = coordinator(
            factory = factory,
            scheduler = scheduler,
            candidates = listOf("engine.a"),
            outputLocale = Locale.SIMPLIFIED_CHINESE,
            onUnavailable = { unavailable = true },
        )

        coordinator.start()
        factory.init("engine.a", TtsStatus.SUCCESS)

        assertFalse(coordinator.isReady)
        assertTrue(unavailable)
        assertTrue(unsupportedOutput.shutdownCalled)
    }

    @Test
    fun `only matching utterance completion resolves and listener is not replaced`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val factory = FakeFactory(listOf(engine))
        val coordinator = readyCoordinator(factory, scheduler)
        val outcomes = mutableListOf<TtsUtteranceOutcome>()

        val utteranceId = coordinator.speakAndWait("result", Locale.US, outcomes::add)
        engine.done("other")
        assertTrue(outcomes.isEmpty())
        engine.done(requireNotNull(utteranceId))
        engine.done(requireNotNull(utteranceId))

        assertEquals(listOf(TtsUtteranceOutcome.DONE), outcomes)
        assertEquals(0, engine.stopCount)
        assertEquals(1, engine.listenerSetCount)

        coordinator.destroy()
        assertEquals(1, engine.stopCount)
    }

    @Test
    fun `cancellation stops the engine exactly once before terminal callback`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val coordinator = readyCoordinator(FakeFactory(listOf(engine)), scheduler)
        val order = engine.lifecycleEvents
        val utteranceId = requireNotNull(
            coordinator.speakAndWait("result", Locale.US) { outcome -> order += "terminal:$outcome" },
        )

        coordinator.cancelUtterance(utteranceId)
        coordinator.cancelUtterance(utteranceId)
        engine.error(utteranceId)

        assertEquals(listOf("stop", "terminal:CANCELLED"), order)
        assertEquals(1, engine.stopCount)

        coordinator.destroy()
        assertEquals(1, engine.stopCount)
    }

    @Test
    fun `timeout stops the engine exactly once before terminal callback`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val coordinator = readyCoordinator(FakeFactory(listOf(engine)), scheduler)
        val order = engine.lifecycleEvents
        val utteranceId = requireNotNull(
            coordinator.speakAndWait("result", Locale.US) { outcome -> order += "terminal:$outcome" },
        )

        scheduler.runNext()
        engine.done(utteranceId)

        assertEquals(listOf("stop", "terminal:TIMEOUT"), order)
        assertEquals(1, engine.stopCount)

        coordinator.destroy()
        assertEquals(1, engine.stopCount)
    }

    @Test
    fun `destroy with a pending utterance stops and shuts down only once`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val coordinator = readyCoordinator(FakeFactory(listOf(engine)), scheduler)
        val order = engine.lifecycleEvents
        coordinator.speakAndWait("result", Locale.US) { outcome -> order += "terminal:$outcome" }

        coordinator.destroy()
        coordinator.destroy()

        assertEquals(listOf("stop", "terminal:CANCELLED", "shutdown"), order)
        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.shutdownCount)
    }

    @Test
    fun `managed adapter close lets coordinator stop a pending engine only once`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val coordinator = readyCoordinator(FakeFactory(listOf(engine)), scheduler)
        val managed = ManagedVoiceSessionTts(
            enqueue = { text, terminal ->
                coordinator.speakAndWait(text, Locale.US) { terminal() }
            },
            cancel = coordinator::cancelUtterance,
            destroy = coordinator::destroy,
        )
        managed.speak("result") {}

        managed.close()

        assertEquals(1, engine.stopCount)
        assertEquals(1, engine.shutdownCount)
    }

    @Test
    fun `enqueue failure timeout and cancellation each finish an utterance once`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val factory = FakeFactory(listOf(engine))
        val coordinator = readyCoordinator(factory, scheduler)

        engine.speakResult = TtsStatus.ERROR
        val enqueueOutcomes = mutableListOf<TtsUtteranceOutcome>()
        coordinator.speakAndWait("result", Locale.US, enqueueOutcomes::add)
        assertEquals(listOf(TtsUtteranceOutcome.ENQUEUE_ERROR), enqueueOutcomes)

        engine.speakResult = TtsStatus.SUCCESS
        val timeoutOutcomes = mutableListOf<TtsUtteranceOutcome>()
        val timeoutId = requireNotNull(coordinator.speakAndWait("result", Locale.US, timeoutOutcomes::add))
        scheduler.runNext()
        engine.done(timeoutId)
        assertEquals(listOf(TtsUtteranceOutcome.TIMEOUT), timeoutOutcomes)

        val cancellationOutcomes = mutableListOf<TtsUtteranceOutcome>()
        val cancellationId = requireNotNull(coordinator.speakAndWait("result", Locale.US, cancellationOutcomes::add))
        coordinator.cancelUtterance(cancellationId)
        engine.error(cancellationId)
        assertEquals(listOf(TtsUtteranceOutcome.CANCELLED), cancellationOutcomes)
    }

    @Test
    fun `new queued utterance cancels the prior waiter without replacing the listener`() {
        val scheduler = FakeScheduler()
        val engine = FakeEngine("engine.a")
        val factory = FakeFactory(listOf(engine))
        val coordinator = readyCoordinator(factory, scheduler)
        val first = mutableListOf<TtsUtteranceOutcome>()
        val second = mutableListOf<TtsUtteranceOutcome>()

        coordinator.speakAndWait("first", Locale.US, first::add)
        val secondId = requireNotNull(coordinator.speakAndWait("second", Locale.US, second::add))
        engine.done(secondId)

        assertEquals(listOf(TtsUtteranceOutcome.CANCELLED), first)
        assertEquals(listOf(TtsUtteranceOutcome.DONE), second)
        assertEquals(1, engine.listenerSetCount)
    }

    private fun coordinator(
        factory: FakeFactory,
        scheduler: FakeScheduler,
        candidates: List<String>,
        outputLocale: Locale = Locale.US,
        onUnavailable: () -> Unit = {},
    ) = TtsCoordinator(
        candidates = candidates,
        factory = factory,
        scheduler = scheduler,
        systemPromptLocale = Locale.US,
        outputLocale = outputLocale,
        initTimeoutMs = 100,
        utteranceTimeoutMs = 100,
        onUnavailable = onUnavailable,
    )

    private fun readyCoordinator(factory: FakeFactory, scheduler: FakeScheduler): TtsCoordinator {
        val coordinator = coordinator(factory, scheduler, listOf("engine.a"))
        coordinator.start()
        factory.init("engine.a", TtsStatus.SUCCESS)
        return coordinator
    }

    private class FakeFactory(
        engines: List<FakeEngine>,
        private val invokeInitBeforeReturn: Boolean = false,
    ) : TtsEngineFactory {
        private val enginesByPackage = engines.associateBy(FakeEngine::requestedPackage)
        private val callbacks = mutableMapOf<String, (Int) -> Unit>()
        val requestedPackages = mutableListOf<String>()

        override fun create(requestedPackage: String, onInit: (Int) -> Unit): TtsEngine {
            requestedPackages += requestedPackage
            callbacks[requestedPackage] = onInit
            val engine = enginesByPackage.getValue(requestedPackage)
            if (invokeInitBeforeReturn) onInit(TtsStatus.SUCCESS)
            return engine
        }

        fun init(requestedPackage: String, status: Int) {
            callbacks.getValue(requestedPackage).invoke(status)
        }
    }

    private class FakeEngine(
        val requestedPackage: String,
        override val currentEngine: String? = requestedPackage,
    ) : TtsEngine {
        override var utteranceListener: TtsUtteranceListener? = null
            set(value) {
                listenerSetCount += 1
                field = value
            }
        val languageResults = mutableMapOf<Locale, Int>()
        var speakResult: Int = TtsStatus.SUCCESS
        var shutdownCalled = false
        var shutdownCount = 0
        var stopCount = 0
        var listenerSetCount = 0
        val lifecycleEvents = mutableListOf<String>()

        override fun setLanguage(locale: Locale): Int = languageResults[locale] ?: TtsStatus.AVAILABLE
        override fun setSpeechRate(rate: Float) = Unit
        override fun speak(text: String, utteranceId: String): Int = speakResult
        override fun stop() {
            stopCount += 1
            lifecycleEvents += "stop"
        }
        override fun shutdown() {
            shutdownCalled = true
            shutdownCount += 1
            lifecycleEvents += "shutdown"
        }

        fun done(id: String) = utteranceListener?.onDone(id)
        fun error(id: String) = utteranceListener?.onError(id)
    }

    private class FakeScheduler : TtsScheduler {
        data class Task(
            val action: () -> Unit,
            var cancelled: Boolean = false,
        ) : TtsScheduledTask {
            override fun cancel() {
                cancelled = true
            }
        }

        val tasks = mutableListOf<Task>()

        override fun schedule(delayMs: Long, action: () -> Unit): TtsScheduledTask =
            Task(action).also(tasks::add)

        fun runNext() {
            tasks.firstOrNull { !it.cancelled }?.let { task ->
                task.cancelled = true
                task.action()
            }
        }

        fun runAll() {
            while (tasks.any { !it.cancelled }) runNext()
        }
    }
}
