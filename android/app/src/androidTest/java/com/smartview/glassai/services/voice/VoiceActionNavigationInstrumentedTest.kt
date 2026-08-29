package com.smartview.glassai.services.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smartview.glassai.MainActivity
import com.smartview.glassai.ui.navigation.VoiceActionRouteTestTags
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VoiceActionNavigationInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var scenario: ActivityScenario<MainActivity>? = null

    @After
    fun closeActivity() {
        scenario?.close()
    }

    @Test
    fun applicationScopedSafeActionBroadcastsNavigateToTheirUniqueRouteRoots() {
        val expectedRouteTag = mapOf(
            VoiceActionId.QUICK_VISION to VoiceActionRouteTestTags.QUICK_VISION,
            VoiceActionId.LIVE_AI to VoiceActionRouteTestTags.LIVE_AI,
            VoiceActionId.LEAN_EAT to VoiceActionRouteTestTags.LEAN_EAT,
            VoiceActionId.WORD_LEARN to VoiceActionRouteTestTags.WORD_LEARN,
            VoiceActionId.LIVE_STREAM to VoiceActionRouteTestTags.LIVE_STREAM,
        )

        VoiceActionId.entries.forEach { action ->
            launchReadyActivity()
            try {
                context.sendBroadcast(
                    Intent(ACTION_EXECUTE_VOICE_ACTION)
                        .setPackage(context.packageName)
                        .putExtra(EXTRA_VOICE_ACTION_ID, action.name),
                )
                assertTrue(
                    "${action.name} did not expose its unique route root",
                    waitForTag(expectedRouteTag.getValue(action)),
                )
                if (action == VoiceActionId.LIVE_STREAM) {
                    assertFalse(
                        "LIVE_STREAM must not resolve to the RTMP stream screen",
                        hasTag(VoiceActionRouteTestTags.RTMP_STREAM),
                    )
                }
            } finally {
                closeActivity()
            }
        }
    }

    private fun launchReadyActivity() {
        grantRequiredPermissions()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        assertTrue("Home route did not become visible", waitForTag(VoiceActionRouteTestTags.HOME))
        assertTrue(
            "Voice action receiver did not register before broadcast",
            waitForTag(VoiceActionRouteTestTags.RECEIVER_READY),
        )
    }

    private fun grantRequiredPermissions() {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun waitForTag(tag: String): Boolean {
        val deadlineMs = System.currentTimeMillis() + UI_TIMEOUT_MS
        while (System.currentTimeMillis() < deadlineMs) {
            if (hasTag(tag)) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun hasTag(tag: String): Boolean {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        return listOf(tag, "${context.packageName}:id/$tag").any { resourceId ->
            root.findAccessibilityNodeInfosByViewId(resourceId).isNotEmpty()
        }
    }

    private companion object {
        const val UI_TIMEOUT_MS = 10_000L
        const val POLL_INTERVAL_MS = 100L
    }
}
