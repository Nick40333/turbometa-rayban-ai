package com.smartview.glassai.ui.navigation

import com.smartview.glassai.services.voice.MutableElapsedClock
import com.smartview.glassai.services.voice.VoiceActionDispatcher
import com.smartview.glassai.services.voice.VoiceActionId
import com.smartview.glassai.services.voice.fakePlatform
import com.smartview.glassai.services.voice.parseVoiceActionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordNavigationControllerTest {

    @Test
    fun `pending action is retained without an active consumer`() {
        val dispatcher = dispatcherWithPending()
        val controller = WakeWordNavigationController(dispatcher) { error("must not navigate") }

        controller.onResume()

        assertNotNull(dispatcher.pendingAction())
    }

    @Test
    fun `active consumer does not navigate before lifecycle is resumed`() {
        val destinations = mutableListOf<String>()
        val dispatcher = dispatcherWithPending()
        val controller = WakeWordNavigationController(dispatcher, destinations::add)
        controller.activate()

        controller.onPendingAction()

        assertTrue(destinations.isEmpty())
        assertNotNull(dispatcher.pendingAction())
    }

    @Test
    fun `active resumed consumer navigates once then acknowledges pending`() {
        val destinations = mutableListOf<String>()
        val dispatcher = dispatcherWithPending(VoiceActionId.LIVE_STREAM)
        val controller = WakeWordNavigationController(dispatcher, destinations::add)
        controller.activate()

        controller.onResume()

        assertEquals(listOf(Screen.LiveStream.route), destinations)
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `repeated resume does not navigate an acknowledged action twice`() {
        val destinations = mutableListOf<String>()
        val dispatcher = dispatcherWithPending()
        val controller = WakeWordNavigationController(dispatcher, destinations::add)
        controller.activate()

        controller.onResume()
        controller.onResume()
        controller.onPendingAction()

        assertEquals(listOf(Screen.QuickVision.route), destinations)
    }

    @Test
    fun `action received while paused remains pending until next resume`() {
        val destinations = mutableListOf<String>()
        val platform = fakePlatform(locked = false)
        val dispatcher = VoiceActionDispatcher(platform, MutableElapsedClock(1_000))
        val controller = WakeWordNavigationController(dispatcher, destinations::add)
        controller.activate()
        controller.onResume()
        controller.onPause()
        dispatcher.dispatch(VoiceActionId.WORD_LEARN, "s2")

        controller.onPendingAction()
        assertTrue(destinations.isEmpty())
        assertNotNull(dispatcher.pendingAction())

        controller.onResume()
        assertEquals(listOf(Screen.WordLearn.route), destinations)
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `pending action expires at sixty thousand and one milliseconds`() {
        val destinations = mutableListOf<String>()
        val clock = MutableElapsedClock(1_000)
        val dispatcher = VoiceActionDispatcher(fakePlatform(locked = false), clock)
        dispatcher.dispatch(VoiceActionId.LIVE_AI, "s1")
        val controller = WakeWordNavigationController(dispatcher, destinations::add)
        controller.activate()
        clock.nowMs = 61_001

        controller.onResume()

        assertTrue(destinations.isEmpty())
        assertNull(dispatcher.pendingAction())
    }

    @Test
    fun `failed navigation retains pending for a later resume`() {
        val dispatcher = dispatcherWithPending()
        val controller = WakeWordNavigationController(dispatcher) { throw IllegalStateException("not ready") }
        controller.activate()

        runCatching { controller.onResume() }

        assertNotNull(dispatcher.pendingAction())
    }

    @Test
    fun `invalid intent extra is ignored`() {
        assertNull(parseVoiceActionId("rtmp_stream"))
        assertNull(parseVoiceActionId(null))
    }
}

private fun dispatcherWithPending(
    action: VoiceActionId = VoiceActionId.QUICK_VISION,
): VoiceActionDispatcher = VoiceActionDispatcher(
    platform = fakePlatform(locked = false),
    clock = MutableElapsedClock(1_000),
).also { it.dispatch(action, "s1") }
