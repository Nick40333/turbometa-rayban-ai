package com.smartview.glassai.alaya

import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class AlayaOwnedHttpClientTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After fun tearDown() = server.shutdown()

    @Test
    fun `clearing the owned client cancels active bind and prevents credential save`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val ownedClient = AlayaOwnedHttpClient(OkHttpClient())
        val store = RecordingStore()
        val controller = AlayaConnectionController(
            store = store,
            binder = AlayaPairingBinder { _, deviceName ->
                AlayaPairingClient(ownedClient.client).bind(
                    PairingTarget(server.url("/"), "pairing-code"),
                    deviceName,
                )
            },
            deviceName = "test device",
        )

        val submit = async(start = CoroutineStart.UNDISPATCHED) { controller.submit("pairing input") }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)

        ownedClient.clear()
        submit.await()

        assertEquals(0, store.saveCount)
        assertTrue(controller.state.value is AlayaConnectionUiState.Error)
    }

    @Test
    fun `cancelling bind coroutine cancels an in-flight request`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = AlayaPairingClient(OkHttpClient())
        val bind = async(start = CoroutineStart.UNDISPATCHED) {
            client.bind(PairingTarget(server.url("/"), "pairing-code"), "test device")
        }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)

        bind.cancel()
        withTimeout(1_000) { bind.join() }

        assertTrue(bind.isCancelled)
    }

    @Test
    fun `pairing owned client rejects redirects without contacting the target`() = runBlocking {
        val redirectTarget = MockWebServer()
        redirectTarget.start()
        redirectTarget.enqueue(
            MockResponse().setBody(
                """{"device_token":"test-only","instance_id":"test-instance","device_name":"test-device","created_at":1788000000000}""",
            ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(307)
                .setHeader("Location", redirectTarget.url("/redirect-target")),
        )
        val ownedClient = AlayaOwnedHttpClient()

        try {
            val result = AlayaPairingClient(ownedClient.client).bind(
                PairingTarget(server.url("/"), "test-code"),
                "test-device",
            )

            assertEquals(0, redirectTarget.requestCount)
            assertEquals(
                PairingFailure.SERVER,
                (result.exceptionOrNull() as PairingException).reason,
            )
        } finally {
            ownedClient.clear()
            redirectTarget.shutdown()
        }
    }

    @Test
    fun `pairing owned client disables ordinary and ssl redirects`() {
        val ownedClient = AlayaOwnedHttpClient()

        try {
            assertFalse(ownedClient.client.followRedirects)
            assertFalse(ownedClient.client.followSslRedirects)
        } finally {
            ownedClient.clear()
        }
    }

    private class RecordingStore : AlayaConnectionStore {
        var saveCount = 0

        override fun credentials(): AlayaCredentials? = null

        override fun save(credentials: AlayaCredentials) {
            saveCount += 1
        }

        override fun clear() = Unit

        override fun mode(): AlayaVisionMode = AlayaVisionMode.AUTO

        override fun setMode(mode: AlayaVisionMode) = Unit

        override fun fallbackEnabled(): Boolean = true

        override fun setFallbackEnabled(enabled: Boolean) = Unit
    }
}
