package com.smartview.glassai.ui.navigation

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag

internal object VoiceActionRouteTestTags {
    const val HOME = "voice_action_route_home"
    const val RECEIVER_READY = "voice_action_receiver_ready"
    const val QUICK_VISION = "voice_action_route_quick_vision"
    const val LIVE_AI = "voice_action_route_live_ai"
    const val LEAN_EAT = "voice_action_route_lean_eat"
    const val WORD_LEARN = "voice_action_route_word_learn"
    const val LIVE_STREAM = "voice_action_route_live_stream"
    const val RTMP_STREAM = "voice_action_route_rtmp_stream"
}

/** Exposes navigation roots as resource IDs for black-box instrumentation tests. */
internal fun Modifier.voiceActionRouteTestTag(tag: String): Modifier =
    semantics { testTagsAsResourceId = true }.testTag(tag)
