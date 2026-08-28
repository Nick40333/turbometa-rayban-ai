package com.smartview.glassai.services.wakeword

interface WakeWordEngine : AutoCloseable {
    fun accept(samples: FloatArray): WakeWord?

    override fun close()
}
