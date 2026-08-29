package com.smartview.glassai.services.voice

import com.smartview.glassai.ui.navigation.routeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceActionDispatcherTest {

    @Test
    fun `every safe action maps to the intended route`() {
        assertEquals("quick_vision", routeFor(VoiceActionId.QUICK_VISION))
        assertEquals("live_ai", routeFor(VoiceActionId.LIVE_AI))
        assertEquals("lean_eat", routeFor(VoiceActionId.LEAN_EAT))
        assertEquals("word_learn", routeFor(VoiceActionId.WORD_LEARN))
        assertEquals("live_stream", routeFor(VoiceActionId.LIVE_STREAM))
    }

    @Test
    fun `unlocked device dispatches immediately`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))

        assertEquals(DispatchResult.Dispatched, dispatcher.dispatch(VoiceActionId.QUICK_VISION, "s1"))
        assertEquals(listOf(VoiceActionId.QUICK_VISION), platform.navigatedActions)
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `locked device defers a single action for sixty seconds`() {
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))

        assertEquals(DispatchResult.PendingUnlock, dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"))
        assertEquals(VoiceActionId.LIVE_AI, dispatcher.pendingAction()?.action)
        assertEquals("s1", dispatcher.pendingAction()?.sessionId)
        assertEquals(1, platform.unlockPromptCount)
        assertTrue(platform.navigatedActions.isEmpty())
    }

    @Test
    fun `new locked action replaces the previous pending action`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")

        clock.nowMs = 2_000
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        assertEquals(PendingVoiceAction(VoiceActionId.WORD_LEARN, "s2", 2_000), dispatcher.pendingAction())
    }

    @Test
    fun `pending action navigates after unlock at the sixty second boundary`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LEAN_EAT, "s1")

        platform.locked = false
        clock.nowMs = 61_000

        assertEquals(DispatchResult.Dispatched, dispatcher.resumePendingAfterUnlock())
        assertEquals(listOf(VoiceActionId.LEAN_EAT), platform.navigatedActions)
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `expired pending action is not navigated after unlock`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
        platform.locked = false
        clock.nowMs = 61_001

        assertEquals(DispatchResult.Expired, dispatcher.resumePendingAfterUnlock())
        assertTrue(platform.navigatedActions.isEmpty())
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `resume while still locked leaves pending action untouched`() {
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))
        dispatcher.dispatch(VoiceActionId.LIVE_STREAM, "s1")

        assertEquals(DispatchResult.PendingUnlock, dispatcher.resumePendingAfterUnlock())
        assertEquals(VoiceActionId.LIVE_STREAM, dispatcher.pendingAction()?.action)
        assertTrue(platform.navigatedActions.isEmpty())
    }

    @Test
    fun `resume without a pending action does nothing`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))

        assertEquals(DispatchResult.NoPending, dispatcher.resumePendingAfterUnlock())
        assertTrue(platform.navigatedActions.isEmpty())
    }
}

private class FakeVoiceActionPlatform(
    var locked: Boolean,
) : VoiceActionPlatform {
    val navigatedActions = mutableListOf<VoiceActionId>()
    var unlockPromptCount = 0

    override fun isDeviceLocked(): Boolean = locked

    override fun navigate(action: VoiceActionId) {
        navigatedActions += action
    }

    override fun requestUnlock() {
        unlockPromptCount += 1
    }
}

private fun fakePlatform(locked: Boolean) = FakeVoiceActionPlatform(locked)

private fun clockAt(nowMs: Long): ElapsedClock = ElapsedClock { nowMs }

private class MutableElapsedClock(var nowMs: Long) : ElapsedClock {
    override fun nowMs(): Long = nowMs
}
