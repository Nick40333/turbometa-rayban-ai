package com.smartview.glassai.managers

import org.junit.Assert.assertEquals
import org.junit.Test

class VisionModelConfigTest {

    @Test
    fun `missing model uses provider default`() {
        assertEquals("qwen3-vl-flash", VisionModelConfig.resolve(null, APIProvider.ALIBABA))
        assertEquals(
            "google/gemini-2.0-flash-001",
            VisionModelConfig.resolve(null, APIProvider.OPENROUTER)
        )
    }

    @Test
    fun `retired Alibaba flash model migrates to current flash model`() {
        assertEquals(
            "qwen3-vl-flash",
            VisionModelConfig.resolve("qwen-vl-flash", APIProvider.ALIBABA)
        )
    }

    @Test
    fun `custom model is trimmed and preserved`() {
        assertEquals(
            "qwen3.5-flash",
            VisionModelConfig.resolve("  qwen3.5-flash  ", APIProvider.ALIBABA)
        )
    }

    @Test
    fun `model not found error includes actionable Chinese guidance`() {
        val message = VisionModelConfig.userFacingError(
            404,
            """{"error":{"code":"model_not_found","message":"The model does not exist"}}"""
        )

        assertEquals(
            "当前视觉模型不可用或无权访问，请在“设置 → 视觉模型”中选择与当前区域匹配的模型。",
            message
        )
    }

    @Test
    fun `generic API error retains status without leaking response body`() {
        assertEquals(
            "视觉分析请求失败（HTTP 500），请稍后重试。",
            VisionModelConfig.userFacingError(500, "internal details")
        )
    }
}
