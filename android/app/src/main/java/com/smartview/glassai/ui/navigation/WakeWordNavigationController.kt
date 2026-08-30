package com.smartview.glassai.ui.navigation

import com.smartview.glassai.services.voice.VoiceActionId
import com.smartview.glassai.services.voice.VoiceActionDispatcher

internal fun routeFor(action: VoiceActionId): String = when (action) {
    VoiceActionId.QUICK_VISION -> Screen.QuickVision.route
    VoiceActionId.LIVE_AI -> Screen.LiveAI.route
    VoiceActionId.LEAN_EAT -> Screen.LeanEat.route
    VoiceActionId.WORD_LEARN -> Screen.WordLearn.route
    VoiceActionId.LIVE_STREAM -> Screen.LiveStream.route
}

internal class WakeWordNavigationController(
    private val dispatcher: VoiceActionDispatcher,
    private val navigate: (String) -> Unit,
) {
    private var active = false
    private var resumed = false
    private var deliveryInProgress = false

    fun activate() {
        active = true
        drainPendingAction()
    }

    fun dispose() {
        active = false
        resumed = false
    }

    fun onResume() {
        resumed = true
        drainPendingAction()
    }

    fun onPause() {
        resumed = false
    }

    fun onPendingAction() {
        drainPendingAction()
    }

    private fun drainPendingAction() {
        if (!active || !resumed || deliveryInProgress) return
        val pending = dispatcher.pendingActionForDelivery() ?: return
        deliveryInProgress = true
        try {
            navigate(routeFor(pending.action))
            dispatcher.acknowledgeDelivery(pending)
        } finally {
            deliveryInProgress = false
        }
    }
}
