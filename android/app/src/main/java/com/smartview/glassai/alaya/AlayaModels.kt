package com.smartview.glassai.alaya

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

enum class AlayaVisionMode { AUTO, FAST, ALAYA_AGENT }

enum class VisionTier { LEVEL_1, LEVEL_2, FALLBACK }

data class RoutingContext(
    val mode: AlayaVisionMode,
    val paired: Boolean,
    val gatewayReady: Boolean,
)

data class GatewayRequestFrame(
    @SerializedName("type") val type: String = "req",
    @SerializedName("id") val id: Long,
    @SerializedName("method") val method: String,
    @SerializedName("params") val params: Any,
)

data class GatewayResponseFrame(
    @SerializedName("type") val type: String,
    @SerializedName("id") val id: Long?,
    @SerializedName("result") val result: JsonElement? = null,
    @SerializedName("error") val error: GatewayError? = null,
)

data class GatewayError(
    @SerializedName("code") val code: String? = null,
    @SerializedName("message") val message: String,
)

data class GatewayEventFrame(
    @SerializedName("type") val type: String,
    @SerializedName("event") val event: String? = null,
    @SerializedName("payload") val payload: JsonElement? = null,
)

data class VisionRequestParams(
    @SerializedName("text") val text: String,
    @SerializedName("image") val image: String,
    @SerializedName("format") val format: String = "jpeg",
    @SerializedName("mode") val mode: String = "general",
)

data class ChatSendParams(
    @SerializedName("text") val text: String,
    @SerializedName("channel") val channel: String = "glasses",
    @SerializedName("sessionId") val sessionId: String,
)

data class AlayaAnalysisResult(
    val text: String,
    val tier: VisionTier,
    val conversationId: String? = null,
    val usedFallback: Boolean = false,
    val fallbackReason: String? = null,
)
