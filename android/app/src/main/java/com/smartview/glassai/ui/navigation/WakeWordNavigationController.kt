package com.smartview.glassai.ui.navigation

internal class WakeWordNavigationController(
    private val quickVisionRoute: String,
    private val navigate: (String) -> Unit,
) {
    private var active = false

    fun activate() {
        active = true
    }

    fun dispose() {
        active = false
    }

    fun onWakeWordDetected(isResumed: Boolean, currentRoute: String?) {
        if (!active || !isResumed || currentRoute == quickVisionRoute) return
        navigate(quickVisionRoute)
    }
}
