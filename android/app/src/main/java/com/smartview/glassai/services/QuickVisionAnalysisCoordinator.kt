package com.smartview.glassai.services

import com.smartview.glassai.alaya.AlayaAnalysisResult
import com.smartview.glassai.alaya.AlayaVisionOrchestrator
import com.smartview.glassai.alaya.VisionTier

fun interface QuickVisionAnalyzer<T> {
    suspend fun analyze(
        image: T,
        utterance: String,
        language: String,
        conversationId: String?,
    ): AlayaAnalysisResult
}

data class QuickVisionAnalysisOutput(
    val resultText: String,
    val spokenText: String,
    val modelLabel: String,
    val conversationId: String?,
    val usedFallback: Boolean,
)

class QuickVisionAnalysisCoordinator<T>(
    private val analyzer: QuickVisionAnalyzer<T>,
    private val providerModelLabel: () -> String,
) {
    private var conversationId: String? = null

    suspend fun analyze(image: T, utterance: String, language: String): QuickVisionAnalysisOutput {
        val result = analyzer.analyze(image, utterance, language, conversationId)
        if (result.tier == VisionTier.LEVEL_2 && result.conversationId != null) {
            conversationId = result.conversationId
        }
        val announcement = if (result.usedFallback) FALLBACK_ANNOUNCEMENT else ""
        return QuickVisionAnalysisOutput(
            resultText = result.text,
            spokenText = announcement + result.text,
            modelLabel = when (result.tier) {
                VisionTier.LEVEL_1 -> "Alaya Vision"
                VisionTier.LEVEL_2 -> "Alaya Agent"
                VisionTier.FALLBACK -> providerModelLabel()
            },
            conversationId = result.conversationId,
            usedFallback = result.usedFallback,
        )
    }

    private companion object {
        const val FALLBACK_ANNOUNCEMENT = "Alaya暂不可用，已使用快速识图。"
    }
}

class AlayaOrchestratorQuickVisionAnalyzer<T>(
    private val orchestrator: AlayaVisionOrchestrator<T>,
) : QuickVisionAnalyzer<T> {
    override suspend fun analyze(
        image: T,
        utterance: String,
        language: String,
        conversationId: String?,
    ): AlayaAnalysisResult = orchestrator.analyze(image, utterance, language, conversationId)
}
