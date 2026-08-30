package com.smartview.glassai.services.wakeword

import android.content.Context

internal const val WAKE_WORD_PREFS_NAME = "wake_word_prefs"
internal const val WAKE_WORD_ENABLED_KEY = "wake_word_enabled"
internal const val WAKE_WORD_STATUS_KEY = "wake_word_status"
private const val WAKE_WORD_MIGRATION_COMPLETE_KEY = "legacy_porcupine_preferences_removed"
private const val LEGACY_PORCUPINE_PREFS_NAME = "porcupine_prefs"
private const val LEGACY_PORCUPINE_ACCESS_KEY = "porcupine_access_key"

enum class WakeWordListeningStatus {
    STOPPED,
    STARTING,
    LISTENING,
    PAUSED_FOR_LIVE_AI;

    companion object {
        fun fromStored(value: String?): WakeWordListeningStatus =
            entries.firstOrNull { it.name == value } ?: STOPPED
    }
}

data class WakeWordSettingsState(
    val desiredEnabled: Boolean,
    val actualStatus: WakeWordListeningStatus,
) {
    val isActivelyListening: Boolean
        get() = actualStatus == WakeWordListeningStatus.LISTENING

    fun withActualStatus(status: WakeWordListeningStatus): WakeWordSettingsState =
        copy(actualStatus = status)

    fun reconciledForProcessStart(): WakeWordSettingsState =
        withActualStatus(WakeWordListeningStatus.STOPPED)
}

internal fun migrateLegacyWakeWordPreferences(
    isMigrationComplete: Boolean,
    clearLegacyPreferences: () -> Unit,
    markMigrationComplete: () -> Unit,
) {
    if (isMigrationComplete) return

    clearLegacyPreferences()
    markMigrationComplete()
}

internal fun migrateLegacyWakeWordPreferences(context: Context) {
    val wakeWordPreferences = context.getSharedPreferences(WAKE_WORD_PREFS_NAME, Context.MODE_PRIVATE)
    migrateLegacyWakeWordPreferences(
        isMigrationComplete = wakeWordPreferences.getBoolean(WAKE_WORD_MIGRATION_COMPLETE_KEY, false),
        clearLegacyPreferences = {
            context.getSharedPreferences(LEGACY_PORCUPINE_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(LEGACY_PORCUPINE_ACCESS_KEY)
                .commit()
            context.deleteSharedPreferences(LEGACY_PORCUPINE_PREFS_NAME)
        },
        markMigrationComplete = {
            wakeWordPreferences.edit()
                .putBoolean(WAKE_WORD_MIGRATION_COMPLETE_KEY, true)
                .apply()
        },
    )
}

internal fun reconcileWakeWordStatusForProcessStart(context: Context) {
    val preferences = context.getSharedPreferences(WAKE_WORD_PREFS_NAME, Context.MODE_PRIVATE)
    val reconciledState = WakeWordSettingsState(
        desiredEnabled = preferences.getBoolean(WAKE_WORD_ENABLED_KEY, false),
        actualStatus = WakeWordListeningStatus.fromStored(
            preferences.getString(WAKE_WORD_STATUS_KEY, null),
        ),
    ).reconciledForProcessStart()

    preferences
        .edit()
        .putString(WAKE_WORD_STATUS_KEY, reconciledState.actualStatus.name)
        .apply()
}
