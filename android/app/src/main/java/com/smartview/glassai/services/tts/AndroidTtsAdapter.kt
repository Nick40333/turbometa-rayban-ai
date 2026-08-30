package com.smartview.glassai.services.tts

import android.content.Context
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class AndroidTtsEngineFactory(
    private val context: Context,
) : TtsEngineFactory {
    override fun create(requestedPackage: String, onInit: (Int) -> Unit): TtsEngine =
        AndroidTtsEngine(TextToSpeech(context, onInit, requestedPackage))
}

private class AndroidTtsEngine(
    private val textToSpeech: TextToSpeech,
) : TtsEngine {
    // Android exposes no public current-engine identity for this explicit instance.
    // Do not substitute the user-configured default engine: it is not the active engine.
    override val currentEngine: String?
        get() = null

    override var utteranceListener: TtsUtteranceListener? = null
        set(value) {
            field = value
            if (value == null) {
                textToSpeech.setOnUtteranceProgressListener(null)
                return
            }
            textToSpeech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit

                override fun onDone(utteranceId: String?) {
                    utteranceId?.let(value::onDone)
                }

                override fun onError(utteranceId: String?) {
                    utteranceId?.let(value::onError)
                }
            })
        }

    override fun setLanguage(locale: Locale): Int = textToSpeech.setLanguage(locale)

    override fun setSpeechRate(rate: Float) {
        textToSpeech.setSpeechRate(rate)
    }

    override fun speak(text: String, utteranceId: String): Int =
        textToSpeech.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)

    override fun stop() {
        textToSpeech.stop()
    }

    override fun shutdown() {
        textToSpeech.shutdown()
    }
}

class HandlerTtsScheduler(
    private val handler: Handler,
) : TtsScheduler {
    override fun schedule(delayMs: Long, action: () -> Unit): TtsScheduledTask {
        val runnable = Runnable(action)
        handler.postDelayed(runnable, delayMs)
        return object : TtsScheduledTask {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}
