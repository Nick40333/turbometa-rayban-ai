package com.smartview.glassai.services.wakeword

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordSettingsStateTest {

    @Test
    fun `desired enablement is not displayed as active until the service reports listening`() {
        val starting = WakeWordSettingsState(
            desiredEnabled = true,
            actualStatus = WakeWordListeningStatus.STARTING,
        )

        assertTrue(starting.desiredEnabled)
        assertFalse(starting.isActivelyListening)

        val listening = starting.withActualStatus(WakeWordListeningStatus.LISTENING)
        assertTrue(listening.isActivelyListening)

        val stopped = listening.withActualStatus(WakeWordListeningStatus.STOPPED)
        assertTrue(stopped.desiredEnabled)
        assertFalse(stopped.isActivelyListening)

        val pausedForLiveAi = listening.withActualStatus(WakeWordListeningStatus.PAUSED_FOR_LIVE_AI)
        assertTrue(pausedForLiveAi.desiredEnabled)
        assertFalse(pausedForLiveAi.isActivelyListening)
    }

    @Test
    fun `legacy credential migration clears the old preferences only once`() {
        var clearCalls = 0
        var markCompleteCalls = 0

        migrateLegacyWakeWordPreferences(
            isMigrationComplete = false,
            clearLegacyPreferences = { clearCalls++ },
            markMigrationComplete = { markCompleteCalls++ },
        )
        migrateLegacyWakeWordPreferences(
            isMigrationComplete = true,
            clearLegacyPreferences = { clearCalls++ },
            markMigrationComplete = { markCompleteCalls++ },
        )

        assertEquals(1, clearCalls)
        assertEquals(1, markCompleteCalls)
    }

    @Test
    fun `process start clears stale actual listening status but preserves the desired setting`() {
        val stale = WakeWordSettingsState(
            desiredEnabled = true,
            actualStatus = WakeWordListeningStatus.LISTENING,
        )

        val reconciled = stale.reconciledForProcessStart()

        assertTrue(reconciled.desiredEnabled)
        assertEquals(WakeWordListeningStatus.STOPPED, reconciled.actualStatus)
        assertFalse(reconciled.isActivelyListening)
    }
}
