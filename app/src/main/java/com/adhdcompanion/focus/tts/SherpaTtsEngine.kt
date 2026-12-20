package com.adhdcompanion.focus.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.adhdcompanion.focus.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated offline `sonnx` / Sherpa-ONNX TTS engine slot.
 *
 * Design:
 * - Gated cleanly behind `BuildConfig.ENABLE_SHERPA_ONNX` and runtime reflective binding to
 *   `com.k2fsa.sherpa.onnx.OfflineTts`, so GitHub Actions builds succeed cleanly even before
 *   the `sherpa-onnx` AAR or Malayalam/English ONNX model weights are installed.
 * - Looks for external model bundles under `filesDir/tts_models/` (each directory or flat folder
 *   containing `*.onnx` + `tokens.txt`, optionally `data_dir`/espeak-ng-data or `lexicon.txt`).
 *   No unverified weights are bundled inside the APK.
 * - Supports instant cancellation via [stopSpeaking] across synthesis and `AudioTrack` playback.
 */
class SherpaTtsEngine(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cancelFlag = AtomicBoolean(false)
    private val generation = AtomicInteger(0)

    private var activeJob: Job? = null
    private var activeAudioTrack: AudioTrack? = null

    val modelsDir: File
        get() = File(appContext.filesDir, MODELS_DIR_NAME)

    data class SonnxStatus(
        val compiled: Boolean,
        val runtimeLinked: Boolean,
        val modelCount: Int,
        val hasUsableBundle: Boolean,
        val modelsDirPath: String,
        val summary: String
    )

    /**
     * Checks whether the `sonnx` runtime AAR is present in this build.
     */
    fun isRuntimeLibraryPresent(): Boolean {
        return runCatching {
            Class.forName(SHERPA_OFFLINE_TTS_CLASS)
            true
        }.getOrDefault(false)
    }

    /**
     * Lists discovered `.onnx` voice models placed in `filesDir/tts_models/`.
     */
    fun listInstalledModels(): List<File> {
        val root = modelsDir
        if (!root.exists()) return emptyList()
        return root.walkTopDown()
            .maxDepth(3)
            .filter { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
            .sortedBy { it.name.lowercase() }
            .toList()
    }

    /**
     * Returns `true` only when the `sonnx` library is compiled/linked AND a usable
     * `.onnx` + `tokens.txt` model bundle exists under `filesDir/tts_models/`.
     */
    fun isReadyForLanguage(preferMalayalam: Boolean): Boolean {
        if (!BuildConfig.ENABLE_SHERPA_ONNX && !isRuntimeLibraryPresent()) {
            return false
        }
        return findBestModelBundle(preferMalayalam) != null && isRuntimeLibraryPresent()
    }

    fun getStatus(): SonnxStatus {
        val compiled = BuildConfig.ENABLE_SHERPA_ONNX
        val hasLib = isRuntimeLibraryPresent()
        val models = listInstalledModels()
        val usable = findBestModelBundle(preferMalayalam = true) != null
        val summary = when {
            !compiled && !hasLib ->
                "sonnx: not compiled (ENABLE_SHERPA_ONNX=false). Models: ${models.size}."
            compiled && !hasLib ->
                "sonnx: compiled flag ON, AAR stubbed/missing. Models: ${models.size}."
            !usable ->
                "sonnx: compiled & ready; add .onnx + tokens.txt in filesDir/$MODELS_DIR_NAME/ (found ${models.size} .onnx)."
            else ->
                "sonnx: compiled & model ready (${models.size} .onnx in filesDir/$MODELS_DIR_NAME/)."
        }
        return SonnxStatus(
            compiled = compiled,
            runtimeLinked = hasLib,
            modelCount = models.size,
            hasUsableBundle = usable,
            modelsDirPath = modelsDir.absolutePath,
            summary = summary
        )
    }

    fun statusSummary(): String = getStatus().summary

    /**
     * Synthesizes and plays [text] using `sonnx` (`OfflineTts`) when available.
     * Calls [onUnavailable] immediately if the AAR or model files are missing or synthesis fails,
     * so `TtsManager` falls through to Custom HTTP or local Android `TextToSpeech`.
     */
    fun speak(
        text: String,
        preferMalayalam: Boolean,
        onUnavailable: (reason: String) -> Unit,
        onDone: (() -> Unit)? = null
    ) {
        val bundle = findBestModelBundle(preferMalayalam)
        if (!isRuntimeLibraryPresent()) {
            Log.i(TAG, "sonnx unavailable: sherpa-onnx runtime AAR not linked.")
            mainHandler.post { onUnavailable("sherpa-onnx runtime AAR not linked") }
            return
        }
        if (bundle == null) {
            Log.i(TAG, "sonnx unavailable: no .onnx + tokens.txt bundle in ${modelsDir.absolutePath}")
            mainHandler.post { onUnavailable("No ONNX model found in filesDir/$MODELS_DIR_NAME") }
            return
        }

        val myGen = generation.incrementAndGet()
        cancelFlag.set(false)
        stopActivePlaybackOnly()

        activeJob = scope.launch {
            val synthesized = withContext(Dispatchers.IO) {
                synthesizeReflective(bundle, text, myGen)
            }

            if (myGen != generation.get() || cancelFlag.get()) {
                return@launch
            }

            if (synthesized == null) {
                onUnavailable("sonnx synthesis failed for ${bundle.modelFile.name}")
                return@launch
            }

            val played = withContext(Dispatchers.IO) {
                playPcmFloat(synthesized.samples, synthesized.sampleRate, myGen)
            }

            if (myGen != generation.get() || cancelFlag.get()) {
                return@launch
            }

            if (played) {
                onDone?.invoke()
            } else {
                onUnavailable("sonnx AudioTrack playback failed")
            }
        }
    }

    /**
     * Immediately cancels any running `sonnx` synthesis and stops/releases `AudioTrack`.
     */
    fun stopSpeaking() {
        cancelFlag.set(true)
        generation.incrementAndGet()
        stopActivePlaybackOnly()
    }

    private fun stopActivePlaybackOnly() {
        activeJob?.cancel()
        activeJob = null
        val track = activeAudioTrack
        activeAudioTrack = null
        if (track != null) {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.stop()
            }
            runCatching { track.release() }
        }
    }

    private fun findBestModelBundle(preferMalayalam: Boolean): ModelBundle? {
        val models = listInstalledModels()
        if (models.isEmpty()) return null

        val sorted = models.sortedByDescending { file ->
            val name = file.absolutePath.lowercase()
            var score = 0
            if (preferMalayalam && (name.contains("ml") || name.contains("malayalam"))) score += 100
            if (!preferMalayalam && (name.contains("en") || name.contains("english"))) score += 100
            if (File(file.parentFile, "tokens.txt").isFile) score += 50
            score
        }

        for (onnx in sorted) {
            val dir = onnx.parentFile ?: continue
            val tokens = File(dir, "tokens.txt")
            if (tokens.isFile) {
                val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
                val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }
                return ModelBundle(onnx, tokens, dataDir, lexicon)
            }
        }
        return null
    }

    /**
     * Reflectively invokes `com.k2fsa.sherpa.onnx.OfflineTts` when the AAR is linked at build time.
     * Returns `null` safely if API signatures differ or the runtime isn't present.
     */
    private fun synthesizeReflective(bundle: ModelBundle, text: String, myGen: Int): SynthesizedAudio? {
        return runCatching {
            val vitsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
            val modelConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
            val ttsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
            val ttsCls = Class.forName(SHERPA_OFFLINE_TTS_CLASS)

            val vitsConfig = vitsConfigCls.getDeclaredConstructor().newInstance()
            setFieldIfPresent(vitsConfig, "model", bundle.modelFile.absolutePath)
            setFieldIfPresent(vitsConfig, "tokens", bundle.tokensFile.absolutePath)
            bundle.dataDir?.let { setFieldIfPresent(vitsConfig, "dataDir", it.absolutePath) }
            bundle.lexiconFile?.let { setFieldIfPresent(vitsConfig, "lexicon", it.absolutePath) }

            val modelConfig = modelConfigCls.getDeclaredConstructor().newInstance()
            setFieldIfPresent(modelConfig, "vits", vitsConfig)
            setFieldIfPresent(modelConfig, "numThreads", 2) // Tuned for 4GB RAM Redmi Pad SE 4G
            setFieldIfPresent(modelConfig, "debug", false)
            setFieldIfPresent(modelConfig, "provider", "cpu")

            val ttsConfig = ttsConfigCls.getDeclaredConstructor().newInstance()
            setFieldIfPresent(ttsConfig, "model", modelConfig)

            val tts = ttsCls.getConstructor(ttsConfigCls).newInstance(ttsConfig)
            try {
                if (cancelFlag.get() || myGen != generation.get()) return null
                val genMethod = ttsCls.getMethod("generate", String::class.java, Int::class.javaPrimitiveType, Float::class.javaPrimitiveType)
                val audioObj = genMethod.invoke(tts, text, 0, 1.0f) ?: return null
                val samples = readFieldOrGetter(audioObj, "samples", "getSamples") as? FloatArray ?: return null
                val sampleRate = (readFieldOrGetter(audioObj, "sampleRate", "getSampleRate") as? Int) ?: 22050
                if (samples.isEmpty()) return null
                SynthesizedAudio(samples, sampleRate)
            } finally {
                runCatching { ttsCls.getMethod("release").invoke(tts) }
            }
        }.onFailure { err ->
            Log.w(TAG, "sonnx reflective synthesis error: ${err.message}")
        }.getOrNull()
    }

    private fun playPcmFloat(samples: FloatArray, sampleRate: Int, myGen: Int): Boolean {
        val pcm16 = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm16.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "sonnx AudioTrack build failed: ${t.message}")
            return false
        }

        activeAudioTrack = track
        return try {
            track.write(pcm16, 0, pcm16.size)
            track.play()
            val expectedDurationMs = (pcm16.size * 1000L) / sampleRate.coerceAtLeast(1)
            val deadline = System.currentTimeMillis() + expectedDurationMs + 250L
            while (System.currentTimeMillis() < deadline) {
                if (cancelFlag.get() || myGen != generation.get()) {
                    return false
                }
                Thread.sleep(40L)
            }
            true
        } catch (_: InterruptedException) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "sonnx AudioTrack playback failed: ${t.message}")
            false
        } finally {
            if (activeAudioTrack === track) activeAudioTrack = null
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                track.release()
            }
        }
    }

    private fun setFieldIfPresent(target: Any, name: String, value: Any) {
        runCatching {
            val f = target.javaClass.getDeclaredField(name)
            f.isAccessible = true
            f.set(target, value)
        }.onFailure {
            val setter = "set" + name.replaceFirstChar { it.uppercaseChar() }
            runCatching {
                target.javaClass.methods.firstOrNull { it.name == setter && it.parameterCount == 1 }
                    ?.invoke(target, value)
            }
        }
    }

    private fun readFieldOrGetter(target: Any, fieldName: String, getterName: String): Any? {
        return runCatching {
            val f = target.javaClass.getDeclaredField(fieldName)
            f.isAccessible = true
            f.get(target)
        }.getOrElse {
            runCatching { target.javaClass.getMethod(getterName).invoke(target) }.getOrNull()
        }
    }

    fun release() {
        stopSpeaking()
        scope.cancel()
    }

    private data class ModelBundle(
        val modelFile: File,
        val tokensFile: File,
        val dataDir: File?,
        val lexiconFile: File?
    )

    private data class SynthesizedAudio(
        val samples: FloatArray,
        val sampleRate: Int
    )

    companion object {
        private const val TAG = "SherpaTtsEngine"
        private const val MODELS_DIR_NAME = "tts_models"
        private const val SHERPA_OFFLINE_TTS_CLASS = "com.k2fsa.sherpa.onnx.OfflineTts"
    }
}
