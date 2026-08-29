package com.smartview.glassai.services.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSessionNotificationPresenterTest {
    @Test
    fun `deltas are throttled and completed text is bounded and redacted before clear`() {
        var nowMs = 1_000L
        val publications = mutableListOf<String?>()
        val presenter = VoiceSessionNotificationPresenter(
            nowMs = { nowMs },
            publish = publications::add,
            minPublishIntervalMs = 250L,
            maxCharacters = 80,
        )

        presenter.onDelta("你")
        nowMs += 100L
        presenter.onDelta("好 sk-abcdefghijklmnopqrstuvwxyz123456")
        assertEquals(listOf("你"), publications)

        presenter.onCompleted(("回复".repeat(60)) + " Bearer bearer-token-value-123456")

        val completed = requireNotNull(publications.last())
        assertTrue(completed.length <= 80)
        assertFalse(completed.contains("bearer-token-value-123456"))

        presenter.clear()

        assertNull(publications.last())
    }

    @Test
    fun `long streams keep showing the newest bounded suffix`() {
        val publications = mutableListOf<String?>()
        val presenter = VoiceSessionNotificationPresenter(
            nowMs = { 1_000L },
            publish = publications::add,
            minPublishIntervalMs = 0L,
            maxCharacters = 40,
        )
        val latest = "最新内容".repeat(10)

        presenter.onDelta("旧内容".repeat(100))
        presenter.onDelta(latest)

        assertEquals(latest.takeLast(40), publications.last())
    }
}
