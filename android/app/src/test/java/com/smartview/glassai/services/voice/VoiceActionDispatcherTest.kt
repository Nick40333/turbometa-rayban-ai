package com.smartview.glassai.services.voice

import android.app.PendingIntent
import android.content.Intent
import com.smartview.glassai.ui.navigation.routeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun `unlocked background dispatch requests host launch and retains pending until ack`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))

        assertEquals(DispatchResult.DeliveryPending, dispatcher.dispatch(VoiceActionId.QUICK_VISION, "s1"))
        assertEquals(listOf(VoiceActionId.QUICK_VISION), platform.hostLaunchRequests)
        assertEquals(VoiceActionId.QUICK_VISION, dispatcher.pendingAction()?.action)
    }

    @Test
    fun `locked device defers a single action without requesting an activity launch`() {
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000))

        assertEquals(DispatchResult.PendingUnlock, dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"))
        assertEquals(VoiceActionId.LIVE_AI, dispatcher.pendingAction()?.action)
        assertEquals("s1", dispatcher.pendingAction()?.sessionId)
        assertEquals(1, platform.unlockPromptCount)
        assertTrue(platform.hostLaunchRequests.isEmpty())
    }

    @Test
    fun `new instruction replaces the previous pending action`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")

        clock.nowMs = 2_000
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        assertEquals(PendingVoiceAction(VoiceActionId.WORD_LEARN, "s2", 2_000), dispatcher.pendingAction())
        assertEquals(1, platform.deliveryClearCount)
    }

    @Test
    fun `resume after unlock signals a consumer but does not clear pending`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LEAN_EAT, "s1")
        val pending = dispatcher.pendingAction()

        platform.locked = false
        clock.nowMs = 61_000

        assertEquals(DispatchResult.DeliveryPending, dispatcher.resumePendingAfterUnlock())
        assertEquals(listOf(VoiceActionId.LEAN_EAT), platform.pendingSignals)
        assertSame(pending, dispatcher.pendingAction())
    }

    @Test
    fun `expired pending action is cleared without signaling a consumer`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
        platform.locked = false
        clock.nowMs = 61_001

        assertEquals(DispatchResult.Expired, dispatcher.resumePendingAfterUnlock())
        assertTrue(platform.pendingSignals.isEmpty())
        assertEquals(1, platform.deliveryClearCount)
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `ack clears only the exact pending delivery`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
        val oldPending = requireNotNull(dispatcher.pendingAction())
        clock.nowMs = 2_000
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        assertFalse(dispatcher.acknowledgeDelivery(oldPending))
        assertEquals(VoiceActionId.WORD_LEARN, dispatcher.pendingAction()?.action)
        assertEquals(1, platform.deliveryClearCount)
        assertTrue(dispatcher.acknowledgeDelivery(requireNotNull(dispatcher.pendingAction())))
        assertNull(dispatcher.pendingAction())
        assertEquals(2, platform.deliveryClearCount)
    }

    @Test
    fun `safe action intent preserves an existing matching pending timestamp`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_STREAM, "s1")
        val original = dispatcher.pendingAction()

        clock.nowMs = 30_000
        dispatcher.acceptActionIntent(VoiceActionId.LIVE_STREAM)

        assertSame(original, dispatcher.pendingAction())
        assertEquals(listOf(VoiceActionId.LIVE_STREAM), platform.pendingSignals)
    }

    @Test
    fun `stale action intent cannot replace the latest pending instruction`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "new-session")
        val latest = dispatcher.pendingAction()

        assertEquals(DispatchResult.Ignored, dispatcher.acceptActionIntent(VoiceActionId.QUICK_VISION))

        assertSame(latest, dispatcher.pendingAction())
        assertTrue(platform.pendingSignals.isEmpty())
    }

    @Test
    fun `activity launch exception immediately publishes notification fallback`() {
        val scheduled = mutableListOf<VoiceActionId>()
        val shown = mutableListOf<VoiceActionId>()
        val launcher = ReliableActionHostLauncher(
            launchActivity = { throw SecurityException("background launch blocked") },
            scheduleFallbackNotification = scheduled::add,
            showFallbackNotification = shown::add,
        )

        launcher.request(VoiceActionId.LIVE_AI)

        assertTrue(scheduled.isEmpty())
        assertEquals(listOf(VoiceActionId.LIVE_AI), shown)
    }

    @Test
    fun `successful activity launch schedules fallback for silent OEM blocking`() {
        val launched = mutableListOf<VoiceActionId>()
        val scheduled = mutableListOf<VoiceActionId>()
        val launcher = ReliableActionHostLauncher(
            launchActivity = launched::add,
            scheduleFallbackNotification = scheduled::add,
            showFallbackNotification = { error("unexpected immediate fallback") },
        )

        launcher.request(VoiceActionId.LEAN_EAT)

        assertEquals(listOf(VoiceActionId.LEAN_EAT), launched)
        assertEquals(listOf(VoiceActionId.LEAN_EAT), scheduled)
    }

    @Test
    fun `host launch and fallback intents use the required safe flags`() {
        assertTrue(VOICE_ACTION_ACTIVITY_FLAGS and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(VOICE_ACTION_ACTIVITY_FLAGS and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(VOICE_ACTION_PENDING_INTENT_FLAGS and PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(VOICE_ACTION_PENDING_INTENT_FLAGS and PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }

    @Test
    fun `valid activity intent is accepted then marked consumed`() {
        val accepted = mutableListOf<VoiceActionId>()
        var consumed = false

        val handled = consumeVoiceActionIntent(
            intentAction = ACTION_EXECUTE_VOICE_ACTION,
            actionIdValue = VoiceActionId.WORD_LEARN.name,
            accept = accepted::add,
            markConsumed = { consumed = true },
        )

        assertTrue(handled)
        assertEquals(listOf(VoiceActionId.WORD_LEARN), accepted)
        assertTrue(consumed)
    }

    @Test
    fun `invalid activity intent is ignored without consuming it`() {
        var consumed = false

        val handled = consumeVoiceActionIntent(
            intentAction = ACTION_EXECUTE_VOICE_ACTION,
            actionIdValue = "rtmp_stream",
            accept = { error("invalid action must not be accepted") },
            markConsumed = { consumed = true },
        )

        assertFalse(handled)
        assertFalse(consumed)
    }
}

internal class FakeVoiceActionPlatform(
    var locked: Boolean,
) : VoiceActionPlatform {
    val hostLaunchRequests = mutableListOf<VoiceActionId>()
    val pendingSignals = mutableListOf<VoiceActionId>()
    var unlockPromptCount = 0
    var deliveryClearCount = 0

    override fun isDeviceLocked(): Boolean = locked

    override fun requestActionHost(action: VoiceActionId) {
        hostLaunchRequests += action
    }

    override fun signalPendingAction(action: VoiceActionId) {
        pendingSignals += action
    }

    override fun requestUnlock() {
        unlockPromptCount += 1
    }

    override fun clearPendingDelivery() {
        deliveryClearCount += 1
    }
}

internal fun fakePlatform(locked: Boolean) = FakeVoiceActionPlatform(locked)

internal fun clockAt(nowMs: Long): ElapsedClock = ElapsedClock { nowMs }

internal class MutableElapsedClock(var nowMs: Long) : ElapsedClock {
    override fun nowMs(): Long = nowMs
}
