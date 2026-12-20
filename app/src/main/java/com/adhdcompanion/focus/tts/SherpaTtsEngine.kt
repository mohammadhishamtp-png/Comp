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
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline Sherpa-ONNX (`sonnx`) TTS engine isolated behind [SherpaTtsBackend].
 *
 * Guarantees:
 * - Zero hard references to `com.k2fsa.sherpa.onnx.*`; falls back to [NoOpSherpaTtsBackend]
 *   when `BuildConfig.ENABLE_SHERPA_ONNX` is false or the AAR is absent.
 * - Copies any bundled `assets/tts_models/` files into `filesDir/tts_models/` on first run
 *   off the main thread.
 * - Supports separate English and Malayalam `.onnx` + `tokens.txt` bundles; if no Malayalam
 *   model exists, [isReadyForLanguage] returns `false` so Malayalam routes to Android TTS `ml-IN`.
 * - Reports exact status strings required by Settings:
 *   `"not compiled (ENABLE_SHERPA_ONNX=false)"`
 *   `"compiled, 0 models in filesDir/tts_models/"`
 *   `"ready: <model name>"`
 *   `"load failed: <short reason>"`
 * - Cancels synthesis threads AND `AudioTrack` immediately inside [stopSpeaking].
 */
class SherpaTtsEngine(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cancelFlag = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val assetsCopyAttempted = AtomicBoolean(false)

    @Volatile
    private var lastLoadError: String? = null

    private var activeJob: Job? = null
    private var activeAudioTrack: AudioTrack? = null

    private val backend: SherpaTtsBackend by lazy {
        if (!BuildConfig.ENABLE_SHERPA_ONNX) {
            NoOpSherpaTtsBackend
        } else {
            ReflectiveSherpaTtsBackend.createOrNoOp { reason ->
                lastLoadError = reason.take(64)
            }
        }
    }

    val modelsDir: File
        get() = File(appContext.filesDir, MODELS_DIR_NAME)

    data class SonnxStatus(
        val compiled: Boolean,
        val runtimeLinked: Boolean,
        val modelCount: Int,
        val hasUsableBundle: Boolean,
        val hasMalayalamModel: Boolean,
        val readyModelName: String?,
        val summary: String
    )

    init {
        ensureBundledModelsCopiedAsync()
    }

    /**
     * Copies any model files bundled under `assets/tts_models/` into `filesDir/tts_models/`
     * on first run, strictly off the main thread.
     */
    fun ensureBundledModelsCopiedAsync(onComplete: (() -> Unit)? = null) {
        if (!assetsCopyAttempted.compareAndSet(false, true)) {
            onComplete?.invoke()
            return
        }
        scope.launch(Dispatchers.IO) {
            runCatching {
                copyAssetDirRecursive(MODELS_DIR_NAME, modelsDir)
            }.onFailure { err ->
                Log.w(TAG, "Asset copy from assets/$MODELS_DIR_NAME skipped/failed: ${err.message}")
            }
            mainHandler.post { onComplete?.invoke() }
        }
    }

    private fun copyAssetDirRecursive(assetPath: String, targetDir: File) {
        val entries = appContext.assets.list(assetPath).orEmpty()
        if (entries.isEmpty()) return
        if (!targetDir.exists()) targetDir.mkdirs()

        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val subEntries = appContext.assets.list(childAsset).orEmpty()
            val outFile = File(targetDir, entry)
            if (subEntries.isNotEmpty()) {
                copyAssetDirRecursive(childAsset, outFile)
            } else if (!outFile.exists() || outFile.length() == 0L) {
                appContext.assets.open(childAsset).use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Copied bundled sonnx asset to ${outFile.absolutePath} (${outFile.length()} bytes)")
            }
        }
    }

    fun isRuntimeLibraryPresent(): Boolean = BuildConfig.ENABLE_SHERPA_ONNX && backend.isRuntimeLinked

    fun listInstalledModels(): List<File> {
        val root = modelsDir
        if (!root.exists()) return emptyList()
        return root.walkTopDown()
            .maxDepth(4)
            .filter { it.isFile && it.extension.equals("onnx", ignoreCase = true) && it.length() > 0L }
            .sortedBy { it.name.lowercase(Locale.US) }
            .toList()
    }

    /**
     * Returns `true` only when compiled + AAR linked + matching usable `.onnx` + `tokens.txt`
     * bundle exists. When [preferMalayalam] is `true`, returns `false` if no Malayalam model
     * is installed so Malayalam routes cleanly to Android TTS `ml-IN`.
     */
    fun isReadyForLanguage(preferMalayalam: Boolean): Boolean {
        if (!isRuntimeLibraryPresent()) return false
        return findBestModelBundle(preferMalayalam, strictLanguageMatch = preferMalayalam) != null
    }

    fun getStatus(): SonnxStatus {
        val compiled = BuildConfig.ENABLE_SHERPA_ONNX
        val runtimeLinked = if (compiled) backend.isRuntimeLinked else false
        val models = listInstalledModels()
        val anyBundle = findBestModelBundle(preferMalayalam = false, strictLanguageMatch = false)
        val mlBundle = findBestModelBundle(preferMalayalam = true, strictLanguageMatch = true)

        val summary = when {
            !compiled -> "not compiled (ENABLE_SHERPA_ONNX=false)"
            !runtimeLinked -> "load failed: ${lastLoadError ?: "sherpa-onnx AAR missing"}"
            models.isEmpty() || anyBundle == null -> "compiled, 0 models in filesDir/tts_models/"
            lastLoadError != null -> "load failed: ${lastLoadError!!.take(60)}"
            else -> "ready: ${anyBundle.modelFile.name}"
        }

        return SonnxStatus(
            compiled = compiled,
            runtimeLinked = runtimeLinked,
            modelCount = models.size,
            hasUsableBundle = anyBundle != null,
            hasMalayalamModel = mlBundle != null,
            readyModelName = anyBundle?.modelFile?.name,
            summary = summary
        )
    }

    fun statusSummary(): String = getStatus().summary

    fun speak(
        text: String,
        preferMalayalam: Boolean,
        onUnavailable: (reason: String) -> Unit,
        onDone: (() -> Unit)? = null
    ) {
        if (!isRuntimeLibraryPresent()) {
            val reason = if (!BuildConfig.ENABLE_SHERPA_ONNX) {
                "not compiled (ENABLE_SHERPA_ONNX=false)"
            } else {
                "load failed: ${lastLoadError ?: "AAR missing"}"
            }
            mainHandler.post { onUnavailable(reason) }
            return
        }

        val bundle = findBestModelBundle(preferMalayalam, strictLanguageMatch = preferMalayalam)
        if (bundle == null) {
            val reason = if (preferMalayalam) {
                "no Malayalam sonnx model in filesDir/tts_models/"
            } else {
                "compiled, 0 models in filesDir/tts_models/"
            }
            mainHandler.post { onUnavailable(reason) }
            return
        }

        val myGen = generation.incrementAndGet()
        cancelFlag.set(false)
        stopActivePlaybackOnly()

        activeJob = scope.launch {
            val synthesized = withContext(Dispatchers.IO) {
                try {
                    val audio = backend.synthesize(
                        modelFile = bundle.modelFile,
                        tokensFile = bundle.tokensFile,
                        dataDir = bundle.dataDir,
                        lexiconFile = bundle.lexiconFile,
                        text = text,
                        isCancelled = { cancelFlag.get() || myGen != generation.get() }
                    )
                    if (audio != null) {
                        lastLoadError = null
                    }
                    audio
                } catch (t: Throwable) {
                    val shortErr = (t.message ?: t.javaClass.simpleName).take(60)
                    lastLoadError = shortErr
                    Log.w(TAG, "sonnx synthesis failed: $shortErr")
                    null
                }
            }

            if (myGen != generation.get() || cancelFlag.get()) {
                return@launch
            }
            if (synthesized == null) {
                onUnavailable(lastLoadError ?: "synthesis failed")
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
                onUnavailable("AudioTrack playback failed")
            }
        }
    }

    /**
     * Immediately cancels all `sonnx` work: generation token, coroutine job, backend synthesis
     * thread handle, and active `AudioTrack`.
     */
    fun stopSpeaking() {
        cancelFlag.set(true)
        generation.incrementAndGet()
        backend.cancelActiveSynthesis()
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

    private fun findBestModelBundle(preferMalayalam: Boolean, strictLanguageMatch: Boolean): ModelBundle? {
        val models = listInstalledModels()
        if (models.isEmpty()) return null

        val usable = models.mapNotNull { onnx ->
            val dir = onnx.parentFile ?: return@mapNotNull null
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 0L }
                ?: return@mapNotNull null
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }
            val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }
            ModelBundle(onnx, tokens, dataDir, lexicon)
        }
        if (usable.isEmpty()) return null

        if (preferMalayalam && strictLanguageMatch) {
            return usable.firstOrNull { isMalayalamModelPath(it.modelFile.absolutePath) }
        }

        return usable.maxByOrNull { bundle ->
            val lower = bundle.modelFile.absolutePath.lowercase(Locale.US)
            var score = 0
            if (preferMalayalam && isMalayalamModelPath(lower)) score += 100
            if (!preferMalayalam && !isMalayalamModelPath(lower)) score += 60
            if (!preferMalayalam && (lower.contains("en") || lower.contains("english"))) score += 40
            score
        }
    }

    private fun isMalayalamModelPath(path: String): Boolean {
        val low = path.lowercase(Locale.US)
        return low.contains("ml_in") || low.contains("ml-in") || low.contains("malayalam") ||
            low.contains("/ml/") || low.contains("_ml_") || low.contains("-ml-")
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
                Thread.sleep(35L)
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

    companion object {
        private const val TAG = "SherpaTtsEngine"
        private const val MODELS_DIR_NAME = "tts_models"
    }
}

/**
 * Reflective backend used ONLY when `BuildConfig.ENABLE_SHERPA_ONNX == true` and
 * `app/libs/sherpa-onnx*.aar` is packaged in the APK. Zero hard imports of Sherpa classes.
 */
private class ReflectiveSherpaTtsBackend(
    private val ttsCls: Class<*>,
    private val ttsConfigCls: Class<*>,
    private val modelConfigCls: Class<*>,
    private val vitsConfigCls: Class<*>
) : SherpaTtsBackend {

    override val isRuntimeLinked: Boolean = true

    @Volatile
    private var activeThread: Thread? = null

    @Volatile
    private var activeTtsInstance: Any? = null

    override fun synthesize(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        lexiconFile: File?,
        text: String,
        isCancelled: () -> Boolean
    ): SherpaSynthesizedAudio? {
        activeThread = Thread.currentThread()
        val vitsConfig = vitsConfigCls.getDeclaredConstructor().newInstance()
        setFieldIfPresent(vitsConfig, "model", modelFile.absolutePath)
        setFieldIfPresent(vitsConfig, "tokens", tokensFile.absolutePath)
        dataDir?.let { setFieldIfPresent(vitsConfig, "dataDir", it.absolutePath) }
        lexiconFile?.let { setFieldIfPresent(vitsConfig, "lexicon", it.absolutePath) }

        val modelConfig = modelConfigCls.getDeclaredConstructor().newInstance()
        setFieldIfPresent(modelConfig, "vits", vitsConfig)
        setFieldIfPresent(modelConfig, "numThreads", 2)
        setFieldIfPresent(modelConfig, "debug", false)
        setFieldIfPresent(modelConfig, "provider", "cpu")

        val ttsConfig = ttsConfigCls.getDeclaredConstructor().newInstance()
        setFieldIfPresent(ttsConfig, "model", modelConfig)

        if (isCancelled()) return null
        val tts = ttsCls.getConstructor(ttsConfigCls).newInstance(ttsConfig)
        activeTtsInstance = tts
        return try {
            if (isCancelled()) return null
            val genMethod = ttsCls.getMethod(
                "generate",
                String::class.java,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            val audioObj = genMethod.invoke(tts, text, 0, 1.0f) ?: return null
            if (isCancelled()) return null
            val samples = readFieldOrGetter(audioObj, "samples", "getSamples") as? FloatArray ?: return null
            val sampleRate = (readFieldOrGetter(audioObj, "sampleRate", "getSampleRate") as? Int) ?: 22050
            if (samples.isEmpty()) return null
            SherpaSynthesizedAudio(samples, sampleRate)
        } finally {
            if (activeTtsInstance === tts) activeTtsInstance = null
            if (activeThread === Thread.currentThread()) activeThread = null
            runCatching { ttsCls.getMethod("release").invoke(tts) }
        }
    }

    override fun cancelActiveSynthesis() {
        runCatching { activeThread?.interrupt() }
        val instance = activeTtsInstance
        if (instance != null) {
            runCatching {
                instance.javaClass.methods.firstOrNull {
                    it.name == "stop" || it.name == "cancel"
                }?.invoke(instance)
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

    companion object {
        fun createOrNoOp(onError: (String) -> Unit): SherpaTtsBackend {
            return runCatching {
                val ttsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
                val ttsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
                val modelConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
                val vitsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
                ReflectiveSherpaTtsBackend(ttsCls, ttsConfigCls, modelConfigCls, vitsConfigCls)
            }.onFailure { err ->
                onError(err.message ?: "Sherpa classes missing")
            }.getOrDefault(NoOpSherpaTtsBackend)
        }
    }
}
