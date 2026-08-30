package com.smartview.glassai.services.wakeword

/** Immutable sensitivity settings used by the Sherpa keyword spotter. */
data class SherpaWakeWordConfig(
    val keywordsScore: Float,
    val keywordsThreshold: Float,
    val maxActivePaths: Int,
) {
    companion object {
        val DEFAULT = SherpaWakeWordConfig(
            keywordsScore = 2.0f,
            keywordsThreshold = 0.15f,
            maxActivePaths = 8,
        )
    }
}
