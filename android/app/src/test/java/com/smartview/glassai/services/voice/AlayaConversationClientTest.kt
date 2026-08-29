package com.smartview.glassai.services.voice

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.smartview.glassai.alaya.AlayaCredentials
import com.smartview.glassai.alaya.GatewayClosed
import com.smartview.glassai.alaya.GatewayAlayaVisionPort
import com.smartview.glassai.alaya.AlayaGatewayClient
import com.smartview.glassai.alaya.GatewayProtocolError
import com.smartview.glassai.alaya.GatewayRequestTimeout
import com.smartview.glassai.alaya.VisionRequestParams
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AlayaConversationClientTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private lateinit var gateway: AlayaGatewayClient

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        gateway = AlayaGatewayClient(http)
    }

    @After fun tearDown() = runBlocking {
        gateway.close()
        http.dispatcher.executorService.shutdownNow()
        http.connectionPool.evictAll()
        server.shutdown()
    }

    @Test fun `send subscribes before exact request and completes only its conversation`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    assertEquals(setOf("conversationId", "text"), frame["params"].asJsonObject.keySet())
                    assertEquals("s1", frame["params"].asJsonObject["conversationId"].asString)
                    assertEquals("你好", frame["params"].asJsonObject["text"].asString)
                    chatEvent(ws, "text_delta", "other", "不应出现")
                    chatEvent(ws, "text_delta", "s1", "你")
                    chatEvent(ws, "done", "other")
                    chatEvent(ws, "text_delta", "s1", "好")
                    chatEvent(ws, "done", "s1")
                    chatEvent(ws, "text_delta", "s1", "迟到内容")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway)

        val events = withTimeout(2_000) { client.send("s1", "你好").toList(mutableListOf()) }

        assertEquals(
            listOf(
                AlayaConversationEvent.Delta("你"),
                AlayaConversationEvent.Delta("好"),
                AlayaConversationEvent.Completed("你好"),
            ),
            events,
        )
    }

    @Test fun `user send timeout fails without retry`() = runBlocking {
        val sends = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> sends.incrementAndGet()
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)

        val events = withTimeout(2_000) { client.send("s-timeout", "重试").toList() }

        assertEquals(1, sends.get())
        assertTrue((events.single() as AlayaConversationEvent.Failed).cause is GatewayRequestTimeout)
    }

    @Test fun `accepted request without done fails without retry`() = runBlocking {
        val sends = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)

        val events = withTimeout(2_000) { client.send("s-no-done", "继续").toList() }

        assertEquals(1, sends.get())
        assertTrue((events.single() as AlayaConversationEvent.Failed).cause is GatewayRequestTimeout)
    }

    @Test fun `chat timeout does not interrupt concurrent vision request`() = runBlocking {
        val chatSends = AtomicInteger()
        val visionRequest = CompletableDeferred<Pair<WebSocket, Long>>()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "glasses.vision" -> visionRequest.complete(ws to frame["id"].asLong)
                "chat.send" -> chatSends.incrementAndGet()
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    chatSends.incrementAndGet()
                    chatEvent(ws, "text_delta", "s-vision", "重试响应")
                    chatEvent(ws, "done", "s-vision")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)
        val vision = async(start = CoroutineStart.UNDISPATCHED) {
            GatewayAlayaVisionPort(gateway).vision(VisionRequestParams("识图", "jpeg-base64"))
        }
        val (visionSocket, visionId) = withTimeout(2_000) { visionRequest.await() }

        val events = withTimeout(2_000) { client.send("s-vision", "并发").toList() }
        visionSocket.send(
            """{"type":"res","id":$visionId,"ok":true,"payload":{"reply":"视觉完成"}}""",
        )
        val visionResult = runCatching { withTimeout(2_000) { vision.await() } }

        assertEquals(1, chatSends.get())
        assertTrue(events.single() is AlayaConversationEvent.Failed)
        assertEquals("视觉完成", visionResult.getOrNull())
    }

    @Test fun `protocol rejection fails without retry`() = runBlocking {
        val sends = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":false,"error":{"message":"rejected"}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)

        val events = withTimeout(2_000) { client.send("s-rejected", "拒绝").toList() }

        assertEquals(1, sends.get())
        assertEquals(1, events.size)
        assertTrue((events.single() as AlayaConversationEvent.Failed).cause is GatewayProtocolError)
    }

    @Test fun `user send reconnects after disconnect and retries only once`() = runBlocking {
        val sends = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    ws.close(1011, "drop first send")
                }
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    chatEvent(ws, "text_delta", "s-disconnect", "重连成功")
                    chatEvent(ws, "done", "s-disconnect")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 500)

        val events = withTimeout(2_000) { client.send("s-disconnect", "继续").toList() }

        assertEquals(2, sends.get())
        assertEquals(
            listOf(
                AlayaConversationEvent.Delta("重连成功"),
                AlayaConversationEvent.Completed("重连成功"),
            ),
            events,
        )
    }

    @Test fun `second disconnect fails without a third send`() = runBlocking {
        val sends = AtomicInteger()
        repeat(2) {
            server.enqueue(webSocket { ws, frame ->
                when (frame["method"]?.asString) {
                    "connect" -> hello(ws, frame["id"].asLong)
                    "chat.send" -> {
                        sends.incrementAndGet()
                        ws.close(1011, "disconnect")
                    }
                }
            })
        }
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> sends.incrementAndGet()
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 500)

        val events = withTimeout(2_000) { client.send("s-two-disconnects", "继续").toList() }

        assertEquals(2, sends.get())
        assertTrue(events.single() is AlayaConversationEvent.Failed)
    }

    @Test fun `tracking uses isolated conversation and never enters user flow`() = runBlocking {
        var userRequestId: Long? = null
        val userRequestReceived = CompletableDeferred<Unit>()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> when (frame["params"].asJsonObject["conversationId"].asString) {
                    "s-user" -> {
                        userRequestId = frame["id"].asLong
                        userRequestReceived.complete(Unit)
                    }
                    "tracking-event-42" -> {
                        assertEquals("track this", frame["params"].asJsonObject["text"].asString)
                        chatEvent(ws, "text_delta", "tracking-event-42", "内部确认")
                        chatEvent(ws, "text_delta", "s-user", "用户答案")
                        chatEvent(ws, "done", "tracking-event-42")
                        chatEvent(ws, "done", "s-user")
                        ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                        ws.send("""{"type":"res","id":${checkNotNull(userRequestId)},"ok":true,"payload":{}}""")
                    }
                    else -> error("unexpected conversation")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 500)

        val userEvents = async(start = CoroutineStart.UNDISPATCHED) {
            client.send("s-user", "用户问题").toList()
        }
        withTimeout(2_000) { userRequestReceived.await() }
        client.sendTrackingPrompt("event-42", "track this")

        assertEquals(
            listOf(
                AlayaConversationEvent.Delta("用户答案"),
                AlayaConversationEvent.Completed("用户答案"),
            ),
            withTimeout(2_000) { userEvents.await() },
        )
    }

    @Test fun `tracking times out when request is accepted without done`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""",
                )
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)

        val error = withTimeout(2_000) {
            runCatching { client.sendTrackingPrompt("no-done", "track") }.exceptionOrNull()
        }

        assertTrue(error is GatewayRequestTimeout)
    }

    @Test fun `tracking times out when socket disconnects after ack`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                    ws.close(1011, "disconnect after ack")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 50)

        val error = withTimeout(2_000) {
            runCatching { client.sendTrackingPrompt("disconnect", "track") }.exceptionOrNull()
        }

        assertTrue(error is GatewayRequestTimeout)
    }

    @Test fun `partial delta followed by disconnect fails without retry`() = runBlocking {
        val sends = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    chatEvent(ws, "text_delta", "s-partial", "部分")
                    ws.close(1011, "disconnect after delta")
                }
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    chatEvent(ws, "text_delta", "s-partial", "不应重试")
                    chatEvent(ws, "done", "s-partial")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 500)

        val events = withTimeout(2_000) { client.send("s-partial", "继续").toList() }

        assertEquals(1, sends.get())
        assertEquals("部分", (events.first() as AlayaConversationEvent.Delta).text)
        assertTrue(events.last() is AlayaConversationEvent.Failed)
    }

    @Test fun `user conversation rejects tracking namespace`() {
        val client = AlayaConversationClient(gateway)

        assertThrows(IllegalArgumentException::class.java) {
            client.send("tracking-user", "不允许")
        }
    }

    @Test fun `explicit close during send does not reconnect`() = runBlocking {
        val sends = AtomicInteger()
        val requestReceived = CompletableDeferred<Unit>()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> {
                    sends.incrementAndGet()
                    requestReceived.complete(Unit)
                }
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong)
                "chat.send" -> sends.incrementAndGet()
            }
        })
        gateway.connect(credentials(), "local-1")
        val client = AlayaConversationClient(gateway, requestTimeoutMs = 500)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            client.send("s-close", "关闭").toList()
        }
        withTimeout(2_000) { requestReceived.await() }

        gateway.close()
        val events = withTimeout(2_000) { result.await() }
        val reconnectError = runCatching { gateway.reconnect() }.exceptionOrNull()

        assertEquals(1, sends.get())
        assertTrue((events.single() as AlayaConversationEvent.Failed).cause is GatewayClosed)
        assertTrue(reconnectError is GatewayClosed)
    }

    private fun credentials() = AlayaCredentials(
        "device-token", "instance", "phone", 1, server.url("/"),
    )

    private fun webSocket(onFrame: (WebSocket, JsonObject) -> Unit): MockResponse =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send("""{"type":"event","event":"connect.challenge","payload":{"nonce":"n1","protocolMin":3,"protocolMax":3},"seq":1}""")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                onFrame(ws, JsonParser.parseString(text).asJsonObject)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, null)
            }
        })

    private fun hello(ws: WebSocket, id: Long) {
        ws.send("""{"type":"res","id":$id,"ok":true,"payload":{"status":"hello-ok","protocolVersion":3,"serverVersion":"test","methods":["glasses.vision","chat.send"],"events":["chat"]}}""")
    }

    private fun chatEvent(ws: WebSocket, type: String, conversationId: String, text: String? = null) {
        val textJson = text?.let { ",\"text\":\"$it\"" }.orEmpty()
        ws.send("""{"type":"event","event":"chat","payload":{"type":"$type","conversationId":"$conversationId"$textJson}}""")
    }
}
