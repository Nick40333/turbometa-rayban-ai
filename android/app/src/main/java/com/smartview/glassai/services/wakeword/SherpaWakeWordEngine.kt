package com.smartview.glassai.services.wakeword

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig

class SherpaWakeWordEngine(
    assets: AssetManager,
    config: SherpaWakeWordConfig = SherpaWakeWordConfig.DEFAULT,
) : WakeWordEngine {
    private val spotter = KeywordSpotter(
        assets,
        KeywordSpotterConfig(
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
            maxActivePaths = config.maxActivePaths,
            keywordsScore = config.keywordsScore,
            keywordsThreshold = config.keywordsThreshold,
            numTrailingBlanks = 2,
        ),
    )
    private val stream = spotter.createStream()
    private var closed = false

    init {
        Log.i(
            TAG,
            "Wake word engine initialized score=${config.keywordsScore}, " +
                "threshold=${config.keywordsThreshold}, maxActivePaths=${config.maxActivePaths}",
        )
    }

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
    }
}
