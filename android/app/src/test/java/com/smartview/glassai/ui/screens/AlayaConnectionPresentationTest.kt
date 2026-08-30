package com.smartview.glassai.ui.screens

import com.smartview.glassai.R
import com.smartview.glassai.alaya.AlayaConnectionError
import com.smartview.glassai.alaya.AlayaConnectionUiState
import com.smartview.glassai.ui.navigation.navigateToAlayaConnection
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
    fun `settings connection row click invokes its callback`() {
        var clicks = 0

        settingsAlayaConnectionOnClick { clicks += 1 }.invoke()

        assertEquals(1, clicks)
    }

    @Test
    fun `navigation callback navigates to the connection route`() {
        var route: String? = null

        navigateToAlayaConnection { route = it }

        assertEquals("alaya_connection", route)
    }

    @Test
    fun `manual submit clears input and sends one unchanged event`() {
        val submissions = mutableListOf<String>()
        lateinit var coordinator: AlayaConnectionSubmitCoordinator
        var inputAtSubmission: String? = null
        coordinator = AlayaConnectionSubmitCoordinator {
            inputAtSubmission = coordinator.input
            submissions += it
        }
        coordinator.input = "manual pairing input"

        coordinator.submitManual()

        assertEquals("", coordinator.input)
        assertEquals("", inputAtSubmission)
        assertEquals(listOf("manual pairing input"), submissions)
    }

    @Test
    fun `successful scan clears input and uses the same submit event`() {
        val submissions = mutableListOf<String>()
        lateinit var coordinator: AlayaConnectionSubmitCoordinator
        var inputAtSubmission: String? = null
        coordinator = AlayaConnectionSubmitCoordinator {
            inputAtSubmission = coordinator.input
            submissions += it
        }
        coordinator.input = "previous input"

        coordinator.submitScan("scanned pairing input")

        assertEquals("", coordinator.input)
        assertEquals("", inputAtSubmission)
        assertEquals(listOf("scanned pairing input"), submissions)
    }

    @Test
    fun `cancelled scan performs no submission`() {
        val submissions = mutableListOf<String>()
        val coordinator = AlayaConnectionSubmitCoordinator { submissions += it }
        coordinator.input = "manual input"

        coordinator.submitScan(null)

        assertEquals("manual input", coordinator.input)
        assertTrue(submissions.isEmpty())
    }

    @Test
    fun `scanner and screen source retain secure accessible contracts`() {
        val screen = File("src/main/java/com/smartview/glassai/ui/screens/AlayaConnectionScreen.kt").readText()
        val manifest = File("src/main/AndroidManifest.xml").readText()

        assertTrue(screen.contains("setDesiredBarcodeFormats(BarcodeFormat.QR_CODE.name)"))
        assertTrue(screen.contains("setBeepEnabled(false)"))
        assertTrue(screen.contains("setBarcodeImageEnabled(false)"))
        assertTrue(screen.contains("setCaptureActivity(AlayaQrScannerActivity::class.java)"))
        assertTrue(screen.contains("verticalScroll(rememberScrollState())"))
        assertTrue(screen.contains("imePadding()"))
        assertTrue(screen.contains("maxLines = 4"))
        assertTrue(screen.contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue(
            Regex(
                """<activity\s+android:name="\.ui\.scanner\.AlayaQrScannerActivity"\s+android:exported="false"\s+android:screenOrientation="portrait"""",
            ).containsMatchIn(manifest),
        )
    }

    @Test
    fun `production settings navigation and submit call sites remain wired`() {
        val settings = File("src/main/java/com/smartview/glassai/ui/screens/SettingsScreen.kt").readText()
        val navigation = File("src/main/java/com/smartview/glassai/ui/navigation/Navigation.kt").readText()
        val screen = File("src/main/java/com/smartview/glassai/ui/screens/AlayaConnectionScreen.kt").readText()

        assertTrue(
            settings.contains(
                """onClick = settingsAlayaConnectionOnClick(onNavigateToAlayaConnection)""",
            ),
        )
        assertTrue(
            navigation.contains(
                """onNavigateToAlayaConnection = {
                        navigateToAlayaConnection(navController::navigate)""",
            ),
        )
        assertTrue(navigation.contains("composable(Screen.AlayaConnection.route)"))
        assertTrue(screen.contains("submitCoordinator.submitManual()"))
        assertTrue(screen.contains("submitCoordinator.submitScan(result.contents)"))
        assertTrue(screen.contains("scannedInput ?: return"))
    }
}
