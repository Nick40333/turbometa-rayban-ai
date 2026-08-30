package com.smartview.glassai.audio

import com.smartview.glassai.alaya.AlayaCredentials
import com.smartview.glassai.alaya.AsrResult
import com.smartview.glassai.alaya.InMemoryAlayaConnectionStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Test

class CredentialRefreshingPhoneCommandAsrTest {
    @Test
    fun `pairing and token rotation after adapter construction are used by each transcription`() = runBlocking {
        val store = InMemoryAlayaConnectionStore()
        val usedTokens = mutableListOf<String>()
        val asr = CredentialRefreshingPhoneCommandAsr(store::credentials) { credentials, pcm, _ ->
            pcm.toList()
            usedTokens += credentials.deviceToken
            AsrResult(credentials.deviceToken)
        }

        store.save(credentials("paired-token"))
        val first = asr.transcribe(flowOf(byteArrayOf(1)), "session-1")
        store.save(credentials("rotated-token"))
        val second = asr.transcribe(flowOf(byteArrayOf(2)), "session-2")

        assertEquals("paired-token", first.text)
        assertEquals("rotated-token", second.text)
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
