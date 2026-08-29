package com.smartview.glassai.alaya

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withTimeout

fun interface ImageEncoder<T> {
    fun encode(image: T): String
}

interface FallbackVisionPort<T> {
    suspend fun analyze(image: T, language: String): String
}

data class AgentReply(val text: String, val conversationId: String?)

interface AlayaVisionPort {
    val ready: Boolean
    suspend fun vision(params: VisionRequestParams): String
    suspend fun chat(params: ChatSendParams): AgentReply
}

class AlayaVisionUnavailable(cause: Throwable? = null) :
    Exception("Alaya 不可用，且备用识图已关闭", cause)

class AlayaVisionOrchestrator<T>(
    private val router: VisionTierRouter,
    private val store: AlayaConnectionStore,
    private val alaya: AlayaVisionPort,
    private val fallback: FallbackVisionPort<T>,
    private val imageEncoder: ImageEncoder<T>,
    private val visionTimeoutMs: Long = 15_000,
) {
    suspend fun analyze(
        image: T,
        utterance: String,
        language: String,
        conversationId: String?,
    ): AlayaAnalysisResult {
        val tier = router.route(
            utterance,
            RoutingContext(store.mode(), store.credentials() != null, alaya.ready),
        )
        if (tier == VisionTier.FALLBACK) return fallbackOrThrow(image, language, "Alaya Gateway 未连接")

        val description = try {
            withTimeout(visionTimeoutMs) {
                alaya.vision(
                    VisionRequestParams(
                        text = utterance,
                        image = rawBase64(imageEncoder.encode(image)),
                    ),
                )
            }
        } catch (error: Exception) {
            return fallbackOrThrow(image, language, error.message ?: "Alaya 识图失败", error)
        }

        if (tier == VisionTier.LEVEL_1) {
            return AlayaAnalysisResult(description, VisionTier.LEVEL_1)
        }

        return try {
            val reply = alaya.chat(
                ChatSendParams(
                    text = buildAgentPrompt(utterance, description),
                    sessionId = conversationId.orEmpty(),
                ),
            )
            AlayaAnalysisResult(reply.text, VisionTier.LEVEL_2, reply.conversationId)
        } catch (_: Exception) {
            AlayaAnalysisResult(
                text = description,
                tier = VisionTier.LEVEL_1,
                conversationId = conversationId,
                fallbackReason = "Alaya Agent 处理失败，已返回直接识图结果",
            )
        }
    }

    private suspend fun fallbackOrThrow(
        image: T,
        language: String,
        reason: String,
        cause: Throwable? = null,
    ): AlayaAnalysisResult {
        if (!store.fallbackEnabled()) throw AlayaVisionUnavailable(cause)
        return AlayaAnalysisResult(
            text = fallback.analyze(image, language),
            tier = VisionTier.FALLBACK,
            usedFallback = true,
            fallbackReason = reason,
        )
    }

    private fun rawBase64(encoded: String): String =
        if (encoded.startsWith("data:image/")) encoded.substringAfter(',') else encoded

    private fun buildAgentPrompt(question: String, description: String) =
        "用户问题：$question\n视觉上下文：$description\n请基于视觉上下文处理用户请求，不要声称看到了上下文之外的内容。"
}

class GatewayAlayaVisionPort(
    private val client: AlayaGatewayClient,
    private val firstEventTimeoutMs: Long = 20_000,
    private val overallTimeoutMs: Long = 60_000,
) : AlayaVisionPort {
    override val ready: Boolean get() = client.state.value == AlayaConnectionState.READY

    override suspend fun vision(params: VisionRequestParams): String {
        val payload = client.request("glasses.vision", params, 15_000).asJsonObject
        return payload.get("reply")?.asString
            ?: payload.get("text")?.asString
            ?: payload.get("description")?.asString
            ?: throw GatewayProtocolError("Alaya vision response has no text")
    }

    override suspend fun chat(params: ChatSendParams): AgentReply = withTimeout(overallTimeoutMs) {
        coroutineScope {
            var responseConversationId: String? = null
            val text = StringBuilder()
            val events = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(firstEventTimeoutMs) {
                    client.chatEvents(params.sessionId.ifBlank { null }).takeWhile { event ->
                        responseConversationId = event.conversationId ?: responseConversationId
                        when (event) {
                            is AlayaChatEvent.TextDelta -> { text.append(event.text); true }
                            is AlayaChatEvent.Done -> false
                            is AlayaChatEvent.Error -> throw GatewayProtocolError(event.message)
                        }
                    }.collect {}
                }
            }
            client.request("chat.send", params, overallTimeoutMs)
            events.await()
            AgentReply(text.toString(), responseConversationId)
        }
    }
}
