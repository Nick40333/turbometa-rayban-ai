package com.smartview.glassai.services.voice

enum class VoiceActionId {
    QUICK_VISION,
    LIVE_AI,
    LEAN_EAT,
    WORD_LEARN,
    LIVE_STREAM,
}

data class VoiceShortcut(val phrase: String, val action: VoiceActionId)

private val voicePhrasePunctuation = Regex("[，。！？、,.!?\\s]")

fun normalizeVoicePhrase(value: String): String = value
    .lowercase()
    .replace(voicePhrasePunctuation, "")
    .removePrefix("小乐")
    .removePrefix("请帮我")

class VoiceShortcutRegistry(custom: List<VoiceShortcut>) {
    private val customExact: Map<String, VoiceActionId> = custom
        .asSequence()
        .map { shortcut -> normalizeVoicePhrase(shortcut.phrase) to shortcut.action }
        .filter { (phrase, _) -> phrase.isNotBlank() }
        .toMap()

    fun resolve(utterance: String): VoiceActionId? {
        val phrase = normalizeVoicePhrase(utterance)
        return builtInExact[phrase]
            ?: customExact[phrase]
            ?: builtInSynonyms[phrase]
    }

    private companion object {
        val builtInExact: Map<String, VoiceActionId> = mapOf(
            "拍照识别" to VoiceActionId.QUICK_VISION,
            "实时对话" to VoiceActionId.LIVE_AI,
            "食物记录" to VoiceActionId.LEAN_EAT,
            "单词学习" to VoiceActionId.WORD_LEARN,
            "直播" to VoiceActionId.LIVE_STREAM,
        )

        val builtInSynonyms: Map<String, VoiceActionId> = mapOf(
            "识图" to VoiceActionId.QUICK_VISION,
            "看看这是什么" to VoiceActionId.QUICK_VISION,
            "打开实时对话" to VoiceActionId.LIVE_AI,
            "记录食物" to VoiceActionId.LEAN_EAT,
            "学习单词" to VoiceActionId.WORD_LEARN,
            "开始直播" to VoiceActionId.LIVE_STREAM,
        )
    }
}
