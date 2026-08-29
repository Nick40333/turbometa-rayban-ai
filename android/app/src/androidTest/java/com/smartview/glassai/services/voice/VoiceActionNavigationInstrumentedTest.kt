package com.smartview.glassai.services.voice

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smartview.glassai.MainActivity
import com.smartview.glassai.R
import org.junit.After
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
    fun applicationScopedSafeActionBroadcastsNavigateToTheirSemanticDestinations() {
        scenario = ActivityScenario.launch(MainActivity::class.java)

        val expectedSemanticText = mapOf(
            VoiceActionId.QUICK_VISION to context.getString(R.string.feature_quickvision_title),
            VoiceActionId.LIVE_AI to context.getString(R.string.live_ai),
            VoiceActionId.LEAN_EAT to context.getString(R.string.lean_eat),
            VoiceActionId.WORD_LEARN to context.getString(R.string.word_learn_coming_soon),
            VoiceActionId.LIVE_STREAM to "Live Streaming Tips",
        )

        VoiceActionId.entries.forEach { action ->
            context.sendBroadcast(
                Intent(ACTION_EXECUTE_VOICE_ACTION)
                    .setPackage(context.packageName)
                    .putExtra(EXTRA_VOICE_ACTION_ID, action.name),
            )
            assertTrue(
                "${action.name} did not expose its expected semantic text",
                waitForText(expectedSemanticText.getValue(action)),
            )
        }

        assertTrue(
            "LIVE_STREAM must not resolve to the RTMP stream screen",
            !hasText(context.getString(R.string.feature_rtmp_title)),
        )
    }

    private fun waitForText(text: String): Boolean {
        val deadlineMs = System.currentTimeMillis() + UI_TIMEOUT_MS
        while (System.currentTimeMillis() < deadlineMs) {
            if (hasText(text)) return true
            Thread.sleep(POLL_INTERVAL_MS)
        }
        return false
    }

    private fun hasText(text: String): Boolean =
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
            .uiAutomation
            .rootInActiveWindow
            ?.findAccessibilityNodeInfosByText(text)
            ?.isNotEmpty() == true

    private companion object {
        const val UI_TIMEOUT_MS = 10_000L
        const val POLL_INTERVAL_MS = 100L
    }
}
