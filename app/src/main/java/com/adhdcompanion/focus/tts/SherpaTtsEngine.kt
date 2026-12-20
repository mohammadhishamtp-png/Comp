package com.adhdcompanion.focus.tts

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.InvocationTargetException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Offline Sherpa-ONNX (`sonnx`) TTS engine isolated behind [SherpaTtsBackend].
 *
 * Matches the pinned `k2-fsa/sherpa-onnx` (`v2.0.4`) Kotlin AAR API:
 * - `OfflineTts(assetManager: AssetManager? = null, config: OfflineTtsConfig)`
 *   -> JVM bytecode constructor `(AssetManager, OfflineTtsConfig)`; passing `null`
 *      for `assetManager` loads from filesystem paths in `filesDir/tts_models/`.
 * - `OfflineTtsVitsModelConfig`, `OfflineTtsModelConfig`, `OfflineTtsConfig`
 *   -> Kotlin data classes with default args (no-arg constructor + `var` fields/setters).
 * - Piper/VITS sets `model`, `tokens`, and `dataDir=<model>/espeak-ng-data`.
 *   MMS omits both `lexicon` and `dataDir`.
 * - `generate(text: String, sid: Int, speed: Float): GeneratedAudio`.
 *
 * Guarantees:
 * - Zero hard references to `com.k2fsa.sherpa.onnx.*`; uses [NoOpSherpaTtsBackend]
 *   when `BuildConfig.ENABLE_SHERPA_ONNX` is false or the AAR is absent.
 * - Catches `Throwable` (including `NoSuchMethodError`, `NoClassDefFoundError`,
 *   `UnsatisfiedLinkError`, and unwrapped `InvocationTargetException` causes).
 * - Keeps the FULL error message without truncation and logs it to Logcat.
 * - Isolated `speak()` (used by Settings `Test voice`) never fakes `PASS` when zero
 *   Sherpa-ONNX audio was produced.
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

    private val _statusVersion = MutableStateFlow(0)
    val statusVersion: StateFlow<Int> = _statusVersion.asStateFlow()

    private var activeJob: Job? = null
    private var activeAudioTrack: AudioTrack? = null

    private val backend: SherpaTtsBackend by lazy {
        if (!BuildConfig.ENABLE_SHERPA_ONNX) {
            NoOpSherpaTtsBackend
        } else {
            ReflectiveSherpaTtsBackend.createOrNoOp { reason ->
                recordLoadError(reason, null)
            }
        }
    }

    val modelsDir: File
        get() = File(appContext.filesDir, MODELS_DIR_NAME)

    data class SonnxStatus(
        val compiled: Boolean,
        val runtimeLinked: Boolean,
        val modelCount: Int,
        val enModelName: String?,
        val mlModelName: String?,
        val hasUsableBundle: Boolean,
        val hasMalayalamModel: Boolean,
        val hasError: Boolean,
        val readyModelName: String?,
        val enStatusLine: String,
        val mlStatusLine: String,
        val summary: String
    )

    init {
        ensureBundledModelsCopiedAsync()
    }

    private fun recordLoadError(message: String, cause: Throwable?) {
        val full = message.trim().ifBlank { cause?.javaClass?.name ?: "Unknown Sherpa-ONNX error" }
        lastLoadError = full
        if (cause != null) {
            Log.e(TAG, "sonnx load/synthesis error: $full", cause)
        } else {
            Log.e(TAG, "sonnx load/synthesis error: $full")
        }
        _statusVersion.value = _statusVersion.value + 1
    }

    private fun clearLoadError() {
        if (lastLoadError != null) {
            lastLoadError = null
            _statusVersion.value = _statusVersion.value + 1
        }
    }

    /**
     * Copies bundled `assets/tts_models/` into `filesDir/tts_models/` off the main thread,
     * skipping any file already present with the exact same byte size.
     */
    fun ensureBundledModelsCopiedAsync(onComplete: (() -> Unit)? = null) {
        if (!assetsCopyAttempted.compareAndSet(false, true)) {
            onComplete?.invoke()
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                copyAssetDirRecursive(MODELS_DIR_NAME, modelsDir)
            } catch (t: Throwable) {
                Log.w(TAG, "Asset copy from assets/$MODELS_DIR_NAME skipped/failed: ${formatThrowable(t)}", t)
            }
            _statusVersion.value = _statusVersion.value + 1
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
            } else {
                val assetSize = runCatching {
                    appContext.assets.openFd(childAsset).use { it.length }
                }.getOrDefault(-1L)
                if (outFile.exists() && outFile.length() > 0L &&
                    (assetSize > 0L && outFile.length() == assetSize)
                ) {
                    continue
                }
                if (assetSize <= 0L && outFile.exists() && outFile.length() > 0L) {
                    val exactMatch = runCatching {
                        appContext.assets.open(childAsset).use { stream ->
                            var total = 0L
                            val buf = ByteArray(8192)
                            while (true) {
                                val r = stream.read(buf)
                                if (r <= 0) break
                                total += r
                                if (total > outFile.length()) return@use false
                            }
                            total == outFile.length()
                        }
                    }.getOrDefault(false)
                    if (exactMatch) continue
                }
                appContext.assets.open(childAsset).use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }
                Log.i(TAG, "Copied bundled sonnx asset: ${outFile.name} (${outFile.length()} bytes)")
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

    fun isReadyForLanguage(preferMalayalam: Boolean): Boolean {
        if (!isRuntimeLibraryPresent()) return false
        return findModelBundle(preferMalayalam) != null
    }

    fun hasAnyReadyModel(): Boolean = isReadyForLanguage(false) || isReadyForLanguage(true)

    fun getStatus(): SonnxStatus {
        val compiled = BuildConfig.ENABLE_SHERPA_ONNX
        val runtimeLinked = if (compiled) backend.isRuntimeLinked else false
        val models = listInstalledModels()
        val enBundle = if (compiled && runtimeLinked) findModelBundle(isMalayalam = false) else null
        val mlBundle = if (compiled && runtimeLinked) findModelBundle(isMalayalam = true) else null
        val err = lastLoadError

        val enLine = when {
            !compiled -> "not compiled (ENABLE_SHERPA_ONNX=false)"
            !runtimeLinked -> "load failed: ${err ?: "sherpa-onnx AAR missing"}"
            models.isEmpty() || (enBundle == null && mlBundle == null) -> "compiled, 0 models in filesDir/tts_models/"
            err != null -> "load failed: $err"
            enBundle != null -> "EN ready: ${enBundle.displayName}"
            else -> "EN: using Android TTS"
        }

        val mlLine = when {
            !compiled -> "ML: using Android TTS"
            mlBundle != null -> "ML ready: ${mlBundle.displayName}"
            else -> "ML: using Android TTS"
        }

        val summary = when {
            !compiled -> "not compiled (ENABLE_SHERPA_ONNX=false)"
            !runtimeLinked -> "load failed: ${err ?: "sherpa-onnx AAR missing"}"
            models.isEmpty() || (enBundle == null && mlBundle == null) -> "compiled, 0 models in filesDir/tts_models/"
            err != null -> "load failed: $err"
            else -> listOfNotNull(
                enBundle?.let { "EN ready: ${it.displayName}" },
                if (mlBundle != null) "ML ready: ${mlBundle.displayName}" else "ML: using Android TTS"
            ).joinToString(" | ")
        }

        return SonnxStatus(
            compiled = compiled,
            runtimeLinked = runtimeLinked,
            modelCount = models.size,
            enModelName = enBundle?.displayName,
            mlModelName = mlBundle?.displayName,
            hasUsableBundle = enBundle != null || mlBundle != null,
            hasMalayalamModel = mlBundle != null,
            hasError = err != null || (compiled && !runtimeLinked),
            readyModelName = enBundle?.displayName ?: mlBundle?.displayName,
            enStatusLine = enLine,
            mlStatusLine = mlLine,
            summary = summary
        )
    }

    fun statusSummary(): String = getStatus().summary

    /**
     * Isolated single-engine speech used by Settings `Test voice`.
     * Never falls back and never reports success unless real `sonnx` PCM audio was played.
     */
    fun speak(
        text: String,
        preferMalayalam: Boolean,
        onUnavailable: (reason: String) -> Unit,
        onDone: (() -> Unit)? = null
    ) {
        val segments = BilingualTextSplitter.split(text)
        if (segments.isEmpty()) {
            mainHandler.post { onDone?.invoke() }
            return
        }
        val firstBundle = findModelBundle(preferMalayalam)
        if (!isRuntimeLibraryPresent() || firstBundle == null) {
            val reason = when {
                !BuildConfig.ENABLE_SHERPA_ONNX -> "not compiled (ENABLE_SHERPA_ONNX=false)"
                !backend.isRuntimeLinked -> "load failed: ${lastLoadError ?: "sherpa-onnx AAR missing"}"
                preferMalayalam -> "ML: using Android TTS"
                else -> "compiled, 0 models in filesDir/tts_models/"
            }
            mainHandler.post { onUnavailable(reason) }
            return
        }

        speakSegmentsInternal(
            segments = segments,
            allowSegmentFallback = false,
            onAndroidFallbackSegment = { _, onSegmentDone -> onSegmentDone() },
            onFailedBeforeAudio = { reason -> mainHandler.post { onUnavailable(reason) } },
            onDone = { mainHandler.post { onDone?.invoke() } }
        )
    }

    /**
     * Speaks ordered bilingual [segments] gaplessly:
     * - Pre-generates segment `i+1` on a background thread while segment `i` plays on one
     *   streaming `AudioTrack` (linearly resampled if sample rates differ).
     * - Any segment lacking a local `sonnx` model or failing synthesis delegates ONLY that
     *   segment to [onAndroidFallbackSegment] so zero text is ever dropped.
     */
    fun speakSegments(
        segments: List<BilingualTextSplitter.ScriptSegment>,
        onAndroidFallbackSegment: (segment: BilingualTextSplitter.ScriptSegment, onSegmentDone: () -> Unit) -> Unit,
        onFailedBeforeAudio: ((reason: String) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        speakSegmentsInternal(
            segments = segments,
            allowSegmentFallback = true,
            onAndroidFallbackSegment = onAndroidFallbackSegment,
            onFailedBeforeAudio = onFailedBeforeAudio,
            onDone = onDone
        )
    }

    private fun speakSegmentsInternal(
        segments: List<BilingualTextSplitter.ScriptSegment>,
        allowSegmentFallback: Boolean,
        onAndroidFallbackSegment: (segment: BilingualTextSplitter.ScriptSegment, onSegmentDone: () -> Unit) -> Unit,
        onFailedBeforeAudio: ((reason: String) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        if (segments.isEmpty()) {
            mainHandler.post { onDone?.invoke() }
            return
        }

        val myGen = generation.incrementAndGet()
        cancelFlag.set(false)
        stopActivePlaybackOnly()

        activeJob = scope.launch {
            var track: AudioTrack? = null
            var trackSampleRate = 0
            var anyAudioPlayed = false
            var anySonnxAudioPlayed = false
            val keepOnlyOne = isLowFreeRam()

            try {
                var prefetchedIdx = -1
                var prefetchedDeferred = startPrefetchIfPossible(0, segments, myGen, keepOnlyOne)
                if (prefetchedDeferred != null) prefetchedIdx = 0

                for (idx in segments.indices) {
                    if (cancelFlag.get() || myGen != generation.get()) return@launch
                    val seg = segments[idx]
                    val bundle = if (isRuntimeLibraryPresent()) findModelBundle(seg.isMalayalam) else null

                    if (bundle == null) {
                        if (!allowSegmentFallback) {
                            onFailedBeforeAudio?.invoke(lastLoadError ?: "No compatible sonnx model found")
                            return@launch
                        }
                        drainAndReleaseTrack(track)?.let { track = null; trackSampleRate = 0 }
                        if (cancelFlag.get() || myGen != generation.get()) return@launch
                        anyAudioPlayed = true
                        awaitFallbackSegment(seg, onAndroidFallbackSegment)
                        continue
                    }

                    val currentDeferred = if (prefetchedIdx == idx && prefetchedDeferred != null) {
                        prefetchedDeferred
                    } else {
                        startPrefetchIfPossible(idx, segments, myGen, keepOnlyOne)
                    }
                    prefetchedDeferred = null
                    prefetchedIdx = -1

                    if (idx + 1 < segments.size && !cancelFlag.get() && myGen == generation.get()) {
                        val nextDef = startPrefetchIfPossible(idx + 1, segments, myGen, keepOnlyOne)
                        if (nextDef != null) {
                            prefetchedDeferred = nextDef
                            prefetchedIdx = idx + 1
                        }
                    }

                    val audio = currentDeferred?.await()
                    if (cancelFlag.get() || myGen != generation.get()) return@launch

                    if (audio == null) {
                        if (!allowSegmentFallback) {
                            onFailedBeforeAudio?.invoke(lastLoadError ?: "sonnx synthesis produced no audio")
                            return@launch
                        }
                        drainAndReleaseTrack(track)?.let { track = null; trackSampleRate = 0 }
                        anyAudioPlayed = true
                        awaitFallbackSegment(seg, onAndroidFallbackSegment)
                        continue
                    }

                    clearLoadError()
                    val targetRate = if (trackSampleRate > 0) trackSampleRate else audio.sampleRate
                    val samplesToWrite = if (audio.sampleRate != targetRate) {
                        resampleLinear(audio.samples, audio.sampleRate, targetRate)
                    } else {
                        audio.samples
                    }

                    if (track == null) {
                        track = createStreamingTrack(targetRate)
                        trackSampleRate = targetRate
                        activeAudioTrack = track
                        track?.play()
                    }
                    val activeTrack = track
                    if (activeTrack == null) {
                        onFailedBeforeAudio?.invoke("AudioTrack initialization failed")
                        return@launch
                    }

                    anyAudioPlayed = true
                    anySonnxAudioPlayed = true
                    val ok = withContext(Dispatchers.IO) {
                        writeFloatPcmStreaming(activeTrack, samplesToWrite, myGen)
                    }
                    if (!ok || cancelFlag.get() || myGen != generation.get()) {
                        return@launch
                    }
                }

                track?.let { tr ->
                    withContext(Dispatchers.IO) {
                        runCatching {
                            tr.stop()
                            Thread.sleep(60L)
                        }
                    }
                }

                if (!cancelFlag.get() && myGen == generation.get()) {
                    val succeeded = if (allowSegmentFallback) anyAudioPlayed else anySonnxAudioPlayed
                    if (!succeeded) {
                        onFailedBeforeAudio?.invoke(lastLoadError ?: "no audio produced")
                    } else {
                        onDone?.invoke()
                    }
                }
            } catch (t: Throwable) {
                val root = unwrapThrowable(t)
                if (root is kotlinx.coroutines.CancellationException) throw root
                val detail = formatThrowable(root)
                recordLoadError(detail, root)
                if (!cancelFlag.get() && myGen == generation.get()) {
                    onFailedBeforeAudio?.invoke(detail)
                }
            } finally {
                track?.let { tr ->
                    if (activeAudioTrack === tr) activeAudioTrack = null
                    runCatching {
                        if (tr.playState == AudioTrack.PLAYSTATE_PLAYING) tr.stop()
                        tr.release()
                    }
                }
            }
        }
    }

    private fun drainAndReleaseTrack(track: AudioTrack?): Unit? {
        if (track == null) return null
        runCatching { track.stop() }
        runCatching { track.release() }
        if (activeAudioTrack === track) activeAudioTrack = null
        return Unit
    }

    private fun startPrefetchIfPossible(
        idx: Int,
        segments: List<BilingualTextSplitter.ScriptSegment>,
        myGen: Int,
        keepOnlyOne: Boolean
    ) = if (!isRuntimeLibraryPresent()) {
        null
    } else {
        val seg = segments[idx]
        val bundle = findModelBundle(seg.isMalayalam)
        if (bundle == null) {
            null
        } else {
            scope.async(Dispatchers.IO) {
                if (cancelFlag.get() || myGen != generation.get()) return@async null
                try {
                    backend.synthesize(
                        modelFile = bundle.modelFile,
                        tokensFile = bundle.tokensFile,
                        dataDir = if (bundle.isMmsModel) null else bundle.dataDir,
                        isMmsModel = bundle.isMmsModel,
                        text = seg.text,
                        keepOnlyOneLoaded = keepOnlyOne,
                        isCancelled = { cancelFlag.get() || myGen != generation.get() }
                    )
                } catch (t: Throwable) {
                    val root = unwrapThrowable(t)
                    val detail = formatThrowable(root)
                    recordLoadError(detail, root)
                    null
                }
            }
        }
    }

    private suspend fun awaitFallbackSegment(
        seg: BilingualTextSplitter.ScriptSegment,
        onAndroidFallbackSegment: (BilingualTextSplitter.ScriptSegment, () -> Unit) -> Unit
    ) = suspendCancellableCoroutine<Unit> { cont ->
        onAndroidFallbackSegment(seg) {
            if (cont.isActive) cont.resume(Unit)
        }
    }

    /**
     * Immediately cancels ALL `sonnx` work mid-sentence across all segments, threads, and `AudioTrack`.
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

    private fun findModelBundle(isMalayalam: Boolean): ModelBundle? {
        val models = listInstalledModels()
        if (models.isEmpty()) return null

        val usable = models.mapNotNull { onnx ->
            val dir = onnx.parentFile ?: return@mapNotNull null
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 0L }
                ?: return@mapNotNull null
            val dirName = dir.name.ifBlank { onnx.nameWithoutExtension }
            val lower = "${dir.absolutePath}/${onnx.name}".lowercase(Locale.US)
            val isMms = lower.contains("vits-mms") || lower.contains("_mms_") || lower.contains("-mms-")
            val dataDir = if (isMms) null else File(dir, "espeak-ng-data").takeIf { it.isDirectory }
            val isMl = isMalayalamModelPath(lower)
            ModelBundle(
                displayName = dirName,
                modelFile = onnx,
                tokensFile = tokens,
                dataDir = dataDir,
                isMmsModel = isMms,
                isMalayalam = isMl
            )
        }

        return usable.firstOrNull { it.isMalayalam == isMalayalam }
    }

    private fun isMalayalamModelPath(pathLower: String): Boolean {
        return pathLower.contains("vits-mms-mal") ||
            pathLower.contains("ml_in") ||
            pathLower.contains("ml-in") ||
            pathLower.contains("malayalam") ||
            pathLower.contains("/ml/") ||
            pathLower.contains("_ml_") ||
            pathLower.contains("-ml-")
    }

    private fun isLowFreeRam(): Boolean {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.lowMemory || info.availMem < LOW_RAM_THRESHOLD_BYTES
    }

    private fun createStreamingTrack(sampleRate: Int): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        return try {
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
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "sonnx AudioTrack build failed: ${formatThrowable(t)}", t)
            null
        }
    }

    private fun writeFloatPcmStreaming(track: AudioTrack, samples: FloatArray, myGen: Int): Boolean {
        val chunkSize = 2048
        val pcmChunk = ShortArray(chunkSize)
        var offset = 0
        while (offset < samples.size) {
            if (cancelFlag.get() || myGen != generation.get()) return false
            val count = minOf(chunkSize, samples.size - offset)
            for (i in 0 until count) {
                pcmChunk[i] = (samples[offset + i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
            }
            val written = track.write(pcmChunk, 0, count)
            if (written < 0) {
                Log.w(TAG, "AudioTrack.write error=$written")
                return false
            }
            offset += count
        }
        return true
    }

    private fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate <= 0 || dstRate <= 0 || srcRate == dstRate || input.isEmpty()) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, input.lastIndex)
            val next = (idx + 1).coerceAtMost(input.lastIndex)
            val frac = (pos - idx).toFloat()
            out[i] = input[idx] * (1f - frac) + input[next] * frac
        }
        return out
    }

    fun release() {
        stopSpeaking()
        backend.releaseAll()
        scope.cancel()
    }

    private data class ModelBundle(
        val displayName: String,
        val modelFile: File,
        val tokensFile: File,
        val dataDir: File?,
        val isMmsModel: Boolean,
        val isMalayalam: Boolean
    )

    companion object {
        internal const val TAG = "SherpaTtsEngine"
        private const val MODELS_DIR_NAME = "tts_models"
        private const val LOW_RAM_THRESHOLD_BYTES = 900L * 1024L * 1024L

        internal fun unwrapThrowable(t: Throwable): Throwable {
            var cur = t
            while (cur is InvocationTargetException && cur.targetException != null) {
                cur = cur.targetException
            }
            return cur
        }

        internal fun formatThrowable(t: Throwable): String {
            val root = unwrapThrowable(t)
            val msg = root.message?.trim().orEmpty()
            return if (msg.isNotEmpty()) "${root.javaClass.name}: $msg" else root.javaClass.name
        }
    }
}

/**
 * Reflective backend used ONLY when `BuildConfig.ENABLE_SHERPA_ONNX == true` and
 * `app/libs/sherpa-onnx*.aar` is packaged in the APK. Zero hard imports of Sherpa classes.
 *
 * Matches the pinned `k2-fsa/sherpa-onnx` (`v2.0.4`) Kotlin API:
 * - `OfflineTts(assetManager: AssetManager? = null, config: OfflineTtsConfig)`
 * - `OfflineTtsVitsModelConfig(...)`
 * - `OfflineTtsModelConfig(...)`
 * - `OfflineTtsConfig(...)`
 * - `OfflineTts.generate(text: String, sid: Int = 0, speed: Float = 1.0f): GeneratedAudio`
 */
private class ReflectiveSherpaTtsBackend(
    private val ttsCls: Class<*>,
    private val ttsConfigCls: Class<*>,
    private val modelConfigCls: Class<*>,
    private val vitsConfigCls: Class<*>
) : SherpaTtsBackend {

    override val isRuntimeLinked: Boolean = true

    private val instanceLock = Any()
    private val cachedInstances = ConcurrentHashMap<String, Any>()

    @Volatile
    private var activeThread: Thread? = null

    @Volatile
    private var activeTtsInstance: Any? = null

    override fun synthesize(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        isMmsModel: Boolean,
        text: String,
        keepOnlyOneLoaded: Boolean,
        isCancelled: () -> Boolean
    ): SherpaSynthesizedAudio? {
        activeThread = Thread.currentThread()
        val key = modelFile.absolutePath
        if (isCancelled()) return null

        val tts = synchronized(instanceLock) {
            if (keepOnlyOneLoaded && !cachedInstances.containsKey(key) && cachedInstances.isNotEmpty()) {
                val keysToDrop = cachedInstances.keys.toList()
                keysToDrop.forEach { oldKey ->
                    cachedInstances.remove(oldKey)?.let { oldObj ->
                        runCatching { ttsCls.getMethod("release").invoke(oldObj) }
                    }
                }
            }
            cachedInstances[key] ?: buildOfflineTts(modelFile, tokensFile, dataDir, isMmsModel).also {
                cachedInstances[key] = it
            }
        }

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
        }
    }

    private fun buildOfflineTts(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        isMmsModel: Boolean
    ): Any {
        val vitsConfig = vitsConfigCls.getDeclaredConstructor().newInstance()
        setFieldOrSetter(vitsConfig, "model", modelFile.absolutePath)
        setFieldOrSetter(vitsConfig, "tokens", tokensFile.absolutePath)
        // Piper/VITS sets espeak-ng-data directory; MMS models omit both lexicon and dataDir.
        if (!isMmsModel && dataDir != null && dataDir.isDirectory) {
            setFieldOrSetter(vitsConfig, "dataDir", dataDir.absolutePath)
        }

        val modelConfig = modelConfigCls.getDeclaredConstructor().newInstance()
        setFieldOrSetter(modelConfig, "vits", vitsConfig)
        setFieldOrSetter(modelConfig, "numThreads", 2)
        setFieldOrSetter(modelConfig, "debug", false)
        setFieldOrSetter(modelConfig, "provider", "cpu")

        val ttsConfig = ttsConfigCls.getDeclaredConstructor().newInstance()
        setFieldOrSetter(ttsConfig, "model", modelConfig)

        return instantiateOfflineTts(ttsConfig)
    }

    /**
     * Pinned `k2-fsa/sherpa-onnx` Kotlin API (`v2.0.4`) exposes:
     *   `public OfflineTts(android.content.res.AssetManager assetManager, OfflineTtsConfig config)`
     * Passing `null` for `assetManager` triggers `newFromFile(config)`.
     */
    private fun instantiateOfflineTts(ttsConfig: Any): Any {
        val ctors = ttsCls.constructors
        val availableDesc = ctors.joinToString("; ") { c ->
            c.parameterTypes.joinToString(", ", prefix = "(", postfix = ")") { it.name }
        }
        Log.d(SherpaTtsEngine.TAG, "OfflineTts constructors in linked AAR: $availableDesc")

        val assetMgrCtor = try {
            ttsCls.getConstructor(AssetManager::class.java, ttsConfigCls)
        } catch (_: Throwable) {
            null
        }
        if (assetMgrCtor != null) {
            return assetMgrCtor.newInstance(null, ttsConfig)
        }

        val configOnlyCtor = try {
            ttsCls.getConstructor(ttsConfigCls)
        } catch (_: Throwable) {
            null
        }
        if (configOnlyCtor != null) {
            return configOnlyCtor.newInstance(ttsConfig)
        }

        throw NoSuchMethodError(
            "No compatible OfflineTts constructor found for $ttsConfigCls. Available: $availableDesc"
        )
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

    override fun releaseAll() {
        cancelActiveSynthesis()
        synchronized(instanceLock) {
            cachedInstances.values.forEach { obj ->
                runCatching { ttsCls.getMethod("release").invoke(obj) }
            }
            cachedInstances.clear()
        }
    }

    private fun setFieldOrSetter(target: Any, name: String, value: Any) {
        val setter = "set" + name.replaceFirstChar { it.uppercaseChar() }
        val setterMethod = target.javaClass.methods.firstOrNull {
            it.name == setter && it.parameterCount == 1
        }
        if (setterMethod != null) {
            try {
                setterMethod.invoke(target, value)
                return
            } catch (t: Throwable) {
                Log.w(SherpaTtsEngine.TAG, "Setter $setter failed on ${target.javaClass.simpleName}: ${SherpaTtsEngine.formatThrowable(t)}")
            }
        }
        val f = target.javaClass.getDeclaredField(name)
        f.isAccessible = true
        f.set(target, value)
    }

    private fun readFieldOrGetter(target: Any, fieldName: String, getterName: String): Any? {
        return try {
            target.javaClass.getMethod(getterName).invoke(target)
        } catch (_: Throwable) {
            try {
                val f = target.javaClass.getDeclaredField(fieldName)
                f.isAccessible = true
                f.get(target)
            } catch (t: Throwable) {
                Log.w(SherpaTtsEngine.TAG, "Failed reading $fieldName/$getterName: ${SherpaTtsEngine.formatThrowable(t)}")
                null
            }
        }
    }

    companion object {
        fun createOrNoOp(onError: (String) -> Unit): SherpaTtsBackend {
            return try {
                val ttsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
                val ttsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
                val modelConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
                val vitsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
                ReflectiveSherpaTtsBackend(ttsCls, ttsConfigCls, modelConfigCls, vitsConfigCls)
            } catch (t: Throwable) {
                val detail = SherpaTtsEngine.formatThrowable(t)
                Log.e(SherpaTtsEngine.TAG, "Failed linking Sherpa-ONNX classes: $detail", t)
                onError(detail)
                NoOpSherpaTtsBackend
            }
        }
    }
}
