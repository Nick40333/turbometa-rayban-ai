package com.smartview.glassai.alaya

import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AlayaGatewayClientTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient
    private lateinit var client: AlayaGatewayClient

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        client = AlayaGatewayClient(http)
    }

    @After fun tearDown() = runBlocking {
        client.close()
        http.dispatcher.executorService.shutdownNow()
        http.connectionPool.evictAll()
        server.shutdown()
    }

    @Test fun `challenge handshake becomes ready only after required capabilities`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                assertEquals("device-token", frame["params"].asJsonObject["auth"].asJsonObject["token"].asString)
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })

        val hello = client.connect(credentials(), "local-1")

        assertEquals(AlayaConnectionState.READY, client.state.value)
        assertEquals(3, hello.protocolVersion)
        assertTrue(hello.methods.containsAll(listOf("glasses.vision", "chat.send")))
    }

    @Test fun `missing capability cancels socket before blocked FAILED publication`() = runBlocking {
        val failedCollectorEntered = CountDownLatch(1)
        val releaseFailedCollector = CountDownLatch(1)
        val failedSocketTerminated = CountDownLatch(1)
        val failedSocketTerminations = AtomicInteger()
        server.enqueue(webSocket(onTerminated = {
            failedSocketTerminations.incrementAndGet()
            failedSocketTerminated.countDown()
        }) { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision"))
            }
        })
        val collector = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED,
        ) {
            client.state.collect { state ->
                if (state == AlayaConnectionState.FAILED) {
                    failedCollectorEntered.countDown()
                    releaseFailedCollector.await(5, TimeUnit.SECONDS)
                }
            }
        }
        val connection = async(Dispatchers.IO) {
            runCatching { client.connect(credentials(), "local-1") }.exceptionOrNull()
        }

        try {
            assertTrue(failedCollectorEntered.await(2, TimeUnit.SECONDS))
            assertTrue(failedSocketTerminated.await(2, TimeUnit.SECONDS))
            assertFalse(connection.isCompleted)
        } finally {
            releaseFailedCollector.countDown()
            collector.cancel()
        }

        val error = withTimeout(2_000) { connection.await() }
        assertTrue(error is MissingCapability)
        assertEquals(AlayaConnectionState.FAILED, client.state.value)
        assertEquals(1, failedSocketTerminations.get())
    }

    @Test fun `rejected hello releases failed socket exactly once before reconnect and close`() = runBlocking {
        val rejectedSocketTerminated = CompletableDeferred<Unit>()
        val rejectedSocketTerminations = AtomicInteger()
        server.enqueue(webSocket(onTerminated = {
            rejectedSocketTerminations.incrementAndGet()
            rejectedSocketTerminated.complete(Unit)
        }) { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":false,"error":{"message":"denied"}}""",
                )
            }
        })
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })

        val error = runCatching { client.connect(credentials(), "local-1") }.exceptionOrNull()

        assertTrue(error is GatewayProtocolError)
        withTimeout(2_000) { rejectedSocketTerminated.await() }
        client.reconnect()
        assertEquals(AlayaConnectionState.READY, client.state.value)
        client.close()
        assertEquals(AlayaConnectionState.DISCONNECTED, client.state.value)
        assertEquals(1, rejectedSocketTerminations.get())
    }

    @Test fun `malformed hello releases failed socket exactly once before reconnect and close`() = runBlocking {
        val malformedSocketTerminated = CompletableDeferred<Unit>()
        val malformedSocketTerminations = AtomicInteger()
        server.enqueue(webSocket(onTerminated = {
            malformedSocketTerminations.incrementAndGet()
            malformedSocketTerminated.complete(Unit)
        }) { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"status":"not-hello"}}""",
                )
            }
        })
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })

        val error = runCatching { client.connect(credentials(), "local-1") }.exceptionOrNull()

        assertTrue(error is GatewayProtocolError)
        withTimeout(2_000) { malformedSocketTerminated.await() }
        client.reconnect()
        assertEquals(AlayaConnectionState.READY, client.state.value)
        client.close()
        assertEquals(AlayaConnectionState.DISCONNECTED, client.state.value)
        assertEquals(1, malformedSocketTerminations.get())
    }

    @Test fun `concurrent responses are correlated by id even in reverse order`() = runBlocking {
        val requests = mutableListOf<Pair<Long, String>>()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "first", "second" -> synchronized(requests) {
                    requests += frame["id"].asLong to frame["method"].asString
                    if (requests.size == 2) requests.asReversed().forEach { (id, method) ->
                        ws.send("""{"type":"res","id":$id,"ok":true,"payload":{"value":"$method"}}""")
                    }
                }
            }
        })
        client.connect(credentials(), "local-1")

        coroutineScope {
            val first = async { client.request("first", emptyMap<String, String>(), 2_000) }
            val second = async { client.request("second", emptyMap<String, String>(), 2_000) }
            assertEquals("first", first.await().asJsonObject["value"].asString)
            assertEquals("second", second.await().asJsonObject["value"].asString)
        }
    }

    @Test fun `chat events stream deltas and done`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "chat.send" -> {
                    assertEquals(setOf("conversationId", "text"), frame["params"].asJsonObject.keySet())
                    assertEquals("c1", frame["params"].asJsonObject["conversationId"].asString)
                    assertEquals("look", frame["params"].asJsonObject["text"].asString)
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"c1","text":"前面有一张"}}""")
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"c1","text":"桌子"}}""")
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"done","conversationId":"c1"}}""")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        client.connect(credentials(), "local-1")

        coroutineScope {
            val events = async(start = CoroutineStart.UNDISPATCHED) {
                client.chatEvents("c1").take(3).toList()
            }
            client.request("chat.send", mapOf("conversationId" to "c1", "text" to "look"), 2_000)
            val result = events.await()
            assertEquals("前面有一张桌子", result.filterIsInstance<AlayaChatEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(result.last() is AlayaChatEvent.Done)
        }
    }

    @Test fun `vision accepts Alaya reply payload`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "glasses.vision" -> ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"reply":"前面有一张桌子"}}""",
                )
            }
        })
        client.connect(credentials(), "local-1")

        val description = GatewayAlayaVisionPort(client).vision(
            VisionRequestParams(text = "看看这是什么", image = "jpeg-base64"),
        )

        assertEquals("前面有一张桌子", description)
    }

    @Test fun `request timeout and socket close reject pending operations`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            if (frame["method"]?.asString == "close-me") ws.close(1000, "bye")
        })
        client.connect(credentials(), "local-1")
        assertTrue(runCatching { client.request("never", emptyMap<String, String>(), 50) }.exceptionOrNull() is GatewayRequestTimeout)
        assertTrue(runCatching { client.request("close-me", emptyMap<String, String>(), 2_000) }.isFailure)
    }

    @Test fun `late close from previous socket cannot break reconnected socket`() = runBlocking {
        val firstServerSocket = AtomicReference<WebSocket>()
        server.enqueue(webSocket(replyToPeerClose = false) { ws, frame ->
            firstServerSocket.compareAndSet(null, ws)
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "ping" -> ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"value":"new"}}""",
                )
            }
        })
        client.connect(credentials(), "local-1")

        client.reconnect()
        checkNotNull(firstServerSocket.get()).close(1000, "late old close")
        delay(100)

        assertEquals(AlayaConnectionState.READY, client.state.value)
        assertEquals("new", client.request("ping", emptyMap<String, String>(), 500).asJsonObject["value"].asString)
    }

    @Test fun `concurrent reconnects are serialized without overwriting completion`() = runBlocking {
        val connections = AtomicInteger()
        repeat(3) {
            server.enqueue(webSocket { ws, frame ->
                if (frame["method"]?.asString == "connect") {
                    connections.incrementAndGet()
                    hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                }
            })
        }
        client.connect(credentials(), "local-1")

        withTimeout(2_000) {
            coroutineScope {
                val first = async { client.reconnect() }
                val second = async { client.reconnect() }
                first.await()
                second.await()
            }
        }

        assertEquals(3, connections.get())
        assertEquals(AlayaConnectionState.READY, client.state.value)
    }

    @Test fun `slow collector receives burst beyond shared flow buffer in order`() = runBlocking {
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "chat.send" -> {
                    repeat(100) {
                        ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"burst","text":"x"}}""")
                    }
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"done","conversationId":"burst"}}""")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        client.connect(credentials(), "local-1")

        coroutineScope {
            val events = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(3_000) {
                    client.chatEvents("burst").onEach { delay(5) }.take(101).toList()
                }
            }
            client.request(
                "chat.send",
                mapOf("conversationId" to "burst", "text" to "burst"),
                500,
            )
            val result = events.await()
            assertEquals(100, result.filterIsInstance<AlayaChatEvent.TextDelta>().size)
            assertTrue(result.last() is AlayaChatEvent.Done)
        }
    }

    @Test fun `disconnect reconnect drops late events queued by old socket`() = runBlocking {
        val blockerObserved = CompletableDeferred<Unit>()
        val releaseSlowCollector = CompletableDeferred<Unit>()
        val lateEventsSent = AtomicInteger()
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "chat.send" -> {
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"blocker","text":"block"}}""")
                    runBlocking { withTimeout(2_000) { blockerObserved.await() } }
                    if (ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"late","text":"old"}}""")) {
                        lateEventsSent.incrementAndGet()
                    }
                    if (ws.send("""{"type":"event","event":"chat","payload":{"type":"done","conversationId":"late"}}""")) {
                        lateEventsSent.incrementAndGet()
                    }
                    ws.close(1011, "disconnect with queued events")
                }
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "chat.send" -> {
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"text_delta","conversationId":"late","text":"new"}}""")
                    ws.send("""{"type":"event","event":"chat","payload":{"type":"done","conversationId":"late"}}""")
                    ws.send("""{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{}}""")
                }
            }
        })
        client.connect(credentials(), "local-1")
        val slowCollector = launch(start = CoroutineStart.UNDISPATCHED) {
            client.chatEvents(null).collect { event ->
                if (event.conversationId == "blocker") {
                    blockerObserved.complete(Unit)
                    releaseSlowCollector.await()
                }
            }
        }

        try {
            assertTrue(
                runCatching {
                    client.request(
                        "chat.send",
                        mapOf("conversationId" to "late", "text" to "first"),
                        500,
                    )
                }.exceptionOrNull() is GatewayDisconnected,
            )
            client.reconnect()
            coroutineScope {
                val events = async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(2_000) { client.chatEvents("late").take(2).toList() }
                }
                releaseSlowCollector.complete(Unit)
                client.request(
                    "chat.send",
                    mapOf("conversationId" to "late", "text" to "second"),
                    500,
                )
                assertEquals(
                    listOf(AlayaChatEvent.TextDelta("late", "new"), AlayaChatEvent.Done("late")),
                    events.await(),
                )
            }
        } finally {
            releaseSlowCollector.complete(Unit)
            slowCollector.cancel()
        }
        assertEquals(2, lateEventsSent.get())
    }

    @Test fun `pending completion cannot reenter reconnect before failure commit finishes`() = runBlocking {
        repeat(10) { round ->
            val firstServerSocket = AtomicReference<WebSocket>()
            val pendingReceived = CompletableDeferred<Unit>()
            server.enqueue(webSocket { ws, frame ->
                firstServerSocket.compareAndSet(null, ws)
                when (frame["method"]?.asString) {
                    "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                    "pending" -> pendingReceived.complete(Unit)
                }
            })
            server.enqueue(webSocket { ws, frame ->
                when (frame["method"]?.asString) {
                    "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                    "ping" -> ws.send(
                        """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"value":"new-$round"}}""",
                    )
                }
            })
            client.connect(credentials(), "local-$round")
            val reconnectAfterFailure = async(
                context = Dispatchers.Unconfined,
                start = CoroutineStart.UNDISPATCHED,
            ) {
                val error = runCatching {
                    client.request("pending", emptyMap<String, String>(), 2_000)
                }.exceptionOrNull()
                client.reconnect()
                error
            }

            withTimeout(2_000) { pendingReceived.await() }
            checkNotNull(firstServerSocket.get()).close(1011, "controlled old failure")

            val error = withTimeout(2_000) { reconnectAfterFailure.await() }

            assertTrue(error is GatewayDisconnected)
            assertEquals(AlayaConnectionState.READY, client.state.value)
            assertEquals(
                "new-$round",
                client.request("ping", emptyMap<String, String>(), 500).asJsonObject["value"].asString,
            )
            client.close()
        }
    }

    @Test fun `state collector cannot reenter reconnect before failure commit finishes`() = runBlocking {
        val firstServerSocket = AtomicReference<WebSocket>()
        server.enqueue(webSocket { ws, frame ->
            firstServerSocket.compareAndSet(null, ws)
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        server.enqueue(webSocket { ws, frame ->
            when (frame["method"]?.asString) {
                "connect" -> hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
                "ping" -> ws.send(
                    """{"type":"res","id":${frame["id"].asLong},"ok":true,"payload":{"value":"new"}}""",
                )
            }
        })
        client.connect(credentials(), "local-1")
        val reconnected = CompletableDeferred<Unit>()
        val collector = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED,
        ) {
            client.state.collect { state ->
                if (state == AlayaConnectionState.FAILED) {
                    client.reconnect()
                    reconnected.complete(Unit)
                }
            }
        }

        checkNotNull(firstServerSocket.get()).close(1011, "controlled old failure")
        withTimeout(2_000) { reconnected.await() }

        assertEquals(AlayaConnectionState.READY, client.state.value)
        assertEquals("new", client.request("ping", emptyMap<String, String>(), 500).asJsonObject["value"].asString)
        collector.cancel()
    }

    @Test fun `reconnect returns with READY visible while prior state collector remains blocked`() = runBlocking {
        val firstServerSocket = AtomicReference<WebSocket>()
        val failedCollectorEntered = CountDownLatch(1)
        val releaseFailedCollector = CountDownLatch(1)
        server.enqueue(webSocket { ws, frame ->
            firstServerSocket.compareAndSet(null, ws)
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        client.connect(credentials(), "local-1")
        val collector = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED,
        ) {
            client.state.collect { state ->
                if (state == AlayaConnectionState.FAILED) {
                    failedCollectorEntered.countDown()
                    releaseFailedCollector.await(5, TimeUnit.SECONDS)
                }
            }
        }

        try {
            checkNotNull(firstServerSocket.get()).close(1011, "hold failed publication")
            assertTrue(failedCollectorEntered.await(2, TimeUnit.SECONDS))

            withTimeout(2_000) { async(Dispatchers.IO) { client.reconnect() }.await() }

            assertEquals(AlayaConnectionState.READY, client.state.value)
        } finally {
            releaseFailedCollector.countDown()
            collector.cancel()
        }
    }

    @Test fun `state collector conflates an unobserved FAILED to READY cycle`() = runBlocking {
        val firstServerSocket = AtomicReference<WebSocket>()
        server.enqueue(webSocket { ws, frame ->
            firstServerSocket.compareAndSet(null, ws)
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        server.enqueue(webSocket { ws, frame ->
            if (frame["method"]?.asString == "connect") {
                hello(ws, frame["id"].asLong, listOf("glasses.vision", "chat.send"))
            }
        })
        client.connect(credentials(), "local-1")
        val collectorDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val observedStates = CopyOnWriteArrayList<AlayaConnectionState>()
        val firstReadyEntered = CountDownLatch(1)
        val releaseFirstReady = CountDownLatch(1)
        val collector = launch(collectorDispatcher) {
            client.state.collect { state ->
                observedStates += state
                if (state == AlayaConnectionState.READY && firstReadyEntered.count > 0) {
                    firstReadyEntered.countDown()
                    releaseFirstReady.await(5, TimeUnit.SECONDS)
                }
            }
        }

        try {
            assertTrue(firstReadyEntered.await(2, TimeUnit.SECONDS))
            checkNotNull(firstServerSocket.get()).close(1011, "conflate failed state")
            withTimeout(2_000) {
                while (client.state.value != AlayaConnectionState.FAILED) delay(10)
            }

            client.reconnect()
            assertEquals(AlayaConnectionState.READY, client.state.value)
            assertEquals(listOf(AlayaConnectionState.READY), client.state.replayCache)

            releaseFirstReady.countDown()
            withTimeout(2_000) { async(collectorDispatcher) { Unit }.await() }

            assertEquals(listOf(AlayaConnectionState.READY), observedStates.toList())
        } finally {
            releaseFirstReady.countDown()
            collector.cancel()
            withTimeout(2_000) { collector.join() }
            collectorDispatcher.close()
        }
    }

    private fun credentials() = AlayaCredentials(
        "device-token", "instance", "phone", 1, server.url("/"),
    )

    private fun webSocket(
        replyToPeerClose: Boolean = true,
        onTerminated: (() -> Unit)? = null,
        onFrame: (WebSocket, com.google.gson.JsonObject) -> Unit,
    ): MockResponse =
        MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                ws.send("""{"type":"event","event":"connect.challenge","payload":{"nonce":"n1","protocolMin":3,"protocolMax":3},"seq":1}""")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                onFrame(ws, JsonParser.parseString(text).asJsonObject)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (replyToPeerClose) ws.close(code, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onTerminated?.invoke()
            }

            override fun onFailure(ws: WebSocket, error: Throwable, response: Response?) {
                onTerminated?.invoke()
            }
        })

    private fun hello(ws: WebSocket, id: Long, methods: List<String>) {
        val methodJson = methods.joinToString(",") { "\"$it\"" }
        ws.send("""{"type":"res","id":$id,"ok":true,"payload":{"status":"hello-ok","protocolVersion":3,"serverVersion":"test","methods":[$methodJson],"events":["chat"]}}""")
    }
}
