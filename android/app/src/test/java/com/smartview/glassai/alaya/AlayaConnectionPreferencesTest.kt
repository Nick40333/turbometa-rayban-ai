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

    @Test fun `failed save restores the previously committed credential for every consumer`() {
        val preferences = MutatingPreferences()
        TransactionalAlayaCredentialStorage(preferences).save(credentials)
        preferences.failNextCommit()

        val error = runCatching {
            TransactionalAlayaCredentialStorage(preferences).save(
                credentials.copy(
                    deviceToken = "replacement-test-token",
                    deviceName = "replacement-device",
                ),
            )
        }.exceptionOrNull()

        assertTrue(error is AlayaStorageException)
        val restored = TransactionalAlayaCredentialStorage(preferences).credentials()
        assertEquals("TurboMeta Android", restored?.deviceName)
        assertTrue(restored?.deviceToken == credentials.deviceToken)
    }

    @Test fun `failed clear restores credentials without changing mode or fallback`() {
        val preferences = MutatingPreferences().apply {
            putUnrelated("vision_mode", AlayaVisionMode.ALAYA_AGENT.name)
            putUnrelated("fallback_enabled", false)
        }
        TransactionalAlayaCredentialStorage(preferences).save(credentials)
        preferences.failNextCommit()

        val error = runCatching {
            TransactionalAlayaCredentialStorage(preferences).clear()
        }.exceptionOrNull()

        assertTrue(error is AlayaStorageException)
        val restored = TransactionalAlayaCredentialStorage(preferences).credentials()
        assertEquals("TurboMeta Android", restored?.deviceName)
        assertTrue(restored?.deviceToken == credentials.deviceToken)
        assertEquals(AlayaVisionMode.ALAYA_AGENT.name, preferences.rawValue("vision_mode"))
        assertEquals(false, preferences.rawValue("fallback_enabled"))
    }

    @Test fun `legacy five key credentials migrate without changing their value`() {
        val preferences = MutatingPreferences().apply { seedLegacy(credentials) }

        val migrated = TransactionalAlayaCredentialStorage(preferences).credentials()
        preferences.edit().putString("device_name", "modified-legacy-device").apply()
        val restoredFromMigratedBlob = TransactionalAlayaCredentialStorage(preferences).credentials()

        assertEquals("TurboMeta Android", migrated?.deviceName)
        assertTrue(migrated?.deviceToken == credentials.deviceToken)
        assertEquals("TurboMeta Android", restoredFromMigratedBlob?.deviceName)
        assertTrue(restoredFromMigratedBlob?.deviceToken == credentials.deviceToken)
    }

    private class MutatingPreferences : AlayaCredentialPreferences {
        private val values = mutableMapOf<String, Any>()
        private var failNextCommit = false

        override fun getString(key: String): String? = values[key] as? String

        override fun getLong(key: String, defaultValue: Long): Long =
            values[key] as? Long ?: defaultValue

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun edit(): AlayaCredentialPreferences.Editor = Editor()

        fun failNextCommit() {
            failNextCommit = true
        }

        fun putUnrelated(key: String, value: Any) {
            values[key] = value
        }

        fun rawValue(key: String): Any? = values[key]

        fun seedLegacy(credentials: AlayaCredentials) {
            values["device_token"] = credentials.deviceToken
            values["instance_id"] = credentials.instanceId
            values["device_name"] = credentials.deviceName
            values["created_at"] = credentials.createdAt
            values["gateway_base"] = credentials.gatewayHttpBase.toString()
        }

        private inner class Editor : AlayaCredentialPreferences.Editor {
            private val mutations = linkedMapOf<String, Any?>()

            override fun putString(key: String, value: String): AlayaCredentialPreferences.Editor = apply {
                mutations[key] = value
            }

            override fun putLong(key: String, value: Long): AlayaCredentialPreferences.Editor = apply {
                mutations[key] = value
            }

            override fun remove(key: String): AlayaCredentialPreferences.Editor = apply {
                mutations[key] = null
            }

            override fun commit(): Boolean {
                mutateMemory()
                return if (failNextCommit) {
                    failNextCommit = false
                    false
                } else {
                    true
                }
            }

            override fun apply() {
                mutateMemory()
            }

            private fun mutateMemory() {
                mutations.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
            }
        }
    }
}
