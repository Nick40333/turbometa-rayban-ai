package com.smartview.glassai.services.tts

data class TtsEngineCandidate(
    val packageName: String,
    val enabled: Boolean,
)

object TtsEngineSelector {
    fun orderedCandidates(
        configuredDefaultEngine: String?,
        installedEngines: List<TtsEngineCandidate>,
    ): List<TtsEngineCandidate> {
        val enabledEngines = installedEngines
            .filter(TtsEngineCandidate::enabled)
            .sortedBy(TtsEngineCandidate::packageName)
        val configured = configuredDefaultEngine
            ?.takeIf(String::isNotBlank)
            ?.let { packageName -> enabledEngines.firstOrNull { it.packageName == packageName } }

        return listOfNotNull(configured) + enabledEngines.filterNot { it == configured }
    }
}
