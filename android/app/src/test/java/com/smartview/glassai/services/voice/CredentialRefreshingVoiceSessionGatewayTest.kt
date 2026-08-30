package com.smartview.glassai.services.voice

import com.smartview.glassai.alaya.AlayaCredentials
import com.smartview.glassai.alaya.InMemoryAlayaConnectionStore
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialRefreshingVoiceSessionGatewayTest {
    @Test
    fun `pairing and token rotation after adapter construction are used by each connect`() = runBlocking {
        val store = InMemoryAlayaConnectionStore()
        val usedTokens = mutableListOf<String>()
        var ready = false
        val gateway = CredentialRefreshingVoiceSessionGateway(
            credentials = store::credentials,
            isReady = { ready },
            connectWith = { current ->
                usedTokens += current.deviceToken
                ready = true
            },
            closeWith = { ready = false },
        )

        store.save(credentials("paired-token"))
        gateway.connect()
        gateway.connect()
        store.save(credentials("rotated-token"))
        gateway.connect()

        assertEquals(listOf("paired-token", "rotated-token"), usedTokens)
    }

    private fun credentials(token: String) = AlayaCredentials(
        deviceToken = token,
        instanceId = "instance",
        deviceName = "glasses",
        createdAt = 1L,
        gatewayHttpBase = "https://alaya.example/".toHttpUrl(),
    )
}
