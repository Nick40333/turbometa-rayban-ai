package com.smartview.glassai.services.wakeword

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

class SherpaWakeWordEngine(assets: AssetManager) : WakeWordEngine {
    private val spotter = KeywordSpotter(assets, config)
    private val stream = spotter.createStream()
    private var closed = false

    override fun accept(samples: FloatArray): WakeWord? {
        check(!closed) { "Wake word engine is closed" }

        stream.acceptWaveform(samples, SAMPLE_RATE)
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            val keyword = spotter.getResult(stream).keyword
            if (keyword.isNotBlank()) {
                spotter.reset(stream)
                return WakeWord.fromEngineResult(keyword)?.also { wakeWord ->
                    Log.i(TAG, "Wake word detected label=${wakeWord.name}")
                }
            }
        }

        return null
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            stream.release()
        } finally {
            spotter.release()
        }
    }

    private companion object {
        const val TAG = "SherpaWakeWordEngine"
        const val SAMPLE_RATE = 16_000

        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "kws-zh-en/encoder.int8.onnx",
                    decoder = "kws-zh-en/decoder.onnx",
                    joiner = "kws-zh-en/joiner.int8.onnx",
                ),
                tokens = "kws-zh-en/tokens.txt",
                numThreads = 1,
                modelType = "zipformer2",
            ),
            keywordsFile = "kws-zh-en/keywords.txt",
            maxActivePaths = 4,
            keywordsScore = 1.5f,
            keywordsThreshold = 0.25f,
            numTrailingBlanks = 2,
        )
    }
}
