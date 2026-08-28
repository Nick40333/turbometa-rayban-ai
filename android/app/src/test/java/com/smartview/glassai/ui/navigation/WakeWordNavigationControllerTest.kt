package com.smartview.glassai.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class WakeWordNavigationControllerTest {

    @Test
    fun `resumed wake event navigates once to Quick Vision`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(Screen.QuickVision.route, destinations::add)
        controller.activate()

        controller.onWakeWordDetected(isResumed = true, currentRoute = Screen.Home.route)

        assertEquals(listOf(Screen.QuickVision.route), destinations)
    }

    @Test
    fun `background wake event does not navigate`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(Screen.QuickVision.route, destinations::add)
        controller.activate()

        controller.onWakeWordDetected(isResumed = false, currentRoute = Screen.Home.route)

        assertEquals(emptyList<String>(), destinations)
    }

    @Test
    fun `wake event while already on Quick Vision does not stack destination`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(Screen.QuickVision.route, destinations::add)
        controller.activate()

        controller.onWakeWordDetected(isResumed = true, currentRoute = Screen.QuickVision.route)

        assertEquals(emptyList<String>(), destinations)
    }

    @Test
    fun `disposed handler no longer navigates`() {
        val destinations = mutableListOf<String>()
        val controller = WakeWordNavigationController(Screen.QuickVision.route, destinations::add)
        controller.activate()
        controller.dispose()

        controller.onWakeWordDetected(isResumed = true, currentRoute = Screen.Home.route)

        assertEquals(emptyList<String>(), destinations)
    }
}
