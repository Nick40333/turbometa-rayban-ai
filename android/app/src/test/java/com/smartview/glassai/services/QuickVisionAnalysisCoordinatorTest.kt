package com.smartview.glassai.services

import com.smartview.glassai.alaya.AlayaAnalysisResult
import com.smartview.glassai.alaya.VisionTier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickVisionAnalysisCoordinatorTest {
    @Test fun `normal Alaya result speaks only final answer`() = runBlocking {
        val coordinator = QuickVisionAnalysisCoordinator(FakeAnalyzer(result(VisionTier.LEVEL_1, "桌上有一个杯子"))) { "qwen-vl" }
        val output = coordinator.analyze(Any(), "看看", "zh-CN")
        assertEquals("桌上有一个杯子", output.spokenText)
        assertEquals("Alaya Vision", output.modelLabel)
        assertFalse(output.usedFallback)
    }

    @Test fun `fallback announces degradation before provider answer`() = runBlocking {
        val fallback = result(VisionTier.FALLBACK, "桌上有一个杯子", usedFallback = true)
        val coordinator = QuickVisionAnalysisCoordinator(FakeAnalyzer(fallback)) { "qwen-vl-max" }
        val output = coordinator.analyze(Any(), "看看", "zh-CN")
        assertEquals("Alaya暂不可用，已使用快速识图。桌上有一个杯子", output.spokenText)
        assertEquals("qwen-vl-max", output.modelLabel)
        assertTrue(output.usedFallback)
    }

    @Test fun `level two conversation id is retained for next invocation`() = runBlocking {
        val analyzer = FakeAnalyzer(
            result(VisionTier.LEVEL_2, "第一次", conversationId = "conv-7"),
            result(VisionTier.LEVEL_2, "第二次", conversationId = "conv-8"),
        )
        val coordinator = QuickVisionAnalysisCoordinator(analyzer) { "provider" }
        coordinator.analyze(Any(), "记住这个", "zh-CN")
        val second = coordinator.analyze(Any(), "继续分析", "zh-CN")
        assertEquals(listOf(null, "conv-7"), analyzer.conversationIds)
        assertEquals("conv-8", second.conversationId)
        assertEquals("Alaya Agent", second.modelLabel)
    }

    private fun result(
        tier: VisionTier,
        text: String,
        conversationId: String? = null,
        usedFallback: Boolean = false,
    ) = AlayaAnalysisResult(text, tier, conversationId, usedFallback)

    private class FakeAnalyzer(vararg results: AlayaAnalysisResult) : QuickVisionAnalyzer<Any> {
        private val queue = ArrayDeque(results.toList())
        val conversationIds = mutableListOf<String?>()
        override suspend fun analyze(image: Any, utterance: String, language: String, conversationId: String?): AlayaAnalysisResult {
            conversationIds += conversationId
            return queue.removeFirst()
        }
    }
}
