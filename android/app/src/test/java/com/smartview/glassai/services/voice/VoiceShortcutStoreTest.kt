package com.smartview.glassai.services.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class VoiceShortcutStoreTest {
    @Test
    fun `codec rejects blank phrase and round trips safe action`() {
        assertThrows(IllegalArgumentException::class.java) {
            VoiceShortcutCodec.encode(VoiceShortcut("  ", VoiceActionId.LIVE_AI))
        }

        val value = VoiceShortcut("看直播", VoiceActionId.LIVE_STREAM)
        assertEquals(value, VoiceShortcutCodec.decodeOrNull(VoiceShortcutCodec.encode(value)))
    }

    @Test
    fun `decode rejects unknown action id`() {
        assertNull(VoiceShortcutCodec.decodeOrNull("打开工具|RUN_ARBITRARY_INTENT"))
    }
}
