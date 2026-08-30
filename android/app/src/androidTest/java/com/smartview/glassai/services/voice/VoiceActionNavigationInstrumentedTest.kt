package com.smartview.glassai.services.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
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
        scenario?.onActivity { it.finish() }
        scenario = null
    }

    @Test
    fun dispatcherCommandsNavigateToTheirUniqueRouteRoots() {
        val expectedRouteTag = mapOf(
            VoiceActionId.QUICK_VISION to VoiceActionRouteTestTags.QUICK_VISION,
            VoiceActionId.LIVE_AI to VoiceActionRouteTestTags.LIVE_AI,
            VoiceActionId.LEAN_EAT to VoiceActionRouteTestTags.LEAN_EAT,
            VoiceActionId.WORD_LEARN to VoiceActionRouteTestTags.WORD_LEARN,
            VoiceActionId.LIVE_STREAM to VoiceActionRouteTestTags.LIVE_STREAM,
        )

        launchReadyActivity()
        VoiceActionId.entries.forEach { action ->
            VoiceActionDispatcher.getInstance(context).dispatch(action, "instrumented-${action.name}")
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
        grantIfMissing(uiAutomation, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            grantIfMissing(uiAutomation, Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            grantIfMissing(uiAutomation, Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun grantIfMissing(
        uiAutomation: android.app.UiAutomation,
        permission: String,
    ) {
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            uiAutomation.grantRuntimePermission(context.packageName, permission)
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
        val acceptedIds = setOf(tag, "${context.packageName}:id/$tag")
        return containsViewId(root, acceptedIds)
    }

    private fun containsViewId(node: AccessibilityNodeInfo, acceptedIds: Set<String>): Boolean {
        if (node.viewIdResourceName in acceptedIds) return true
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (containsViewId(child, acceptedIds)) return true
        }
        return false
    }

    private companion object {
        const val UI_TIMEOUT_MS = 10_000L
        const val POLL_INTERVAL_MS = 100L
    }
}
