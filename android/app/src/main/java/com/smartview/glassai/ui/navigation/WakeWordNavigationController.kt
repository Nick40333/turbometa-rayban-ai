package com.smartview.glassai.ui.navigation

import com.smartview.glassai.services.voice.VoiceActionId

internal fun routeFor(action: VoiceActionId): String = when (action) {
    VoiceActionId.QUICK_VISION -> Screen.QuickVision.route
    VoiceActionId.LIVE_AI -> Screen.LiveAI.route
    VoiceActionId.LEAN_EAT -> Screen.LeanEat.route
    VoiceActionId.WORD_LEARN -> Screen.WordLearn.route
    VoiceActionId.LIVE_STREAM -> Screen.LiveStream.route
}

internal class WakeWordNavigationController(
    private val navigate: (String) -> Unit,
) {
    private var active = false

    fun activate() {
        active = true
    }

    fun dispose() {
        active = false
    }

    fun onVoiceAction(action: VoiceActionId) {
        if (!active) return
        navigate(routeFor(action))
    }
}
