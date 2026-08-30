package com.smartview.glassai.alaya

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AlayaPairingTest {
    private lateinit var server: MockWebServer
    private lateinit var client: AlayaPairingClient

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        client = AlayaPairingClient(OkHttpClient())
    }

    @After fun tearDown() = server.shutdown()

    @Test fun `parses https pairing url`() {
        val target = AlayaPairingParser.parse("https://gw.example.com/pair?code=abc123")
        assertEquals("https://gw.example.com/", target.gatewayHttpBase.toString())
        assertEquals("abc123", target.code)
    }

    @Test fun `release policy rejects cleartext private lan`() {
        assertTransportRejected("http://192.168.1.20:3377/pair?code=abc")
        assertTransportRejected("http://127.0.0.1:3377/pair?code=abc")
    }

    @Test fun `explicit debug policy accepts cleartext private lan only`() {
        assertEquals(
            "http://192.168.1.20:3377/",
            AlayaPairingParser.parse(
                "http://192.168.1.20:3377/pair?code=abc",
                AlayaTransportPolicy.LOCAL_DEBUG,
            ).gatewayHttpBase.toString(),
        )
        assertFails {
            AlayaPairingParser.parse("http://8.8.8.8/pair?code=abc", AlayaTransportPolicy.LOCAL_DEBUG)
        }
    }

    @Test fun `debug policy accepts loopback and all private ipv4 ranges`() {
        listOf("localhost", "127.2.3.4", "10.1.2.3", "172.16.0.1", "172.31.255.254", "192.168.2.3")
            .forEach { host ->
                AlayaPairingParser.parse("http://$host/pair?code=x", AlayaTransportPolicy.LOCAL_DEBUG)
            }
        assertFails {
            AlayaPairingParser.parse("http://172.32.0.1/pair?code=x", AlayaTransportPolicy.LOCAL_DEBUG)
        }
    }

    @Test fun `debug policy rejects hostnames containing private ipv4 labels`() {
        listOf(
            "10.1.2.3.example.com",
            "127.0.0.1.example.com",
            "192.168.1.1.example.com",
        ).forEach { host ->
            assertTransportRejected(
                "http://$host/pair?code=x",
                AlayaTransportPolicy.LOCAL_DEBUG,
            )
        }
    }

    @Test fun `rejects missing code and unsupported scheme`() {
        assertMalformed("https://gw.example.com/pair")
        assertMalformed("ftp://gw.example.com/pair?code=x")
    }

    @Test fun `malformed input has a typed rejection reason`() {
        assertMalformed("not-a-pairing-url")
    }

    @Test fun `malformed parser rejection does not invoke a client request`() {
        val exception = runCatching { AlayaPairingParser.parse("not-a-pairing-url") }.exceptionOrNull()

        assertEquals(PairingInputFailure.MALFORMED, (exception as PairingInputException).reason)
        assertEquals(0, server.requestCount)
    }

    @Test fun `public binder accepts no caller supplied transport policy`() {
        val adapterMethods = Class.forName("com.smartview.glassai.alaya.AlayaPairingKt")
            .methods
            .filter { it.name == "asPairingBinder" }

        assertEquals(1, adapterMethods.size)
        assertEquals(listOf(AlayaPairingClient::class.java), adapterMethods.single().parameterTypes.toList())
    }

    @Test fun `transport policy derivation maps release to secure`() {
        assertEquals(AlayaTransportPolicy.LOCAL_DEBUG, pairingTransportPolicyForBuild(true))
        assertEquals(AlayaTransportPolicy.RELEASE_SECURE, pairingTransportPolicyForBuild(false))
    }

    @Test fun `bind posts exact contract and returns credentials`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"device_token":"secret","instance_id":"home-pc","device_name":"TurboMeta Android","created_at":1788000000000}""",
            ),
        )
        val result = client.bind(PairingTarget(server.url("/"), "code-1"), "TurboMeta Android").getOrThrow()
        val request = server.takeRequest()
        assertEquals("/pair/bind", request.path)
        assertEquals("POST", request.method)
        assertEquals("home-pc", result.instanceId)
        assertEquals("secret", result.deviceToken)
        assertEquals("""{"code":"code-1","device_name":"TurboMeta Android"}""", request.body.readUtf8())
    }

    @Test fun `bind maps expired rejected malformed and forbidden responses`() = runBlocking {
        listOf(
            404 to PairingFailure.EXPIRED,
            401 to PairingFailure.REJECTED,
            403 to PairingFailure.REJECTED,
        ).forEach { (status, expected) ->
            server.enqueue(MockResponse().setResponseCode(status))
            val error = client.bind(PairingTarget(server.url("/"), "code"), "phone").exceptionOrNull()
            assertEquals(expected, (error as PairingException).reason)
        }
        server.enqueue(MockResponse().setBody("not-json"))
        val malformed = client.bind(PairingTarget(server.url("/"), "code"), "phone").exceptionOrNull()
        assertEquals(PairingFailure.MALFORMED_RESPONSE, (malformed as PairingException).reason)
    }

    private fun assertFails(block: () -> Unit) {
        assertTrue(runCatching(block).isFailure)
    }

    private fun assertMalformed(raw: String) {
        val exception = runCatching { AlayaPairingParser.parse(raw) }.exceptionOrNull()
        assertEquals(PairingInputFailure.MALFORMED, (exception as PairingInputException).reason)
    }

    private fun assertTransportRejected(raw: String) {
        assertTransportRejected(raw, AlayaTransportPolicy.RELEASE_SECURE)
    }

    private fun assertTransportRejected(raw: String, transportPolicy: AlayaTransportPolicy) {
        val exception = runCatching { AlayaPairingParser.parse(raw, transportPolicy) }.exceptionOrNull()
        assertEquals(PairingInputFailure.TRANSPORT_POLICY, (exception as PairingInputException).reason)
    }
}
