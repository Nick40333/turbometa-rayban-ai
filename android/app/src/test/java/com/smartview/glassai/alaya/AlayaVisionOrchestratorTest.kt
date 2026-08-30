package com.smartview.glassai.alaya

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaVisionOrchestratorTest {
    @Test fun `level one sends raw jpeg and returns direct description`() = runBlocking {
        val gateway = FakeVisionPort(visionText = "桌上有一个杯子")
        val fixture = fixture(gateway = gateway)

        val result = fixture.orchestrator.analyze(Any(), "看看这是什么", "zh-CN", null)

        assertEquals(VisionTier.LEVEL_1, result.tier)
        assertEquals("桌上有一个杯子", result.text)
        assertFalse(result.usedFallback)
        assertEquals(VisionRequestParams(text = "看看这是什么", image = "RAW_BASE64"), gateway.visionParams)
    }

    @Test fun `level two grounds agent text and returns streamed answer`() = runBlocking {
        val gateway = FakeVisionPort("桌上有一个白色药盒", AgentReply("好的，我记住了", "conv-7"))
        val fixture = fixture(gateway = gateway)

        val result = fixture.orchestrator.analyze(Any(), "记住这是我的药盒", "zh-CN", null)

        assertEquals("好的，我记住了", result.text)
        assertEquals(VisionTier.LEVEL_2, result.tier)
        assertEquals("conv-7", result.conversationId)
        assertTrue(gateway.chatParams!!.text.contains("用户问题：记住这是我的药盒"))
        assertTrue(gateway.chatParams!!.text.contains("视觉上下文：桌上有一个白色药盒"))
        assertFalse(gateway.chatParams!!.text.contains("data:image"))
    }

    @Test fun `gateway unavailable falls back exactly once`() = runBlocking {
        val fixture = fixture(gateway = FakeVisionPort(ready = false))
        val result = fixture.orchestrator.analyze(Any(), "看看", "zh-CN", null)
        assertTrue(result.usedFallback)
        assertEquals(VisionTier.FALLBACK, result.tier)
        assertEquals(1, fixture.fallback.calls)
    }

    @Test fun `level one timeout falls back when enabled`() = runBlocking {
        val fixture = fixture(gateway = FakeVisionPort(visionDelayMs = 100), visionTimeoutMs = 5)
        val result = fixture.orchestrator.analyze(Any(), "看看", "zh-CN", null)
        assertTrue(result.usedFallback)
        assertEquals(1, fixture.fallback.calls)
    }

    @Test fun `agent failure returns level one description without provider fallback`() = runBlocking {
        val fixture = fixture(gateway = FakeVisionPort("视觉描述", chatFailure = true))
        val result = fixture.orchestrator.analyze(Any(), "记住这个", "zh-CN", null)
        assertEquals("视觉描述", result.text)
        assertEquals(VisionTier.LEVEL_1, result.tier)
        assertEquals(0, fixture.fallback.calls)
    }

    @Test fun `fallback disabled returns typed failure`() = runBlocking {
        val fixture = fixture(gateway = FakeVisionPort(ready = false), fallbackEnabled = false)
        val error = runCatching { fixture.orchestrator.analyze(Any(), "看看", "zh-CN", null) }.exceptionOrNull()
        assertTrue(error is AlayaVisionUnavailable)
    }

    @Test fun `subsequent agent request forwards conversation id`() = runBlocking {
        val gateway = FakeVisionPort("视觉描述", AgentReply("继续", "conv-8"))
        val fixture = fixture(gateway = gateway)
        fixture.orchestrator.analyze(Any(), "继续分析", "zh-CN", "conv-7")
        assertEquals("conv-7", gateway.chatParams!!.sessionId)
    }

    private fun fixture(
        gateway: FakeVisionPort,
        fallbackEnabled: Boolean = true,
        visionTimeoutMs: Long = 15_000,
    ): Fixture {
        val store = InMemoryAlayaConnectionStore().apply {
            save(AlayaCredentials("token", "instance", "phone", 1, "https://alaya.test".toHttpUrl()))
            setFallbackEnabled(fallbackEnabled)
        }
        val fallback = FakeFallback()
        return Fixture(
            AlayaVisionOrchestrator(VisionTierRouter(), store, gateway, fallback, ImageEncoder<Any> { "data:image/jpeg;base64,RAW_BASE64" }, visionTimeoutMs),
            fallback,
        )
    }

    private data class Fixture(val orchestrator: AlayaVisionOrchestrator<Any>, val fallback: FakeFallback)

    private class FakeFallback : FallbackVisionPort<Any> {
        var calls = 0
        override suspend fun analyze(image: Any, language: String): String { calls++; return "备用识图" }
    }

    private class FakeVisionPort(
        private val visionText: String = "视觉描述",
        private val reply: AgentReply = AgentReply("智能回答", "conv-1"),
        override val ready: Boolean = true,
        private val visionDelayMs: Long = 0,
        private val chatFailure: Boolean = false,
    ) : AlayaVisionPort {
        var visionParams: VisionRequestParams? = null
        var chatParams: ChatSendParams? = null
        override suspend fun vision(params: VisionRequestParams): String {
            visionParams = params
            if (visionDelayMs > 0) delay(visionDelayMs)
            return visionText
        }
        override suspend fun chat(params: ChatSendParams): AgentReply {
            chatParams = params
            if (chatFailure) error("agent failed")
            return reply
        }
    }
}
