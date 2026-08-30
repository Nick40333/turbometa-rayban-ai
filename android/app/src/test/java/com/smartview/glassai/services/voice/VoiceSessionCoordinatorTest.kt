package com.smartview.glassai.services.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionCoordinatorTest {
    @Test
    fun `unknown command enters Alaya dialog`() {
        val subject = VoiceSessionCoordinator()

        subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))
        val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("天气如何", null))

        assertEquals(VoiceSessionState.ALAYA_DIALOG_RESPONDING, subject.state)
        assertTrue(effects.contains(VoiceSessionEffect.SendToAlaya("s1", "天气如何")))
    }

    @Test
    fun `shortcut executes locally`() {
        val subject = readyCoordinator("s1")

        val effects = subject.onEvent(
            VoiceSessionEvent.CommandRecognized("拍照识别", VoiceActionId.QUICK_VISION),
        )

        assertEquals(VoiceSessionState.EXECUTING_SHORTCUT, subject.state)
        assertTrue(effects.contains(VoiceSessionEffect.ExecuteShortcut("s1", VoiceActionId.QUICK_VISION)))
    }

    @Test
    fun `utterance and reply completion reset thirty second timeout`() {
        val subject = readyCoordinator("s1")

        val utteranceEffects = subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))
        assertEquals(
            listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.ScheduleTimeout(30_000)),
            utteranceEffects.takeLast(2),
        )

        val replyEffects = subject.onEvent(VoiceSessionEvent.AlayaReplyCompleted("你好"))
        assertEquals(
            listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.ScheduleTimeout(30_000)),
            replyEffects.takeLast(2),
        )
    }

    @Test
    fun `exit words end the session without calling Alaya`() {
        val subject = readyCoordinator("s1")

        val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("结束", null))

        assertEquals(listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession), effects)
        assertEquals(VoiceSessionState.ENDING, subject.state)
        assertFalse(effects.any { it is VoiceSessionEffect.SendToAlaya })
    }

    @Test
    fun `punctuated wake prefixed exit words use shared normalization`() {
        val subject = readyCoordinator("s1")

        val effects = subject.onEvent(VoiceSessionEvent.CommandRecognized("小乐，退出！", null))

        assertEquals(listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession), effects)
        assertFalse(effects.any { it is VoiceSessionEffect.SendToAlaya })
    }

    @Test
    fun `a second wake outside idle is ignored`() {
        val subject = VoiceSessionCoordinator()

        subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))

        assertTrue(subject.onEvent(VoiceSessionEvent.WakeAccepted("s2")).isEmpty())
        assertEquals(VoiceSessionState.CONNECTING_ALAYA, subject.state)
    }

    @Test
    fun `reply completion waits for TTS before listening again`() {
        val subject = readyCoordinator("s1")
        subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))

        subject.onEvent(VoiceSessionEvent.AlayaReplyCompleted("你好"))

        assertEquals(
            listOf(VoiceSessionEffect.StartCommandCapture("s1")),
            subject.onEvent(VoiceSessionEvent.TtsCompleted),
        )
        assertEquals(VoiceSessionState.ALAYA_DIALOG_LISTENING, subject.state)
    }

    @Test
    fun `typed conversation failure ends without coordinator resend`() {
        val subject = readyCoordinator("s1")
        subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))

        val effects = subject.onEvent(VoiceSessionEvent.AlayaReplyFailed)

        assertFalse(effects.any { it is VoiceSessionEffect.ConnectToAlaya })
        assertFalse(effects.any { it is VoiceSessionEffect.SendToAlaya })
        assertEquals(VoiceSessionState.ENDING, subject.state)
    }

    @Test
    fun `gateway failure still allows local shortcut commands`() {
        val subject = VoiceSessionCoordinator()

        subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))
        subject.onEvent(VoiceSessionEvent.GatewayFailed)
        val effects = subject.onEvent(
            VoiceSessionEvent.CommandRecognized("拍照识别", VoiceActionId.QUICK_VISION),
        )

        assertEquals(VoiceSessionState.EXECUTING_SHORTCUT, subject.state)
        assertTrue(effects.contains(VoiceSessionEffect.ExecuteShortcut("s1", VoiceActionId.QUICK_VISION)))
    }

    @Test
    fun `timeout ends then cleanup returns to idle`() {
        val subject = readyCoordinator("s1")

        assertEquals(
            listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession),
            subject.onEvent(VoiceSessionEvent.TimeoutElapsed),
        )
        assertEquals(VoiceSessionState.ENDING, subject.state)

        assertTrue(subject.onEvent(VoiceSessionEvent.CleanupCompleted).isEmpty())
        assertEquals(VoiceSessionState.IDLE, subject.state)
    }

    @Test
    fun `command received while connecting is sent only once when gateway becomes ready`() {
        val subject = VoiceSessionCoordinator()

        subject.onEvent(VoiceSessionEvent.WakeAccepted("s1"))
        val commandEffects = subject.onEvent(VoiceSessionEvent.CommandRecognized("天气如何", null))
        val readyEffects = subject.onEvent(VoiceSessionEvent.GatewayReady)

        assertEquals(
            1,
            (commandEffects + readyEffects).count {
                it == VoiceSessionEffect.SendToAlaya("s1", "天气如何")
            },
        )
    }

    @Test
    fun `stale TTS completion is ignored while waiting for Alaya reply`() {
        val subject = readyCoordinator("s1")
        subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))

        assertTrue(subject.onEvent(VoiceSessionEvent.TtsCompleted).isEmpty())
        assertEquals(VoiceSessionState.ALAYA_DIALOG_RESPONDING, subject.state)
    }

    @Test
    fun `reply and failure events are ignored while waiting for TTS completion`() {
        val subject = readyCoordinator("s1")
        subject.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))
        subject.onEvent(VoiceSessionEvent.AlayaReplyCompleted("第一条回复"))

        assertTrue(subject.onEvent(VoiceSessionEvent.AlayaReplyCompleted("重复回复")).isEmpty())
        assertTrue(subject.onEvent(VoiceSessionEvent.AlayaReplyFailed).isEmpty())
        assertTrue(subject.onEvent(VoiceSessionEvent.GatewayFailed).isEmpty())
    }

    @Test
    fun `unlock executes the retained shortcut and action completion ends session`() {
        val subject = readyCoordinator("s1")
        subject.onEvent(VoiceSessionEvent.CommandRecognized("拍照识别", VoiceActionId.QUICK_VISION))

        subject.onEvent(VoiceSessionEvent.UnlockRequired)

        assertEquals(VoiceSessionState.WAITING_FOR_UNLOCK, subject.state)
        assertEquals(
            listOf(VoiceSessionEffect.ExecuteShortcut("s1", VoiceActionId.QUICK_VISION)),
            subject.onEvent(VoiceSessionEvent.UnlockGranted),
        )
        assertEquals(VoiceSessionState.EXECUTING_SHORTCUT, subject.state)
        assertEquals(
            listOf(VoiceSessionEffect.CancelTimeout, VoiceSessionEffect.EndSession),
            subject.onEvent(VoiceSessionEvent.ActionCompleted),
        )
        assertEquals(VoiceSessionState.ENDING, subject.state)
    }

    @Test
    fun `every terminal trigger can complete cleanup back to idle`() {
        val exits = listOf(
            readyCoordinator("exit").also {
                it.onEvent(VoiceSessionEvent.CommandRecognized("退出", null))
            },
            readyCoordinator("action").also {
                it.onEvent(VoiceSessionEvent.CommandRecognized("拍照识别", VoiceActionId.QUICK_VISION))
                it.onEvent(VoiceSessionEvent.ActionCompleted)
            },
            readyCoordinator("failure").also {
                it.onEvent(VoiceSessionEvent.CommandRecognized("你好", null))
                it.onEvent(VoiceSessionEvent.AlayaReplyFailed)
            },
        )

        exits.forEach { subject ->
            assertEquals(VoiceSessionState.ENDING, subject.state)
            subject.onEvent(VoiceSessionEvent.CleanupCompleted)
            assertEquals(VoiceSessionState.IDLE, subject.state)
        }
    }

    private fun readyCoordinator(sessionId: String): VoiceSessionCoordinator = VoiceSessionCoordinator().also {
        it.onEvent(VoiceSessionEvent.WakeAccepted(sessionId))
        it.onEvent(VoiceSessionEvent.GatewayReady)
    }
}
