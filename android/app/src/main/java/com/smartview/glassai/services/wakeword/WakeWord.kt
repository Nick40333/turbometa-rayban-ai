package com.smartview.glassai.services.wakeword

enum class WakeWord {
    XIAO_LE;

    companion object {
        fun fromEngineResult(raw: String): WakeWord? =
            entries.firstOrNull { it.name == raw.trim() }
    }
}
