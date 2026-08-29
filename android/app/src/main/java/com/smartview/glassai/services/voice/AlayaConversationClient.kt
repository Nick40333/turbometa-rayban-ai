package com.smartview.glassai.services.voice

import com.smartview.glassai.alaya.AlayaChatEvent
import com.smartview.glassai.alaya.AlayaGatewayClient
import com.smartview.glassai.alaya.GatewayDisconnected
import com.smartview.glassai.alaya.GatewayProtocolError
import com.smartview.glassai.alaya.GatewayRequestTimeout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

sealed interface AlayaConversationEvent {
    data class Delta(val text: String) : AlayaConversationEvent
    data class Completed(val fullText: String) : AlayaConversationEvent
    data class Failed(val cause: Throwable) : AlayaConversationEvent
}

interface AlayaConversation {
    fun send(conversationId: String, text: String): Flow<AlayaConversationEvent>
    suspend fun sendTrackingPrompt(eventId: String, prompt: String)
}

class AlayaConversationClient(
    private val gateway: AlayaGatewayClient,
    private val requestTimeoutMs: Long = 60_000,
) : AlayaConversation {
    override fun send(conversationId: String, text: String): Flow<AlayaConversationEvent> {
        require(!conversationId.startsWith(TRACKING_PREFIX)) {
            "User conversationId must not use the reserved tracking- prefix"
        }
        return channelFlow {
            var attempt = 0
            var emittedDelta = false
            while (true) {
                try {
                    val response = try {
                        withTimeout(requestTimeoutMs) {
                            coroutineScope {
                                val responseText = StringBuilder()
                                val events = async(start = CoroutineStart.UNDISPATCHED) {
                                    gateway.chatEvents(conversationId).takeWhile { event ->
                                        when (event) {
                                            is AlayaChatEvent.TextDelta -> {
                                                responseText.append(event.text)
                                                emittedDelta = true
                                                send(AlayaConversationEvent.Delta(event.text))
                                                true
                                            }
                                            is AlayaChatEvent.Done -> false
                                            is AlayaChatEvent.Error -> throw GatewayProtocolError(event.message)
                                        }
                                    }.collect()
                                }
                                gateway.request(
                                    method = "chat.send",
                                    params = mapOf("conversationId" to conversationId, "text" to text),
                                    timeoutMs = requestTimeoutMs,
                                )
                                events.await()
                                responseText.toString()
                            }
                        }
                    } catch (_: TimeoutCancellationException) {
                        throw GatewayRequestTimeout("chat.send")
                    }
                    send(AlayaConversationEvent.Completed(response))
                    break
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    if (
                        !emittedDelta &&
                        (error is GatewayRequestTimeout || error is GatewayDisconnected) &&
                        attempt == 0
                    ) {
                        attempt++
                        try {
                            gateway.reconnect()
                        } catch (reconnectError: Throwable) {
                            if (reconnectError is CancellationException) throw reconnectError
                            send(AlayaConversationEvent.Failed(reconnectError))
                            break
                        }
                        continue
                    }
                    send(AlayaConversationEvent.Failed(error))
                    break
                }
            }
        }
    }

    override suspend fun sendTrackingPrompt(eventId: String, prompt: String) {
        val conversationId = "$TRACKING_PREFIX$eventId"
        try {
            withTimeout(requestTimeoutMs) {
                coroutineScope {
                    val events = async(start = CoroutineStart.UNDISPATCHED) {
                        gateway.chatEvents(conversationId).takeWhile { event ->
                            when (event) {
                                is AlayaChatEvent.TextDelta -> true
                                is AlayaChatEvent.Done -> false
                                is AlayaChatEvent.Error -> throw GatewayProtocolError(event.message)
                            }
                        }.collect()
                    }
                    gateway.request(
                        method = "chat.send",
                        params = mapOf("conversationId" to conversationId, "text" to prompt),
                        timeoutMs = requestTimeoutMs,
                    )
                    events.await()
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw GatewayRequestTimeout("chat.send")
        }
    }

    private companion object {
        const val TRACKING_PREFIX = "tracking-"
    }
}
