package com.smartview.glassai.alaya

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AlayaCredentialStoreInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val preferenceName = "alaya_credentials_test_${System.nanoTime()}"

    @Before fun clearBefore() = EncryptedPreferencesTestFixture.clear(context, preferenceName)
    @After fun clearAfter() = EncryptedPreferencesTestFixture.clear(context, preferenceName)

    @Test fun encryptedStoreRoundTripsAndClearsCredentials() {
        val store = EncryptedAlayaConnectionStore(context, preferenceName)
        store.save(
            AlayaCredentials(
                deviceToken = "secret-token",
                instanceId = "home-pc",
                deviceName = "TurboMeta Android",
                createdAt = 1_788_000_000_000,
                gatewayHttpBase = "https://gateway.example.com/".toHttpUrl(),
            ),
        )
        assertEquals("home-pc", store.credentials()?.instanceId)
        assertEquals("secret-token", store.credentials()?.deviceToken)
        store.clear()
        assertNull(store.credentials())
    }

    @Test fun modeAndFallbackSurviveCredentialClear() {
        val store = EncryptedAlayaConnectionStore(context, preferenceName)
        store.setMode(AlayaVisionMode.ALAYA_AGENT)
        store.setFallbackEnabled(false)
        store.clear()
        assertEquals(AlayaVisionMode.ALAYA_AGENT, store.mode())
        assertEquals(false, store.fallbackEnabled())
    }
}
