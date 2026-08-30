package com.smartview.glassai.diagnostics

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlassesMicProbeStateTest {
    @Test
    fun `probe rejects a non bluetooth SCO input`() {
        val state = GlassesMicProbeState(startedAtMillis = 0)

        state.onInputRoute(AudioDeviceInfo.TYPE_BUILTIN_MIC)

        assertTrue(state.isAborted)
        assertFalse(state.report(nowMillis = TEN_MINUTES).passed)
    }

    @Test
    fun `probe aborts when input changes after SCO selection`() {
        val state = GlassesMicProbeState(startedAtMillis = 0)
        state.onInputRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)

        state.onInputRoute(AudioDeviceInfo.TYPE_BUILTIN_MIC)

        assertTrue(state.isAborted)
        assertTrue(state.report(TEN_MINUTES).unexpectedInputChanges == 1)
    }

    @Test
    fun `critical camera stream failure prevents passing`() {
        val state = passingState()

        state.recordCriticalStreamFailure()

        assertFalse(state.report(TEN_MINUTES).passed)
    }

    @Test
    fun `probe passes only after duration wake and camera thresholds`() {
        val state = passingState()

        assertFalse(state.report(TEN_MINUTES - 1).passed)
        assertTrue(state.report(TEN_MINUTES).passed)
    }

    private fun passingState(): GlassesMicProbeState = GlassesMicProbeState(0).apply {
        onInputRoute(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        repeat(9) { recordWakeAttempt(success = true) }
        recordWakeAttempt(success = false)
        repeat(10) { recordCameraAttempt(success = true) }
    }

    private companion object {
        const val TEN_MINUTES = 10 * 60 * 1_000L
    }
}
