package com.adhdcompanion.focus.tts

import java.io.File

/**
 * Isolated backend interface for offline Sherpa-ONNX (`sonnx`) synthesis.
 *
 * When `app/libs/sherpa-onnx*.aar` is absent, [NoOpSherpaTtsBackend] is used so the
 * project compiles and runs with zero hard references to `com.k2fsa.sherpa.onnx.*`.
 */
interface SherpaTtsBackend {
    val isRuntimeLinked: Boolean
    fun synthesize(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        lexiconFile: File?,
        text: String,
        isCancelled: () -> Boolean
    ): SherpaSynthesizedAudio?
    fun cancelActiveSynthesis()
}

data class SherpaSynthesizedAudio(
    val samples: FloatArray,
    val sampleRate: Int
)

object NoOpSherpaTtsBackend : SherpaTtsBackend {
    override val isRuntimeLinked: Boolean = false

    override fun synthesize(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        lexiconFile: File?,
        text: String,
        isCancelled: () -> Boolean
    ): SherpaSynthesizedAudio? = null

    override fun cancelActiveSynthesis() = Unit
}
