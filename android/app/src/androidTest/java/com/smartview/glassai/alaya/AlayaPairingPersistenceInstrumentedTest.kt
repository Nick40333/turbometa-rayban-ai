package com.smartview.glassai.alaya

import android.content.Context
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
class AlayaPairingPersistenceInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun clearBefore() = EncryptedPreferencesTestFixture.clear(context, TEST_PREFERENCE_NAME)

    @After
    fun clearAfter() = EncryptedPreferencesTestFixture.clear(context, TEST_PREFERENCE_NAME)

    @Test
    fun encryptedCredentialsSurviveStoreRecreationAndClear() {
        val first = EncryptedAlayaConnectionStore(context, TEST_PREFERENCE_NAME)
        first.save(TEST_CREDENTIALS)

        val restored = EncryptedAlayaConnectionStore(context, TEST_PREFERENCE_NAME).credentials()
        assertEquals("test-device", restored?.deviceName)
        assertEquals("test-instance", restored?.instanceId)
        assertEquals(TEST_CREATED_AT, restored?.createdAt)
        assertEquals(TEST_GATEWAY, restored?.gatewayHttpBase)

        first.clear()

        assertNull(EncryptedAlayaConnectionStore(context, TEST_PREFERENCE_NAME).credentials())
    }

    private companion object {
        const val TEST_PREFERENCE_NAME = "alaya_credentials_test_pairing_persistence"
        const val TEST_CREATED_AT = 1_788_000_000_000L
        val TEST_GATEWAY = "https://gateway.test.invalid/".toHttpUrl()
        val TEST_CREDENTIALS = AlayaCredentials(
            deviceToken = "instrumentation-test-only",
            instanceId = "test-instance",
            deviceName = "test-device",
            createdAt = TEST_CREATED_AT,
            gatewayHttpBase = TEST_GATEWAY,
        )
    }
}
