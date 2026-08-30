package com.smartview.glassai.ui.screens

import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaConnectionError
import com.smartview.glassai.alaya.AlayaConnectionUiState
import com.smartview.glassai.ui.navigation.Screen
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaConnectionPresentationTest {

    @Test
    fun `connected subtitle contains device name but no credential material`() {
        val text = alayaConnectionSubtitle(AlayaConnectionUiState.Connected("RayBan Meta"))

        assertEquals("已连接 · RayBan Meta", text)
        assertFalse(text.contains("token"))
        assertFalse(text.contains("192.168."))
    }

    @Test
    fun `transport policy error maps to a localized public message resource`() {
        assertEquals(
            R.string.alaya_error_transport_policy,
            alayaConnectionErrorRes(AlayaConnectionError.TRANSPORT_POLICY),
        )
    }

    @Test
    fun `navigation registers connection route and settings callback`() {
        assertEquals("alaya_connection", Screen.AlayaConnection.route)

        val navigation = File("src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt").readText()
        val settings = File("src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt").readText()
        assertTrue(navigation.contains("composable(Screen.AlayaConnection.route)"))
        assertTrue(settings.contains("onNavigateToAlayaConnection"))
    }
}
