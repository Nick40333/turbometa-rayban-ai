package com.smartview.glassai.alaya

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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

    override fun credentials(): AlayaCredentials? {
        val token = preferences.getString(KEY_DEVICE_TOKEN, null)?.takeIf(String::isNotBlank) ?: return null
        val instanceId = preferences.getString(KEY_INSTANCE_ID, null)?.takeIf(String::isNotBlank) ?: return null
        val deviceName = preferences.getString(KEY_DEVICE_NAME, null)?.takeIf(String::isNotBlank) ?: return null
        val gateway = preferences.getString(KEY_GATEWAY_BASE, null)?.toHttpUrlOrNull() ?: return null
        if (!preferences.contains(KEY_CREATED_AT)) return null
        return AlayaCredentials(
            deviceToken = token,
            instanceId = instanceId,
            deviceName = deviceName,
            createdAt = preferences.getLong(KEY_CREATED_AT, 0),
            gatewayHttpBase = gateway,
        )
    }

    override fun save(credentials: AlayaCredentials) {
        requireAlayaStorageCommit(preferences.edit()
            .putString(KEY_DEVICE_TOKEN, credentials.deviceToken)
            .putString(KEY_INSTANCE_ID, credentials.instanceId)
            .putString(KEY_DEVICE_NAME, credentials.deviceName)
            .putLong(KEY_CREATED_AT, credentials.createdAt)
            .putString(KEY_GATEWAY_BASE, credentials.gatewayHttpBase.toString())
            // Pairing credentials must survive an immediate process stop. Using apply() here
            // can leave only the encrypted keysets on disk while losing the actual binding.
            .commit())
    }

    override fun clear() {
        requireAlayaStorageCommit(preferences.edit()
            .remove(KEY_DEVICE_TOKEN)
            .remove(KEY_INSTANCE_ID)
            .remove(KEY_DEVICE_NAME)
            .remove(KEY_CREATED_AT)
            .remove(KEY_GATEWAY_BASE)
            .commit())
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
        const val KEY_DEVICE_TOKEN = "device_token"
        const val KEY_INSTANCE_ID = "instance_id"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_CREATED_AT = "created_at"
        const val KEY_GATEWAY_BASE = "gateway_base"
        const val KEY_MODE = "vision_mode"
        const val KEY_FALLBACK_ENABLED = "fallback_enabled"
    }
}
