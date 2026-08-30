package com.smartview.glassai.alaya

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class AlayaStorageException : IllegalStateException("Alaya credential storage commit failed")

internal fun requireAlayaStorageCommit(committed: Boolean) {
    if (!committed) throw AlayaStorageException()
}

interface AlayaConnectionStore {
    fun credentials(): AlayaCredentials?
    fun save(credentials: AlayaCredentials)
    fun clear()
    fun mode(): AlayaVisionMode
    fun setMode(mode: AlayaVisionMode)
    fun fallbackEnabled(): Boolean
    fun setFallbackEnabled(enabled: Boolean)
}

class InMemoryAlayaConnectionStore : AlayaConnectionStore {
    private var credentials: AlayaCredentials? = null
    private var mode: AlayaVisionMode = AlayaVisionMode.AUTO
    private var fallbackEnabled: Boolean = true

    override fun credentials(): AlayaCredentials? = credentials

    override fun save(credentials: AlayaCredentials) {
        this.credentials = credentials
    }

    override fun clear() {
        credentials = null
    }

    override fun mode(): AlayaVisionMode = mode

    override fun setMode(mode: AlayaVisionMode) {
        this.mode = mode
    }

    override fun fallbackEnabled(): Boolean = fallbackEnabled

    override fun setFallbackEnabled(enabled: Boolean) {
        fallbackEnabled = enabled
    }
}

class EncryptedAlayaConnectionStore(
    context: Context,
    preferenceName: String = DEFAULT_PREFERENCE_NAME,
) : AlayaConnectionStore {
    private val preferences = EncryptedSharedPreferences.create(
        context,
        preferenceName,
        MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
    private val credentialStorage = TransactionalAlayaCredentialStorage(
        preferences = SharedPreferencesAlayaCredentialPreferences(preferences),
        transactionLock = AlayaCredentialTransactionLocks.forPreference(
            context.packageName,
            preferenceName,
        ),
    )

    override fun credentials(): AlayaCredentials? = credentialStorage.credentials()

    override fun save(credentials: AlayaCredentials) {
        credentialStorage.save(credentials)
    }

    override fun clear() {
        credentialStorage.clear()
    }

    override fun mode(): AlayaVisionMode = preferences.getString(KEY_MODE, null)
        ?.let { runCatching { AlayaVisionMode.valueOf(it) }.getOrNull() }
        ?: AlayaVisionMode.AUTO

    override fun setMode(mode: AlayaVisionMode) {
        preferences.edit().putString(KEY_MODE, mode.name).apply()
    }

    override fun fallbackEnabled(): Boolean = preferences.getBoolean(KEY_FALLBACK_ENABLED, true)

    override fun setFallbackEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_FALLBACK_ENABLED, enabled).apply()
    }

    private companion object {
        const val DEFAULT_PREFERENCE_NAME = "alaya_credentials"
        const val KEY_MODE = "vision_mode"
        const val KEY_FALLBACK_ENABLED = "fallback_enabled"
    }
}

internal interface AlayaCredentialPreferences {
    fun getString(key: String): String?
    fun getLong(key: String, defaultValue: Long): Long
    fun contains(key: String): Boolean
    fun edit(): Editor

    interface Editor {
        fun putString(key: String, value: String): Editor
        fun putLong(key: String, value: Long): Editor
        fun remove(key: String): Editor
        fun commit(): Boolean
        fun apply()
    }
}

private class SharedPreferencesAlayaCredentialPreferences(
    private val preferences: SharedPreferences,
) : AlayaCredentialPreferences {
    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun getLong(key: String, defaultValue: Long): Long =
        preferences.getLong(key, defaultValue)

    override fun contains(key: String): Boolean = preferences.contains(key)

    override fun edit(): AlayaCredentialPreferences.Editor = Editor(preferences.edit())

    private class Editor(
        private val editor: SharedPreferences.Editor,
    ) : AlayaCredentialPreferences.Editor {
        override fun putString(key: String, value: String): AlayaCredentialPreferences.Editor = apply {
            editor.putString(key, value)
        }

        override fun putLong(key: String, value: Long): AlayaCredentialPreferences.Editor = apply {
            editor.putLong(key, value)
        }

        override fun remove(key: String): AlayaCredentialPreferences.Editor = apply {
            editor.remove(key)
        }

        override fun commit(): Boolean = editor.commit()

        override fun apply() {
            editor.apply()
        }
    }
}

private object AlayaCredentialTransactionLocks {
    private val locks = mutableMapOf<String, Any>()

    @Synchronized
    fun forPreference(packageName: String, preferenceName: String): Any =
        locks.getOrPut("$packageName:$preferenceName") { Any() }
}

internal class TransactionalAlayaCredentialStorage(
    private val preferences: AlayaCredentialPreferences,
    private val transactionLock: Any = preferences,
) {
    fun credentials(): AlayaCredentials? = synchronized(transactionLock) {
        preferences.getString(KEY_CREDENTIAL_BLOB)
            ?.let(::decodeCredentials)
            ?.let { return@synchronized it }

        val legacyCredentials = readLegacyCredentials() ?: return@synchronized null
        try {
            saveLocked(legacyCredentials)
        } catch (_: AlayaStorageException) {
            // Migration is best-effort. The rollback keeps the installed legacy value readable.
        }
        legacyCredentials
    }

    fun save(credentials: AlayaCredentials) = synchronized(transactionLock) {
        saveLocked(credentials)
    }

    fun clear() = synchronized(transactionLock) {
        val snapshot = snapshot()
        val committed = removeCredentialKeys(preferences.edit()).commit()
        if (!committed) {
            restore(snapshot)
            throw AlayaStorageException()
        }
    }

    private fun saveLocked(credentials: AlayaCredentials) {
        val snapshot = snapshot()
        val encoded = JsonObject().apply {
            addProperty(JSON_VERSION, SERIALIZATION_VERSION)
            addProperty(JSON_DEVICE_TOKEN, credentials.deviceToken)
            addProperty(JSON_INSTANCE_ID, credentials.instanceId)
            addProperty(JSON_DEVICE_NAME, credentials.deviceName)
            addProperty(JSON_CREATED_AT, credentials.createdAt)
            addProperty(JSON_GATEWAY_HTTP_BASE, credentials.gatewayHttpBase.toString())
        }.toString()
        val committed = removeLegacyCredentialKeys(
            preferences.edit().putString(KEY_CREDENTIAL_BLOB, encoded),
        ).commit()
        if (!committed) {
            restore(snapshot)
            throw AlayaStorageException()
        }
    }

    private fun readLegacyCredentials(): AlayaCredentials? {
        val token = preferences.getString(KEY_DEVICE_TOKEN)?.takeIf(String::isNotBlank) ?: return null
        val instanceId = preferences.getString(KEY_INSTANCE_ID)?.takeIf(String::isNotBlank) ?: return null
        val deviceName = preferences.getString(KEY_DEVICE_NAME)?.takeIf(String::isNotBlank) ?: return null
        val gateway = preferences.getString(KEY_GATEWAY_BASE)?.toHttpUrlOrNull() ?: return null
        if (!preferences.contains(KEY_CREATED_AT)) return null
        return AlayaCredentials(
            deviceToken = token,
            instanceId = instanceId,
            deviceName = deviceName,
            createdAt = preferences.getLong(KEY_CREATED_AT, 0),
            gatewayHttpBase = gateway,
        )
    }

    private fun decodeCredentials(encoded: String): AlayaCredentials? {
        val parsed = runCatching { JsonParser.parseString(encoded) }
            .getOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?: return null
        val version = parsed.intValue(JSON_VERSION) ?: return null
        val deviceToken = parsed.requiredString(JSON_DEVICE_TOKEN) ?: return null
        val instanceId = parsed.requiredString(JSON_INSTANCE_ID) ?: return null
        val deviceName = parsed.requiredString(JSON_DEVICE_NAME) ?: return null
        val createdAt = parsed.longValue(JSON_CREATED_AT) ?: return null
        val gatewayHttpBase = parsed.requiredString(JSON_GATEWAY_HTTP_BASE) ?: return null
        if (
            version != SERIALIZATION_VERSION
        ) {
            return null
        }
        val gateway = gatewayHttpBase.toHttpUrlOrNull() ?: return null
        return AlayaCredentials(
            deviceToken = deviceToken,
            instanceId = instanceId,
            deviceName = deviceName,
            createdAt = createdAt,
            gatewayHttpBase = gateway,
        )
    }

    private fun JsonObject.requiredString(name: String): String? = runCatching { get(name)?.asString }
        .getOrNull()
        ?.takeIf(String::isNotBlank)

    private fun JsonObject.intValue(name: String): Int? = runCatching { get(name)?.asInt }.getOrNull()

    private fun JsonObject.longValue(name: String): Long? = runCatching { get(name)?.asLong }.getOrNull()

    private fun snapshot(): CredentialSnapshot = CredentialSnapshot(
        credentialBlob = preferences.getString(KEY_CREDENTIAL_BLOB),
        deviceToken = preferences.getString(KEY_DEVICE_TOKEN),
        instanceId = preferences.getString(KEY_INSTANCE_ID),
        deviceName = preferences.getString(KEY_DEVICE_NAME),
        hasCreatedAt = preferences.contains(KEY_CREATED_AT),
        createdAt = preferences.getLong(KEY_CREATED_AT, 0),
        gatewayHttpBase = preferences.getString(KEY_GATEWAY_BASE),
    )

    private fun restore(snapshot: CredentialSnapshot) {
        val editor = preferences.edit()
            .restoreString(KEY_CREDENTIAL_BLOB, snapshot.credentialBlob)
            .restoreString(KEY_DEVICE_TOKEN, snapshot.deviceToken)
            .restoreString(KEY_INSTANCE_ID, snapshot.instanceId)
            .restoreString(KEY_DEVICE_NAME, snapshot.deviceName)
            .restoreString(KEY_GATEWAY_BASE, snapshot.gatewayHttpBase)
        if (snapshot.hasCreatedAt) {
            editor.putLong(KEY_CREATED_AT, snapshot.createdAt)
        } else {
            editor.remove(KEY_CREATED_AT)
        }
        // SharedPreferences.apply updates the process-visible map before returning. The failed
        // commit left the durable value unchanged, so restoring the snapshot repairs all current
        // consumers immediately without depending on a second commit result.
        editor.apply()
    }

    private fun AlayaCredentialPreferences.Editor.restoreString(
        key: String,
        value: String?,
    ): AlayaCredentialPreferences.Editor = if (value == null) remove(key) else putString(key, value)

    private fun removeCredentialKeys(
        editor: AlayaCredentialPreferences.Editor,
    ): AlayaCredentialPreferences.Editor = removeLegacyCredentialKeys(
        editor.remove(KEY_CREDENTIAL_BLOB),
    )

    private fun removeLegacyCredentialKeys(
        editor: AlayaCredentialPreferences.Editor,
    ): AlayaCredentialPreferences.Editor = editor
        .remove(KEY_DEVICE_TOKEN)
        .remove(KEY_INSTANCE_ID)
        .remove(KEY_DEVICE_NAME)
        .remove(KEY_CREATED_AT)
        .remove(KEY_GATEWAY_BASE)

    private data class CredentialSnapshot(
        val credentialBlob: String?,
        val deviceToken: String?,
        val instanceId: String?,
        val deviceName: String?,
        val hasCreatedAt: Boolean,
        val createdAt: Long,
        val gatewayHttpBase: String?,
    )

    private companion object {
        const val SERIALIZATION_VERSION = 1
        const val KEY_CREDENTIAL_BLOB = "credential_blob"
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_INSTANCE_ID = "instance_id"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_CREATED_AT = "created_at"
        const val KEY_GATEWAY_BASE = "gateway_base"
        const val JSON_VERSION = "version"
        const val JSON_DEVICE_TOKEN = "device_token"
        const val JSON_INSTANCE_ID = "instance_id"
        const val JSON_DEVICE_NAME = "device_name"
        const val JSON_CREATED_AT = "created_at"
        const val JSON_GATEWAY_HTTP_BASE = "gateway_http_base"
    }
}
