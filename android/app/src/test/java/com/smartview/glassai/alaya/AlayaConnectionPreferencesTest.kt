package com.smartview.glassai.alaya

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlayaConnectionPreferencesTest {
    private val credentials = AlayaCredentials(
        deviceToken = "secret-token",
        instanceId = "home-pc",
        deviceName = "TurboMeta Android",
        createdAt = 1_788_000_000_000,
        gatewayHttpBase = "https://gateway.example.com/".toHttpUrl(),
    )

    @Test fun `mode defaults to automatic and fallback enabled`() {
        val store = InMemoryAlayaConnectionStore()
        assertEquals(AlayaVisionMode.AUTO, store.mode())
        assertTrue(store.fallbackEnabled())
    }

    @Test fun `credentials round trip`() {
        val store = InMemoryAlayaConnectionStore()
        store.save(credentials)
        assertEquals(credentials, store.credentials())
    }

    @Test fun `clearing credentials preserves user mode and fallback preference`() {
        val store = InMemoryAlayaConnectionStore()
        store.setMode(AlayaVisionMode.ALAYA_AGENT)
        store.setFallbackEnabled(false)
        store.save(credentials)

        store.clear()

        assertNull(store.credentials())
        assertEquals(AlayaVisionMode.ALAYA_AGENT, store.mode())
        assertEquals(false, store.fallbackEnabled())
    }

    @Test fun `failed synchronous storage commit is rejected`() {
        val exception = runCatching { requireAlayaStorageCommit(false) }.exceptionOrNull()

        assertTrue(exception is AlayaStorageException)
    }

    @Test fun `successful synchronous storage commit completes`() {
        requireAlayaStorageCommit(true)
    }
}
