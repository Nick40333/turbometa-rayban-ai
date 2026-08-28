package com.smartview.glassai.services.wakeword

enum class WakeWord {
    LAKE,
    XIAO_LE,
    ALAYA;

    companion object {
        fun fromEngineResult(raw: String): WakeWord? =
            entries.firstOrNull { it.name == raw.trim() }
    }
}
