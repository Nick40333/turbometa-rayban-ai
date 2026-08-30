package com.smartview.glassai.alaya

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AlayaStreamingAsrClientTest {
    private lateinit var server: MockWebServer
    private lateinit var http: OkHttpClient

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    }

    @After fun tearDown() {
        http.dispatcher.executorService.shutdownNow()
        http.connectionPool.evictAll()
        server.shutdown()
    }

    @Test fun `configuration precedes pcm and stop while only final text is returned`() = runBlocking {
        val frames = mutableListOf<String>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                frames += text
                if (text == "{\"action\":\"stop\"}") {
                    ws.send("""{"type":"partial","text":"小"}""")
                    ws.send("""{"type":"final","text":"看看这是什么"}""")
                    ws.close(1000, null)
                }
            }
            override fun onMessage(ws: WebSocket, bytes: ByteString) { frames += "pcm:${bytes.hex()}" }
        }))
        val client = client()

        val result = client.transcribe(flowOf(byteArrayOf(1, 2), byteArrayOf(3)), "op-1")

        assertEquals("看看这是什么", result.text)
        assertEquals("{\"language\":\"zh\",\"sample_rate\":16000,\"session_id\":\"op-1\"}", frames[0])
        assertEquals(listOf("pcm:0102", "pcm:03"), frames.filter { it.startsWith("pcm:") })
        assertEquals("{\"action\":\"stop\"}", frames.last())
    }

    @Test fun `server error is returned as typed failure`() = runBlocking {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                if (text == "{\"action\":\"stop\"}") ws.send("""{"type":"error","message":"denied"}""")
            }
        }))
        val error = runCatching { client().transcribe(flowOf(), "op-2") }.exceptionOrNull()
        assertTrue(error is AlayaAsrError)
    }

    @Test fun `missing final result times out`() = runBlocking {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {}))
        val error = runCatching { client(finalTimeoutMs = 20).transcribe(flowOf(), "op-3") }.exceptionOrNull()
        assertTrue(error is AlayaAsrNoFinal)
    }

    private fun client(finalTimeoutMs: Long = 2_000) = AlayaStreamingAsrClient(
        http,
        AlayaCredentials("token", "instance", "phone", 1, server.url("/").toString().toHttpUrl()),
        finalTimeoutMs = finalTimeoutMs,
    )
}
