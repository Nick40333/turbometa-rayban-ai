package com.smartview.glassai.services.voice

import android.content.Context
import java.util.UUID

internal fun interface VoiceCommandTombstoneStore {
    fun markIfNew(commandId: String): Boolean
}

internal class BoundedVoiceCommandTombstoneStore(
    private val readIds: () -> List<String>,
    private val writeIds: (List<String>) -> Unit,
    private val capacity: Int = DEFAULT_TOMBSTONE_CAPACITY,
) : VoiceCommandTombstoneStore {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    override fun markIfNew(commandId: String): Boolean = synchronized(TOMBSTONE_LOCK) {
        val current = readIds()
        if (commandId in current) return@synchronized false
        writeIds((current + commandId).takeLast(capacity))
        true
    }

    private companion object {
        const val DEFAULT_TOMBSTONE_CAPACITY = 100
        val TOMBSTONE_LOCK = Any()
    }
}

internal class SharedPreferencesVoiceCommandTombstoneStore(
    context: Context,
) : VoiceCommandTombstoneStore {
    private val preferences = context.applicationContext.getSharedPreferences(
        TOMBSTONE_PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )
    private val delegate = BoundedVoiceCommandTombstoneStore(
        readIds = {
            preferences.getString(TOMBSTONE_IDS_KEY, null)
                ?.split(TOMBSTONE_SEPARATOR)
                ?.filter(String::isNotBlank)
                .orEmpty()
        },
        writeIds = { ids ->
            check(preferences.edit().putString(TOMBSTONE_IDS_KEY, ids.joinToString(TOMBSTONE_SEPARATOR)).commit()) {
                "Unable to persist voice command tombstone"
            }
        },
    )

    override fun markIfNew(commandId: String): Boolean = delegate.markIfNew(commandId)

    private companion object {
        const val TOMBSTONE_PREFERENCES_NAME = "voice_action_command_tombstones"
        const val TOMBSTONE_IDS_KEY = "recent_command_ids_v1"
        const val TOMBSTONE_SEPARATOR = ","
    }
}

internal class VoiceActionIntentIngestor(
    private val tombstones: VoiceCommandTombstoneStore,
    private val matchesPending: (VoiceActionId, String) -> Boolean = { _, _ -> true },
    private val accept: (VoiceActionId, String) -> Unit,
) {
    fun ingest(
        intentAction: String?,
        actionIdValue: String?,
        commandIdValue: String?,
        markConsumed: () -> Unit,
    ): Boolean {
        if (intentAction != ACTION_EXECUTE_VOICE_ACTION) return false
        val action = parseVoiceActionId(actionIdValue) ?: return false
        val commandId = commandIdValue?.takeIf(::isValidVoiceCommandId) ?: return false
        if (!matchesPending(action, commandId)) return false
        val firstReceipt = tombstones.markIfNew(commandId)
        markConsumed()
        if (!firstReceipt) return false
        accept(action, commandId)
        return true
    }
}

internal fun isValidVoiceCommandId(value: String): Boolean = runCatching {
    UUID.fromString(value).toString() == value.lowercase()
}.getOrDefault(false)
