package com.smartview.glassai.services.voice

import android.app.PendingIntent
import android.content.Intent
import com.smartview.glassai.ui.navigation.routeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
    fun `unlocked background dispatch launches host with unpredictable command id and retains pending`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(
            DispatchResult.ActivityLaunchRequested,
            dispatcher.dispatch(VoiceActionId.QUICK_VISION, "s1"),
        )
        assertEquals(listOf(ActionHostRequest(VoiceActionId.QUICK_VISION, COMMAND_1)), platform.hostLaunchRequests)
        assertEquals(COMMAND_1, dispatcher.pendingAction()?.commandId)
    }

    @Test
    fun `default command ids are unique valid UUIDs`() {
        val generator = RandomVoiceCommandIdGenerator

        val first = generator.nextCommandId()
        val second = generator.nextCommandId()

        assertTrue(isValidVoiceCommandId(first))
        assertTrue(isValidVoiceCommandId(second))
        assertNotEquals(first, second)
    }

    @Test
    fun `locked device defers without requesting an activity launch`() {
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(DispatchResult.PendingUnlock, dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"))
        assertEquals(COMMAND_1, dispatcher.pendingAction()?.commandId)
        assertEquals(1, platform.unlockPromptCount)
        assertTrue(platform.hostLaunchRequests.isEmpty())
    }

    @Test
    fun `new instruction replaces the previous pending action and fallback`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock, fixedCommandIds(COMMAND_1, COMMAND_2))
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")

        clock.nowMs = 2_000
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        assertEquals(VoiceActionId.WORD_LEARN, dispatcher.pendingAction()?.action)
        assertEquals(COMMAND_2, dispatcher.pendingAction()?.commandId)
        assertEquals(1, platform.deliveryClearCount)
    }

    @Test
    fun `resume after unlock signals consumer without clearing pending`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock, fixedCommandIds(COMMAND_1))
        dispatcher.dispatch(VoiceActionId.LEAN_EAT, "s1")
        val pending = dispatcher.pendingAction()

        platform.locked = false
        clock.nowMs = 61_000

        assertEquals(DispatchResult.DeliveryPending, dispatcher.resumePendingAfterUnlock())
        assertEquals(listOf(VoiceActionId.LEAN_EAT), platform.pendingSignals)
        assertSame(pending, dispatcher.pendingAction())
    }

    @Test
    fun `expired pending action is cleared without signaling consumer`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = true)
        val dispatcher = VoiceActionDispatcher(platform, clock, fixedCommandIds(COMMAND_1))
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
        val dispatcher = VoiceActionDispatcher(platform, clock, fixedCommandIds(COMMAND_1, COMMAND_2))
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
        val oldPending = requireNotNull(dispatcher.pendingAction())
        clock.nowMs = 2_000
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        assertFalse(dispatcher.acknowledgeDelivery(oldPending))
        assertEquals(COMMAND_2, dispatcher.pendingAction()?.commandId)
        assertTrue(dispatcher.acknowledgeDelivery(requireNotNull(dispatcher.pendingAction())))
        assertNull(dispatcher.pendingAction())
        assertEquals(2, platform.deliveryClearCount)
    }

    @Test
    fun `matching activity command preserves existing pending timestamp`() {
        val clock = MutableElapsedClock(1_000)
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clock, fixedCommandIds(COMMAND_1))
        dispatcher.dispatch(VoiceActionId.LIVE_STREAM, "s1")
        val original = dispatcher.pendingAction()

        clock.nowMs = 30_000
        dispatcher.acceptActionIntent(VoiceActionId.LIVE_STREAM, COMMAND_1)

        assertSame(original, dispatcher.pendingAction())
        assertEquals(listOf(VoiceActionId.LIVE_STREAM), platform.pendingSignals)
    }

    @Test
    fun `application scoped broadcast creates a safe pending action without launching a host`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(
            DispatchResult.DeliveryPending,
            dispatcher.acceptApplicationScopedBroadcast(VoiceActionId.WORD_LEARN),
        )
        assertEquals(VoiceActionId.WORD_LEARN, dispatcher.pendingAction()?.action)
        assertEquals(COMMAND_1, dispatcher.pendingAction()?.commandId)
        assertTrue(platform.hostLaunchRequests.isEmpty())
    }

    @Test
    fun `stale command id cannot replace latest pending even for same action`() {
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_2))
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "new-session")
        val latest = dispatcher.pendingAction()

        assertEquals(DispatchResult.Ignored, dispatcher.acceptActionIntent(VoiceActionId.LIVE_AI, COMMAND_1))

        assertSame(latest, dispatcher.pendingAction())
        assertTrue(platform.pendingSignals.isEmpty())
    }

    @Test
    fun `notification permission denial is reported and pending is retained`() {
        val platform = fakePlatform(locked = false).apply {
            hostRequestResult = ActionHostRequestResult.NotificationPermissionDenied
        }
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(
            DispatchResult.NotificationPermissionDenied,
            dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"),
        )
        assertNotNull(dispatcher.pendingAction())
        assertEquals(0, platform.deliveryClearCount)
    }

    @Test
    fun `notification fallback result is preserved for runtime tracking`() {
        val platform = fakePlatform(locked = false).apply {
            hostRequestResult = ActionHostRequestResult.NotificationFallbackPublished
        }
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(
            DispatchResult.NotificationFallbackPublished,
            dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"),
        )
    }

    @Test
    fun `failed notification fallback is reported as a dispatch failure`() {
        val platform = fakePlatform(locked = false).apply {
            hostRequestResult = ActionHostRequestResult.NotificationFallbackFailed
        }
        val dispatcher = VoiceActionDispatcher(platform, clockAt(1_000), fixedCommandIds(COMMAND_1))

        assertEquals(
            DispatchResult.NotificationFallbackFailed,
            dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1"),
        )
    }

    @Test
    fun `activity launch exception publishes permitted notification fallback`() {
        val shown = mutableListOf<ActionHostRequest>()
        val launcher = ReliableActionHostLauncher(
            launchActivity = { _, _ -> throw SecurityException("background launch blocked") },
            scheduleFallbackNotification = { _, _ -> error("must not schedule after launch failure") },
            showFallbackNotification = { action, commandId ->
                shown += ActionHostRequest(action, commandId)
                NotificationFallbackResult.Published
            },
        )

        val result = launcher.request(VoiceActionId.LIVE_AI, COMMAND_1)

        assertEquals(ActionHostRequestResult.NotificationFallbackPublished, result)
        assertEquals(listOf(ActionHostRequest(VoiceActionId.LIVE_AI, COMMAND_1)), shown)
    }

    @Test
    fun `activity launch exception reports denied fallback permission`() {
        val launcher = ReliableActionHostLauncher(
            launchActivity = { _, _ -> throw SecurityException("background launch blocked") },
            scheduleFallbackNotification = { _, _ -> error("must not schedule after launch failure") },
            showFallbackNotification = { _, _ -> NotificationFallbackResult.PermissionDenied },
        )

        assertEquals(
            ActionHostRequestResult.NotificationPermissionDenied,
            launcher.request(VoiceActionId.LEAN_EAT, COMMAND_1),
        )
    }

    @Test
    fun `successful activity launch schedules same command id for silent OEM fallback`() {
        val launched = mutableListOf<ActionHostRequest>()
        val scheduled = mutableListOf<ActionHostRequest>()
        val launcher = ReliableActionHostLauncher(
            launchActivity = { action, commandId -> launched += ActionHostRequest(action, commandId) },
            scheduleFallbackNotification = { action, commandId -> scheduled += ActionHostRequest(action, commandId) },
            showFallbackNotification = { _, _ -> error("unexpected immediate fallback") },
        )

        val result = launcher.request(VoiceActionId.LEAN_EAT, COMMAND_1)

        assertEquals(ActionHostRequestResult.ActivityLaunchRequested, result)
        assertEquals(listOf(ActionHostRequest(VoiceActionId.LEAN_EAT, COMMAND_1)), launched)
        assertEquals(launched, scheduled)
    }

    @Test
    fun `host launch and fallback intents use required safe flags`() {
        assertTrue(VOICE_ACTION_ACTIVITY_FLAGS and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(VOICE_ACTION_ACTIVITY_FLAGS and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(VOICE_ACTION_PENDING_INTENT_FLAGS and PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(VOICE_ACTION_PENDING_INTENT_FLAGS and PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }

    private companion object {
        const val COMMAND_1 = "78d63a8c-e68f-48d0-acad-2bf62bd64bf6"
        const val COMMAND_2 = "db188736-7250-4cd4-b1b2-bf0a8a011d79"
    }
}

internal data class ActionHostRequest(
    val action: VoiceActionId,
    val commandId: String,
)

internal class FakeVoiceActionPlatform(
    var locked: Boolean,
) : VoiceActionPlatform {
    val hostLaunchRequests = mutableListOf<ActionHostRequest>()
    val pendingSignals = mutableListOf<VoiceActionId>()
    var unlockPromptCount = 0
    var deliveryClearCount = 0
    var hostRequestResult = ActionHostRequestResult.ActivityLaunchRequested

    override fun isDeviceLocked(): Boolean = locked

    override fun requestActionHost(action: VoiceActionId, commandId: String): ActionHostRequestResult {
        hostLaunchRequests += ActionHostRequest(action, commandId)
        return hostRequestResult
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

internal fun fixedCommandIds(vararg ids: String): VoiceCommandIdGenerator {
    val remaining = ArrayDeque(ids.toList())
    return VoiceCommandIdGenerator { remaining.removeFirst() }
}
