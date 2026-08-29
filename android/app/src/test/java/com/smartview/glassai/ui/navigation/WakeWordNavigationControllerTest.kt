package com.smartview.glassai.ui.navigation

import com.smartview.glassai.services.voice.VoiceActionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeWordNavigationControllerTest {

    @Test
    fun `valid action navigates to its mapped route`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(destinations::add)
        controller.activate()

        controller.onVoiceAction(VoiceActionId.LIVE_STREAM)

        assertEquals(listOf(Screen.LiveStream.route), destinations)
    }

    @Test
    fun `invalid action value does not navigate`() {
        assertNull(parseVoiceActionId("rtmp_stream"))
    }

    @Test
    fun `missing action value does not navigate`() {
        assertNull(parseVoiceActionId(null))
    }

    @Test
    fun `disposed handler no longer navigates`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(destinations::add)
        controller.activate()
        controller.dispose()

        controller.onVoiceAction(VoiceActionId.QUICK_VISION)

        assertEquals(emptyList<String>(), destinations)
    }
}
