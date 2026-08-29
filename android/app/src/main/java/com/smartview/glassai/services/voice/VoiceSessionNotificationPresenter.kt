package com.smartview.glassai.services.voice

interface VoiceSessionDisplay {
    fun onDelta(text: String)
    fun onCompleted(text: String)
    fun clear()
}

internal object NoopVoiceSessionDisplay : VoiceSessionDisplay {
    override fun onDelta(text: String) = Unit
    override fun onCompleted(text: String) = Unit
    override fun clear() = Unit
}

class VoiceSessionNotificationPresenter(
    private val nowMs: () -> Long,
    private val publish: (String?) -> Unit,
    private val minPublishIntervalMs: Long = 250L,
    private val maxCharacters: Int = 120,
) : VoiceSessionDisplay {
    private val lock = Any()
    private val response = StringBuilder()
    private var lastPublishedAtMs: Long? = null

    init {
        require(minPublishIntervalMs >= 0L) { "minPublishIntervalMs must not be negative" }
        require(maxCharacters > 0) { "maxCharacters must be positive" }
    }

    override fun onDelta(text: String) = synchronized(lock) {
        response.append(text)
        val now = nowMs()
        val last = lastPublishedAtMs
        if (last == null || now - last >= minPublishIntervalMs) publishCurrent(now)
    }

    override fun onCompleted(text: String) = synchronized(lock) {
        if (text.isNotBlank()) {
            response.clear()
            response.append(text)
        }
        publishCurrent(nowMs())
    }

    override fun clear() = synchronized(lock) {
        response.clear()
        lastPublishedAtMs = null
        publish(null)
    }

    private fun publishCurrent(now: Long) {
        val safeText = sanitizeAlayaTrackingSummary(response.toString(), Int.MAX_VALUE)
            .takeLast(maxCharacters)
            .takeIf(String::isNotBlank)
        if (safeText != null) {
            publish(safeText)
            lastPublishedAtMs = now
        }
    }
}
