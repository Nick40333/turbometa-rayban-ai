package com.smartview.glassai.alaya

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString

data class AsrResult(val text: String)

class AlayaAsrError(message: String) : Exception(message)
class AlayaAsrNoFinal : Exception("Alaya ASR did not return a final result")

class AlayaStreamingAsrClient(
    private val httpClient: OkHttpClient,
    private val credentials: AlayaCredentials,
    private val gson: Gson = Gson(),
    private val finalTimeoutMs: Long = 8_000,
) {
    suspend fun transcribe(
        pcm: Flow<ByteArray>,
        sessionId: String,
        language: String = "zh",
    ): AsrResult {
        val opened = CompletableDeferred<Unit>()
        val result = CompletableDeferred<AsrResult>()
        val url = credentials.gatewayHttpBase.newBuilder()
            .encodedPath("/remote/ws/glasses-asr")
            .query(null)
            .addQueryParameter("device_token", credentials.deviceToken)
            .build()
        val socket = httpClient.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
                when (json.get("type")?.asString) {
                    "final" -> result.complete(AsrResult(json.get("text")?.asString.orEmpty()))
                    "error" -> result.completeExceptionally(
                        AlayaAsrError(json.get("message")?.asString ?: "Alaya ASR failed"),
                    )
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                val failure = AlayaAsrError(
                    if (response?.code == 401 || response?.code == 403) "Alaya ASR token rejected" else "Alaya ASR disconnected",
                )
                opened.completeExceptionally(failure)
                result.completeExceptionally(failure)
            }
        })

        return try {
            withTimeout(finalTimeoutMs) { opened.await() }
            val config = linkedMapOf(
                "language" to language,
                "sample_rate" to 16_000,
                "session_id" to sessionId,
            )
            check(socket.send(gson.toJson(config))) { "Unable to send Alaya ASR configuration" }
            pcm.collect { bytes ->
                check(socket.send(bytes.toByteString())) { "Unable to send Alaya ASR audio" }
            }
            check(socket.send("{\"action\":\"stop\"}")) { "Unable to stop Alaya ASR" }
            try {
                withTimeout(finalTimeoutMs) { result.await() }
            } catch (_: TimeoutCancellationException) {
                throw AlayaAsrNoFinal()
            }
        } finally {
            socket.cancel()
        }
    }
}
