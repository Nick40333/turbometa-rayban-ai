package com.smartview.glassai.services.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VoiceShortcutRegistryTest {
    @Test
    fun `built-ins route to safe actions`() {
        val registry = VoiceShortcutRegistry(emptyList())
        assertEquals(VoiceActionId.QUICK_VISION, registry.resolve("小乐，拍照识别。"))
        assertEquals(VoiceActionId.LIVE_AI, registry.resolve("打开实时对话"))
        assertEquals(VoiceActionId.LEAN_EAT, registry.resolve("记录食物"))
        assertEquals(VoiceActionId.WORD_LEARN, registry.resolve("学习单词"))
        assertEquals(VoiceActionId.LIVE_STREAM, registry.resolve("开始直播"))
    }

    @Test
    fun `unknown phrase stays unhandled`() {
        assertNull(VoiceShortcutRegistry(emptyList()).resolve("今天上海天气怎么样"))
    }

    @Test
    fun `custom exact phrase cannot override built-in exact phrase`() {
        val custom = listOf(VoiceShortcut("直播", VoiceActionId.LEAN_EAT))
        assertEquals(VoiceActionId.LIVE_STREAM, VoiceShortcutRegistry(custom).resolve("直播"))
    }

    @Test
    fun `custom exact phrase takes precedence over built-in synonym`() {
        val custom = listOf(VoiceShortcut("识图", VoiceActionId.LEAN_EAT))
        assertEquals(VoiceActionId.LEAN_EAT, VoiceShortcutRegistry(custom).resolve("识图"))
    }
}
