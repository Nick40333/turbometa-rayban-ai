package com.smartview.glassai.services.voice

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface VoiceShortcutStore {
    fun observe(): Flow<List<VoiceShortcut>>

    suspend fun save(phrase: String, action: VoiceActionId)

    suspend fun delete(phrase: String)
}

internal object VoiceShortcutCodec {
    private data class StoredShortcut(val phrase: String, val actionId: String)

    private val gson = Gson()

    fun encode(shortcut: VoiceShortcut): String {
        val phrase = normalizeVoicePhrase(shortcut.phrase)
        require(phrase.isNotBlank()) { "Voice shortcut phrase cannot be blank" }
        return gson.toJson(StoredShortcut(phrase, shortcut.action.name))
    }

    fun decodeOrNull(value: String): VoiceShortcut? = runCatching {
        val stored = gson.fromJson(value, StoredShortcut::class.java) ?: return null
        val phrase = normalizeVoicePhrase(stored.phrase)
        if (phrase.isBlank()) return null
        VoiceShortcut(phrase, VoiceActionId.valueOf(stored.actionId))
    }.getOrNull()
}

private val Context.voiceShortcutDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "voice_shortcuts",
)

class DataStoreVoiceShortcutStore(context: Context) : VoiceShortcutStore {
    private val dataStore = context.applicationContext.voiceShortcutDataStore

    override fun observe(): Flow<List<VoiceShortcut>> = dataStore.data.map { preferences ->
        preferences[VOICE_SHORTCUTS_KEY]
            .orEmpty()
            .mapNotNull(VoiceShortcutCodec::decodeOrNull)
            .sortedBy(VoiceShortcut::phrase)
    }

    override suspend fun save(phrase: String, action: VoiceActionId) {
        val shortcut = VoiceShortcut(normalizeVoicePhrase(phrase), action)
        val encoded = VoiceShortcutCodec.encode(shortcut)
        dataStore.edit { preferences ->
            val updated = preferences[VOICE_SHORTCUTS_KEY]
                .orEmpty()
                .filterNot { stored ->
                    VoiceShortcutCodec.decodeOrNull(stored)?.phrase == shortcut.phrase
                }
                .toMutableSet()
            updated += encoded
            preferences[VOICE_SHORTCUTS_KEY] = updated
        }
    }

    override suspend fun delete(phrase: String) {
        val normalizedPhrase = normalizeVoicePhrase(phrase)
        if (normalizedPhrase.isBlank()) return
        dataStore.edit { preferences ->
            preferences[VOICE_SHORTCUTS_KEY] = preferences[VOICE_SHORTCUTS_KEY]
                .orEmpty()
                .filterNot { stored ->
                    VoiceShortcutCodec.decodeOrNull(stored)?.phrase == normalizedPhrase
                }
                .toSet()
        }
    }

    private companion object {
        val VOICE_SHORTCUTS_KEY = stringSetPreferencesKey("voice_shortcuts")
    }
}
