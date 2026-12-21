package com.adhdcompanion.focus.tts

import android.app.ActivityManager
import android.content.Context
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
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
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Offline Sherpa-ONNX (`sonnx`) TTS engine isolated behind [SherpaTtsBackend].
 *
 * Matches the `k2-fsa/sherpa-onnx` v1.x Kotlin AAR API (avoiding v2.x which ignores `dataDir`):
 * - `OfflineTts(assetManager: AssetManager? = null, config: OfflineTtsConfig)`
 *   -> passing `null` for `assetManager` loads from absolute filesystem paths in `filesDir/tts_models/`.
 * - Piper/VITS sets `model`, `tokens`, and `dataDir=<filesDir>/tts_models/<model>/espeak-ng-data`.
 *   MMS omits both `lexicon` and `dataDir`.
 * - Compares recursive file counts when copying `assets/tts_models/` so partial `espeak-ng-data`
 *   copies are repaired automatically before `OfflineTts` initializes.
 * - Immediately self-tests `generate("Hello")` after load; 0 samples marks `sonnx` `"not ready"`.
 * - Logs full path/exists/size/file-count/sampleRate/samples telemetry under logcat tag `KairosTTS`.
 * - If `generate()` returns 0 samples, retries once with trimmed ASCII-normalized text before failing.
 */
class SherpaTtsEngine(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cancelFlag = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val assetsCopyAttempted = AtomicBoolean(false)
    private val copyLock = Any()

    @Volatile
    private var lastLoadError: String? = null

    @Volatile
    private var lastDiagnosticLine: String? = null

    @Volatile
    private var lastSampleRate: Int? = null

    @Volatile
    private var lastSampleCount: Int? = null

    @Volatile
    private var selfTestFailed: Boolean = false

    @Volatile
    private var selfTestFailureReason: String? = null

    private val warmingInProgress = AtomicBoolean(false)

    private val _statusVersion = MutableStateFlow(0)
    val statusVersion: StateFlow<Int> = _statusVersion.asStateFlow()

    private var activeJob: Job? = null
    private var activeAudioTrack: AudioTrack? = null
    private val playbackPaused = AtomicBoolean(false)
    private val playbackDucked = AtomicBoolean(false)
    @Volatile
    private var activeReplyStartMs: Long = 0L
    @Volatile
    private var activeExpectedDurationMs: Long = 0L
    @Volatile
    private var activeAudioStarted: Boolean = false
    @Volatile
    private var activeCompletedNormally: Boolean = false

    private val backend: SherpaTtsBackend by lazy {
        if (!BuildConfig.ENABLE_SHERPA_ONNX) {
            NoOpSherpaTtsBackend
        } else {
            ReflectiveSherpaTtsBackend.createOrNoOp(
                ensureModelFilesComplete = { modelDir ->
                    ensureBundledModelSyncedBlocking(modelDir.name)
                },
                onDiagnostic = { diag, sr, count ->
                    lastDiagnosticLine = diag
                    if (sr != null) lastSampleRate = sr
                    if (count != null) lastSampleCount = count
                    _statusVersion.value = _statusVersion.value + 1
                },
                onError = { reason ->
                    recordLoadError(reason, null)
                },
                onSelfTestFailed = { reason ->
                    selfTestFailed = true
                    selfTestFailureReason = reason
                    recordLoadError(reason, null)
                }
            )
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
            Log.e(TAG, "sonnx error: $full", cause)
        } else {
            Log.e(TAG, "sonnx error: $full")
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
     * Copies bundled `assets/tts_models/` into `filesDir/tts_models/` off the main thread.
     * Compares recursive file counts (not only sizes) so skipped or partial `espeak-ng-data`
     * folders are repaired cleanly.
     */
    fun ensureBundledModelsCopiedAsync(onComplete: (() -> Unit)? = null) {
        if (!assetsCopyAttempted.compareAndSet(false, true)) {
            onComplete?.invoke()
            return
        }
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(copyLock) {
                    copyAssetDirRecursive(MODELS_DIR_NAME, modelsDir)
                }
                logInstalledBundles("after-async-copy")
            } catch (t: Throwable) {
                Log.w(TAG, "Asset copy from assets/$MODELS_DIR_NAME skipped/failed: ${formatThrowable(t)}", t)
            }
            _statusVersion.value = _statusVersion.value + 1
            mainHandler.post { onComplete?.invoke() }
        }
    }

    private fun ensureBundledModelSyncedBlocking(modelDirName: String) {
        synchronized(copyLock) {
            val assetSubPath = "$MODELS_DIR_NAME/$modelDirName"
            val targetSubDir = File(modelsDir, modelDirName)
            val assetCount = countAssetFilesRecursive(assetSubPath)
            val localCount = countFilesRecursive(targetSubDir)
            if (assetCount <= 0) {
                Log.d(TAG, "No bundled asset entries under assets/$assetSubPath (localFiles=$localCount)")
                return
            }
            val assetEspeakCount = countAssetFilesRecursive("$assetSubPath/espeak-ng-data")
            val localEspeakDir = File(targetSubDir, "espeak-ng-data")
            val localEspeakCount = countFilesRecursive(localEspeakDir)
            Log.i(
                TAG,
                "Asset sync check model=$modelDirName assetFiles=$assetCount localFiles=$localCount " +
                    "espeakAssetFiles=$assetEspeakCount espeakLocalFiles=$localEspeakCount"
            )
            if (localCount < assetCount || (assetEspeakCount > 0 && localEspeakCount < assetEspeakCount)) {
                Log.w(
                    TAG,
                    "Detected missing/partial copy for $modelDirName — repairing from assets/$assetSubPath"
                )
                copyAssetDirRecursive(assetSubPath, targetSubDir)
                val repairedCount = countFilesRecursive(targetSubDir)
                val repairedEspeak = countFilesRecursive(localEspeakDir)
                Log.i(
                    TAG,
                    "Repaired $modelDirName: localFiles=$repairedCount/$assetCount " +
                        "espeakLocalFiles=$repairedEspeak/$assetEspeakCount"
                )
            }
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
                val assetSubCount = countAssetFilesRecursive(childAsset)
                val localSubCount = countFilesRecursive(outFile)
                if (outFile.isDirectory && assetSubCount > 0 && localSubCount >= assetSubCount) {
                    // Verify no zero-byte files exist inside before skipping
                    val hasEmpty = outFile.walkTopDown().any { it.isFile && it.length() <= 0L }
                    if (!hasEmpty) continue
                }
                copyAssetDirRecursive(childAsset, outFile)
            } else {
                val shouldCopy = !outFile.exists() || outFile.length() <= 0L || !assetMatchesLocalFile(childAsset, outFile)
                if (!shouldCopy) continue
                outFile.parentFile?.mkdirs()
                val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
                appContext.assets.open(childAsset).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        input.copyTo(output)
                    }
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                Log.d(TAG, "Copied asset $childAsset -> ${outFile.absolutePath} (${outFile.length()} bytes)")
            }
        }
    }

    private fun assetMatchesLocalFile(assetPath: String, localFile: File): Boolean {
        val fdLen = runCatching {
            appContext.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)
        if (fdLen > 0L) {
            return localFile.length() == fdLen
        }
        // Compressed asset: openFd throws; compare streamed byte count safely
        return runCatching {
            appContext.assets.open(assetPath).use { stream ->
                var total = 0L
                val buf = ByteArray(8192)
                while (true) {
                    val r = stream.read(buf)
                    if (r <= 0) break
                    total += r
                    if (total > localFile.length()) return@use false
                }
                total == localFile.length()
            }
        }.getOrDefault(false)
    }

    private fun countAssetFilesRecursive(assetPath: String): Int {
        val entries = runCatching { appContext.assets.list(assetPath).orEmpty() }.getOrDefault(emptyArray())
        if (entries.isEmpty()) return 0
        var total = 0
        for (entry in entries) {
            val child = "$assetPath/$entry"
            val sub = runCatching { appContext.assets.list(child).orEmpty() }.getOrDefault(emptyArray())
            total += if (sub.isNotEmpty()) countAssetFilesRecursive(child) else 1
        }
        return total
    }

    private fun logInstalledBundles(stage: String) {
        val en = findModelBundle(isMalayalam = false, requireEspeakFiles = false)
        val ml = findModelBundle(isMalayalam = true, requireEspeakFiles = false)
        listOfNotNull(en, ml).forEach { b ->
            Log.i(TAG, "[$stage] bundle=${b.displayName} ${describeBundlePaths(b)}")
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
        if (!isRuntimeLibraryPresent() || selfTestFailed) return false
        return findModelBundle(preferMalayalam, requireEspeakFiles = true) != null
    }

    fun hasAnyReadyModel(): Boolean = isReadyForLanguage(false) || isReadyForLanguage(true)

    fun isAnyWarm(): Boolean = isRuntimeLibraryPresent() && !selfTestFailed && backend.isAnyWarm()

    /**
     * Loads and self-tests the default `sonnx` model in a low-priority background coroutine so
     * the first reply never stalls on cold start.
     */
    fun warmUpAsync() {
        if (!BuildConfig.ENABLE_SHERPA_ONNX || selfTestFailed || backend.isAnyWarm()) return
        if (!warmingInProgress.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            try {
                if (!isRuntimeLibraryPresent()) return@launch
                val bundle = findModelBundle(isMalayalam = false, requireEspeakFiles = false)
                    ?: findModelBundle(isMalayalam = true, requireEspeakFiles = false)
                    ?: return@launch
                ensureBundledModelSyncedBlocking(bundle.modelDir.name)
                val resolvedDataDir = if (bundle.isMmsModel) null else File(bundle.modelDir, ESPEAK_DIR_NAME)
                val ok = backend.warmUp(
                    modelFile = bundle.modelFile,
                    tokensFile = bundle.tokensFile,
                    dataDir = resolvedDataDir,
                    isMmsModel = bundle.isMmsModel
                )
                Log.i(TAG, "sonnx background warm-up finished ok=$ok model=${bundle.displayName}")
                _statusVersion.value = _statusVersion.value + 1
            } catch (t: Throwable) {
                Log.w(TAG, "sonnx background warm-up failed: ${formatThrowable(t)}")
            } finally {
                warmingInProgress.set(false)
            }
        }
    }

    fun getStatus(): SonnxStatus {
        val compiled = BuildConfig.ENABLE_SHERPA_ONNX
        val runtimeLinked = if (compiled) backend.isRuntimeLinked else false
        val models = listInstalledModels()
        val enBundleAny = if (compiled && runtimeLinked) findModelBundle(isMalayalam = false, requireEspeakFiles = false) else null
        val enBundle = if (compiled && runtimeLinked) findModelBundle(isMalayalam = false, requireEspeakFiles = true) else null
        val mlBundle = if (compiled && runtimeLinked) findModelBundle(isMalayalam = true, requireEspeakFiles = true) else null
        val err = lastLoadError
        val pathDiag = lastDiagnosticLine ?: enBundleAny?.let { buildPathStatusSuffix(it) }
            ?: mlBundle?.let { buildPathStatusSuffix(it) }
        val genDiag = if (lastSampleRate != null || lastSampleCount != null) {
            "sr=${lastSampleRate ?: "?"} samples=${lastSampleCount ?: "?"}"
        } else {
            null
        }
        val extraDiag = listOfNotNull(pathDiag, genDiag).joinToString(" | ").takeIf { it.isNotBlank() }

        val enMissingEspeak = enBundleAny != null && enBundle == null && !enBundleAny.isMmsModel

        val enLine = when {
            !compiled -> "not compiled (ENABLE_SHERPA_ONNX=false)"
            !runtimeLinked -> "load failed: ${err ?: "sherpa-onnx AAR missing"}"
            models.isEmpty() || (enBundleAny == null && mlBundle == null) -> "compiled, 0 models in filesDir/tts_models/"
            enMissingEspeak -> "espeak-ng-data empty/missing for ${enBundleAny!!.displayName}"
            selfTestFailed -> "not ready: ${selfTestFailureReason ?: "self-test generate(\"Hello\") returned 0 samples"}"
            err != null -> "load failed: $err"
            enBundle != null -> "EN ready: ${enBundle.displayName}"
            else -> "EN: using Android TTS"
        }

        val mlLine = when {
            !compiled -> "ML: using Android TTS"
            selfTestFailed -> "ML: not ready (falling back to Android TTS)"
            mlBundle != null -> "ML ready: ${mlBundle.displayName}"
            else -> "ML: using Android TTS"
        }

        val baseSummary = when {
            !compiled -> "not compiled (ENABLE_SHERPA_ONNX=false)"
            !runtimeLinked -> "load failed: ${err ?: "sherpa-onnx AAR missing"}"
            models.isEmpty() || (enBundleAny == null && mlBundle == null) -> "compiled, 0 models in filesDir/tts_models/"
            enMissingEspeak -> "espeak-ng-data empty/missing for ${enBundleAny!!.displayName}"
            selfTestFailed -> "not ready: ${selfTestFailureReason ?: "self-test generate(\"Hello\") returned 0 samples"}"
            err != null -> "load failed: $err"
            else -> listOfNotNull(
                enBundle?.let { "EN ready: ${it.displayName}" },
                if (mlBundle != null) "ML ready: ${mlBundle.displayName}" else "ML: using Android TTS"
            ).joinToString(" | ")
        }

        val fullSummary = if (extraDiag != null && compiled && runtimeLinked) {
            "$baseSummary\n$extraDiag"
        } else {
            baseSummary
        }

        return SonnxStatus(
            compiled = compiled,
            runtimeLinked = runtimeLinked,
            modelCount = models.size,
            enModelName = enBundle?.displayName,
            mlModelName = mlBundle?.displayName,
            hasUsableBundle = enBundle != null || mlBundle != null,
            hasMalayalamModel = mlBundle != null,
            hasError = err != null || enMissingEspeak || (compiled && !runtimeLinked),
            readyModelName = enBundle?.displayName ?: mlBundle?.displayName,
            enStatusLine = enLine,
            mlStatusLine = mlLine,
            summary = fullSummary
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
        val segments = BilingualTextSplitter.splitSentenceChunks(text, maxWords = STREAM_CHUNK_MAX_WORDS)
        if (segments.isEmpty()) {
            mainHandler.post { onDone?.invoke() }
            return
        }
        val bundleAny = findModelBundle(preferMalayalam, requireEspeakFiles = false)
        if (!isRuntimeLibraryPresent() || bundleAny == null) {
            val reason = when {
                !BuildConfig.ENABLE_SHERPA_ONNX -> "not compiled (ENABLE_SHERPA_ONNX=false)"
                !backend.isRuntimeLinked -> "load failed: ${lastLoadError ?: "sherpa-onnx AAR missing"}"
                preferMalayalam -> "ML: using Android TTS"
                else -> "compiled, 0 models in filesDir/tts_models/"
            }
            Log.w(TAG, "speak() unavailable: $reason")
            mainHandler.post { onUnavailable(reason) }
            return
        }

        speakSegmentsInternal(
            segments = segments,
            allowSegmentFallback = false,
            onAudioStarted = null,
            onAndroidFallbackSegment = { _, onSegmentDone -> onSegmentDone() },
            onMidReplyFallback = null,
            onFailedBeforeAudio = { reason -> mainHandler.post { onUnavailable(reason) } },
            onDone = { mainHandler.post { onDone?.invoke() } }
        )
    }

    /**
     * Speaks ordered bilingual sentence chunks gaplessly on a single streaming `AudioTrack`.
     * - Pipelines chunk N+1 synthesis on `Dispatchers.IO` while chunk N plays.
     * - Keeps a buffer of at least 2 seconds.
     * - Waits until `playbackHeadPosition >= totalFramesWritten` (timeout = totalDuration + 1 s)
     *   before calling `stop()` and `release()`.
     * - Invokes [onMidReplyFallback] with remaining text if synthesis fails after audio started.
     */
    fun speakSegments(
        segments: List<BilingualTextSplitter.ScriptSegment>,
        onAndroidFallbackSegment: (segment: BilingualTextSplitter.ScriptSegment, onSegmentDone: () -> Unit) -> Unit,
        onAudioStarted: (() -> Unit)? = null,
        onMidReplyFallback: ((remainingText: String) -> Unit)? = null,
        onFailedBeforeAudio: ((reason: String) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        speakSegmentsInternal(
            segments = segments,
            allowSegmentFallback = true,
            onAudioStarted = onAudioStarted,
            onAndroidFallbackSegment = onAndroidFallbackSegment,
            onMidReplyFallback = onMidReplyFallback,
            onFailedBeforeAudio = onFailedBeforeAudio,
            onDone = onDone
        )
    }

    fun pausePlayback() {
        if (playbackPaused.compareAndSet(false, true)) {
            val tr = activeAudioTrack
            if (tr != null) {
                runCatching {
                    if (tr.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        tr.pause()
                    }
                }
            }
            Log.i(TAG, "sonnx AudioTrack paused (transient audio focus loss)")
        }
    }

    fun resumePlayback() {
        if (playbackPaused.compareAndSet(true, false)) {
            val tr = activeAudioTrack
            if (tr != null) {
                runCatching {
                    if (tr.playState == AudioTrack.PLAYSTATE_PAUSED) {
                        tr.play()
                    }
                }
            }
            Log.i(TAG, "sonnx AudioTrack resumed")
        }
    }

    fun setDucked(ducked: Boolean) {
        playbackDucked.set(ducked)
        val tr = activeAudioTrack
        if (tr != null) {
            runCatching { tr.setVolume(if (ducked) DUCK_VOLUME else 1.0f) }
        }
        Log.i(TAG, "sonnx AudioTrack ducked=$ducked")
    }

    private fun speakSegmentsInternal(
        segments: List<BilingualTextSplitter.ScriptSegment>,
        allowSegmentFallback: Boolean,
        onAudioStarted: (() -> Unit)?,
        onAndroidFallbackSegment: (segment: BilingualTextSplitter.ScriptSegment, onSegmentDone: () -> Unit) -> Unit,
        onMidReplyFallback: ((remainingText: String) -> Unit)? = null,
        onFailedBeforeAudio: ((reason: String) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        if (segments.isEmpty()) {
            mainHandler.post { onDone?.invoke() }
            return
        }

        val myGen = generation.incrementAndGet()
        cancelFlag.set(false)
        playbackPaused.set(false)
        playbackDucked.set(false)
        activeAudioStarted = false
        activeCompletedNormally = false
        activeReplyStartMs = 0L
        activeExpectedDurationMs = 0L
        stopActivePlaybackOnly()

        activeJob = scope.launch {
            var track: AudioTrack? = null
            var trackSampleRate = 0
            var totalFramesWritten = 0L
            var pausedAccumMs = 0L
            var anyAudioPlayed = false
            var anySonnxAudioPlayed = false
            var startedNotified = false
            val keepOnlyOne = isLowFreeRam()

            fun notifyStartedOnce() {
                if (!startedNotified) {
                    startedNotified = true
                    activeAudioStarted = true
                    activeReplyStartMs = System.currentTimeMillis()
                    onAudioStarted?.invoke()
                }
            }

            try {
                var prefetchedIdx = -1
                var prefetchedDeferred = startPrefetchIfPossible(0, segments, myGen, keepOnlyOne)
                if (prefetchedDeferred != null) prefetchedIdx = 0

                for (idx in segments.indices) {
                    if (cancelFlag.get() || myGen != generation.get()) return@launch
                    val seg = segments[idx]
                    val bundle = if (isRuntimeLibraryPresent()) {
                        findModelBundle(seg.isMalayalam, requireEspeakFiles = false)
                    } else null

                    if (bundle == null) {
                        if (!allowSegmentFallback) {
                            onFailedBeforeAudio?.invoke(lastLoadError ?: "No compatible sonnx model found")
                            return@launch
                        }
                        if (track != null) {
                            val drainPaused = waitForTrackDrain(track, totalFramesWritten, trackSampleRate, myGen)
                            pausedAccumMs += drainPaused
                            releaseTrackQuietly(track)
                            track = null
                            trackSampleRate = 0
                            totalFramesWritten = 0L
                        }
                        if (cancelFlag.get() || myGen != generation.get()) return@launch
                        notifyStartedOnce()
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

                    // Start synthesizing chunk N+1 in parallel BEFORE chunk N plays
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
                        val detail = lastLoadError
                            ?: "sonnx synthesis produced no audio | ${describeBundlePaths(bundle)}"
                        if (!allowSegmentFallback) {
                            onFailedBeforeAudio?.invoke(detail)
                            return@launch
                        }
                        // If we already started speaking, hand remaining text seamlessly to next engine
                        if (anyAudioPlayed && onMidReplyFallback != null) {
                            if (track != null) {
                                pausedAccumMs += waitForTrackDrain(track, totalFramesWritten, trackSampleRate, myGen)
                                releaseTrackQuietly(track)
                                track = null
                                trackSampleRate = 0
                                totalFramesWritten = 0L
                            }
                            val remainingText = segments.drop(idx).joinToString(" ") { it.text }.trim()
                            Log.w(TAG, "sonnx failed mid-reply at chunk=$idx/${segments.size} ($detail) — continuing remaining text on next engine")
                            if (remainingText.isNotBlank()) {
                                mainHandler.post { onMidReplyFallback(remainingText) }
                                return@launch
                            }
                        }
                        if (track != null) {
                            pausedAccumMs += waitForTrackDrain(track, totalFramesWritten, trackSampleRate, myGen)
                            releaseTrackQuietly(track)
                            track = null
                            trackSampleRate = 0
                            totalFramesWritten = 0L
                        }
                        notifyStartedOnce()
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
                        if (playbackDucked.get()) {
                            runCatching { track?.setVolume(DUCK_VOLUME) }
                        }
                        if (!playbackPaused.get()) {
                            track?.play()
                        }
                    }
                    val activeTrack = track
                    if (activeTrack == null) {
                        if (anyAudioPlayed && onMidReplyFallback != null) {
                            val remainingText = segments.drop(idx).joinToString(" ") { it.text }.trim()
                            mainHandler.post { onMidReplyFallback(remainingText) }
                        } else {
                            onFailedBeforeAudio?.invoke("AudioTrack initialization failed")
                        }
                        return@launch
                    }

                    notifyStartedOnce()
                    anyAudioPlayed = true
                    anySonnxAudioPlayed = true

                    val chunkDurationMs = (samplesToWrite.size.toLong() * 1000L) / targetRate.coerceAtLeast(1)
                    activeExpectedDurationMs += chunkDurationMs

                    val writeOutcome = withContext(Dispatchers.IO) {
                        writeFloatPcmStreaming(activeTrack, samplesToWrite, myGen)
                    }
                    totalFramesWritten += writeOutcome.framesWritten
                    pausedAccumMs += writeOutcome.pausedMs
                    if (!writeOutcome.ok || cancelFlag.get() || myGen != generation.get()) {
                        return@launch
                    }
                }

                // Wait until playbackHeadPosition reaches totalFramesWritten (timeout = totalDuration + 1s)
                if (track != null && totalFramesWritten > 0L && trackSampleRate > 0) {
                    pausedAccumMs += waitForTrackDrain(track, totalFramesWritten, trackSampleRate, myGen)
                }

                if (!cancelFlag.get() && myGen == generation.get()) {
                    val succeeded = if (allowSegmentFallback) anyAudioPlayed else anySonnxAudioPlayed
                    if (!succeeded) {
                        onFailedBeforeAudio?.invoke(lastLoadError ?: "sonnx synthesis produced no audio")
                    } else {
                        activeCompletedNormally = true
                        val playedMs = if (activeReplyStartMs > 0L) {
                            (System.currentTimeMillis() - activeReplyStartMs - pausedAccumMs).coerceAtLeast(0L)
                        } else 0L
                        Log.i(TAG, "TTS done engine=sonnx played=${playedMs}ms expected=${activeExpectedDurationMs}ms frames=$totalFramesWritten")
                        onDone?.invoke()
                    }
                }
            } catch (t: Throwable) {
                val root = unwrapThrowable(t)
                if (root is kotlinx.coroutines.CancellationException) throw root
                val detail = formatThrowable(root)
                recordLoadError(detail, root)
                if (!cancelFlag.get() && myGen == generation.get()) {
                    if (anyAudioPlayed && onMidReplyFallback != null) {
                        onMidReplyFallback(segments.joinToString(" ") { it.text }.trim())
                    } else {
                        onFailedBeforeAudio?.invoke(detail)
                    }
                }
            } finally {
                track?.let { tr -> releaseTrackQuietly(tr) }
            }
        }
    }

    private suspend fun waitForTrackDrain(
        track: AudioTrack,
        totalFramesWritten: Long,
        sampleRate: Int,
        myGen: Int
    ): Long = withContext(Dispatchers.IO) {
        if (totalFramesWritten <= 0L || sampleRate <= 0) return@withContext 0L
        val expectedTotalMs = (totalFramesWritten * 1000L) / sampleRate
        val drainTimeoutMs = expectedTotalMs + DRAIN_TIMEOUT_EXTRA_MS
        val startMs = System.currentTimeMillis()
        var pausedMs = 0L

        while (!cancelFlag.get() && myGen == generation.get()) {
            if (playbackPaused.get()) {
                Thread.sleep(DRAIN_POLL_MS)
                pausedMs += DRAIN_POLL_MS
                continue
            }
            val headFrames = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(totalFramesWritten)
            if (headFrames >= totalFramesWritten) {
                break
            }
            val activeElapsed = System.currentTimeMillis() - startMs - pausedMs
            if (activeElapsed >= drainTimeoutMs) {
                Log.w(TAG, "sonnx AudioTrack drain timeout after ${activeElapsed}ms (head=$headFrames/$totalFramesWritten)")
                break
            }
            Thread.sleep(DRAIN_POLL_MS)
        }
        // Small safety tail so hardware DAC buffer finishes emitting the final syllable
        if (!cancelFlag.get() && myGen == generation.get()) {
            runCatching { Thread.sleep(60L) }
        }
        pausedMs
    }

    private fun releaseTrackQuietly(track: AudioTrack) {
        if (activeAudioTrack === track) activeAudioTrack = null
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING || track.playState == AudioTrack.PLAYSTATE_PAUSED) {
                track.stop()
            }
        }
        runCatching { track.release() }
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
        val bundle = findModelBundle(seg.isMalayalam, requireEspeakFiles = false)
        if (bundle == null) {
            null
        } else {
            scope.async(Dispatchers.IO) {
                if (cancelFlag.get() || myGen != generation.get()) return@async null
                try {
                    ensureBundledModelSyncedBlocking(bundle.modelDir.name)
                    val resolvedDataDir = if (bundle.isMmsModel) {
                        null
                    } else {
                        File(bundle.modelDir, ESPEAK_DIR_NAME)
                    }
                    backend.synthesize(
                        modelFile = bundle.modelFile,
                        tokensFile = bundle.tokensFile,
                        dataDir = resolvedDataDir,
                        isMmsModel = bundle.isMmsModel,
                        text = seg.text,
                        keepOnlyOneLoaded = keepOnlyOne,
                        isCancelled = { cancelFlag.get() || myGen != generation.get() }
                    )
                } catch (t: Throwable) {
                    val root = unwrapThrowable(t)
                    val detail = "${formatThrowable(root)} | ${describeBundlePaths(bundle)}"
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
     * Logs traceable reason + caller and `TTS CUT` if a reply was actively playing.
     */
    fun stopSpeaking(reason: String = "unspecified", caller: String = "unknown") {
        val wasPlaying = activeAudioStarted && !activeCompletedNormally && activeJob?.isActive == true
        if (wasPlaying) {
            val playedMs = if (activeReplyStartMs > 0L) (System.currentTimeMillis() - activeReplyStartMs).coerceAtLeast(0L) else 0L
            Log.w(TAG, "TTS CUT reason=$reason caller=$caller engine=sonnx played=${playedMs}ms expected=${activeExpectedDurationMs}ms")
        } else {
            Log.d(TAG, "sonnx stopSpeaking reason=$reason caller=$caller (active=$wasPlaying)")
        }
        cancelFlag.set(true)
        playbackPaused.set(false)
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
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING || track.playState == AudioTrack.PLAYSTATE_PAUSED) {
                    track.pause()
                    track.flush()
                }
                track.stop()
            }
            runCatching { track.release() }
        }
    }

    private fun findModelBundle(isMalayalam: Boolean, requireEspeakFiles: Boolean): ModelBundle? {
        val models = listInstalledModels()
        if (models.isEmpty()) return null

        val usable = models.mapNotNull { onnx ->
            val dir = onnx.parentFile ?: return@mapNotNull null
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 0L }
                ?: return@mapNotNull null
            val dirName = dir.name.ifBlank { onnx.nameWithoutExtension }
            val lower = "${dir.absolutePath}/${onnx.name}".lowercase(Locale.US)
            val isMms = lower.contains("vits-mms") || lower.contains("_mms_") || lower.contains("-mms-")
            // Always resolve espeak-ng-data strictly under filesDir/tts_models/<model>/, never assets
            val dataDir = if (isMms) null else File(dir, ESPEAK_DIR_NAME)
            if (requireEspeakFiles && dataDir != null && countFilesRecursive(dataDir) <= 0) {
                return@mapNotNull null
            }
            val isMl = isMalayalamModelPath(lower)
            ModelBundle(
                displayName = dirName,
                modelDir = dir,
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

    private data class WriteOutcome(val ok: Boolean, val framesWritten: Long, val pausedMs: Long)

    private fun createStreamingTrack(sampleRate: Int): AudioTrack? {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        // Buffer at least 2 seconds of 16-bit mono PCM (sampleRate * 2 bytes/frame * 2 s)
        val twoSecondBufBytes = sampleRate * 2 * 2
        val targetBufBytes = maxOf(minBuf * 2, twoSecondBufBytes)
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
                .setBufferSizeInBytes(targetBufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "sonnx AudioTrack build failed: ${formatThrowable(t)}", t)
            null
        }
    }

    private fun writeFloatPcmStreaming(track: AudioTrack, samples: FloatArray, myGen: Int): WriteOutcome {
        val chunkSize = 2048
        val pcmChunk = ShortArray(chunkSize)
        var offset = 0
        var totalWritten = 0L
        var pausedMs = 0L
        while (offset < samples.size) {
            if (cancelFlag.get() || myGen != generation.get()) {
                return WriteOutcome(ok = false, framesWritten = totalWritten, pausedMs = pausedMs)
            }
            while (playbackPaused.get()) {
                if (cancelFlag.get() || myGen != generation.get()) {
                    return WriteOutcome(ok = false, framesWritten = totalWritten, pausedMs = pausedMs)
                }
                Thread.sleep(DRAIN_POLL_MS)
                pausedMs += DRAIN_POLL_MS
            }
            val count = minOf(chunkSize, samples.size - offset)
            for (i in 0 until count) {
                pcmChunk[i] = (samples[offset + i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
            }
            val written = track.write(pcmChunk, 0, count)
            if (written < 0) {
                Log.w(TAG, "AudioTrack.write error=$written")
                return WriteOutcome(ok = false, framesWritten = totalWritten, pausedMs = pausedMs)
            }
            totalWritten += written
            offset += count
        }
        return WriteOutcome(ok = true, framesWritten = totalWritten, pausedMs = pausedMs)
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
        stopSpeaking(reason = "engine_release", caller = "SherpaTtsEngine.release")
        backend.releaseAll()
        scope.cancel()
    }

    private data class ModelBundle(
        val displayName: String,
        val modelDir: File,
        val modelFile: File,
        val tokensFile: File,
        val dataDir: File?,
        val isMmsModel: Boolean,
        val isMalayalam: Boolean
    )

    companion object {
        internal const val TAG = "KairosTTS"
        private const val MODELS_DIR_NAME = "tts_models"
        internal const val ESPEAK_DIR_NAME = "espeak-ng-data"
        private const val LOW_RAM_THRESHOLD_BYTES = 900L * 1024L * 1024L
        private const val STREAM_CHUNK_MAX_WORDS = 12
        private const val DRAIN_POLL_MS = 25L
        private const val DRAIN_TIMEOUT_EXTRA_MS = 1_000L
        private const val DUCK_VOLUME = 0.25f

        internal fun countFilesRecursive(dir: File?): Int {
            if (dir == null || !dir.isDirectory) return 0
            return runCatching {
                dir.walkTopDown().count { it.isFile }
            }.getOrDefault(0)
        }

        internal fun buildPathStatusSuffix(modelFile: File, tokensFile: File, dataDir: File?, isMmsModel: Boolean): String {
            val m = "modelPath=${modelFile.absolutePath}(exists=${modelFile.exists()},size=${modelFile.length()})"
            val t = "tokensPath=${tokensFile.absolutePath}(exists=${tokensFile.exists()},size=${tokensFile.length()})"
            val d = if (isMmsModel) {
                "dataDir=<none/mms>"
            } else {
                val files = countFilesRecursive(dataDir)
                val path = dataDir?.absolutePath ?: "<null>"
                "dataDir=$path(exists=${dataDir?.exists() == true},files=$files)"
            }
            return "$m | $t | $d"
        }

        private fun buildPathStatusSuffix(bundle: ModelBundle): String {
            return buildPathStatusSuffix(bundle.modelFile, bundle.tokensFile, bundle.dataDir, bundle.isMmsModel)
        }

        private fun describeBundlePaths(bundle: ModelBundle): String = buildPathStatusSuffix(bundle)

        internal fun normalizeToAscii(raw: String): String {
            val nfd = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD)
            return nfd
                .replace(Regex("\\p{M}+"), "")
                .replace('\u2018', '\'')
                .replace('\u2019', '\'')
                .replace('\u201C', '"')
                .replace('\u201D', '"')
                .replace('\u2013', '-')
                .replace('\u2014', '-')
                .replace('\u2026', '.')
                .replace(Regex("[^\\x20-\\x7E]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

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
 */
private class ReflectiveSherpaTtsBackend(
    private val ttsCls: Class<*>,
    private val ttsConfigCls: Class<*>,
    private val modelConfigCls: Class<*>,
    private val vitsConfigCls: Class<*>,
    private val ensureModelFilesComplete: (File) -> Unit,
    private val onDiagnostic: (diagnosticLine: String, sampleRate: Int?, sampleCount: Int?) -> Unit,
    private val onError: (String) -> Unit,
    private val onSelfTestFailed: (String) -> Unit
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

        modelFile.parentFile?.let { ensureModelFilesComplete(it) }
        val resolvedDataDir = if (isMmsModel) null else dataDir?.absoluteFile
        val espeakCount = SherpaTtsEngine.countFilesRecursive(resolvedDataDir)
        val pathSummary = SherpaTtsEngine.buildPathStatusSuffix(modelFile, tokensFile, resolvedDataDir, isMmsModel)

        Log.i(SherpaTtsEngine.TAG, "sonnx synthesize start | textLen=${text.length} | $pathSummary")
        onDiagnostic(pathSummary, null, null)

        if (!modelFile.exists() || modelFile.length() <= 0L) {
            onError("sonnx model file missing/empty | $pathSummary")
            return null
        }
        if (!tokensFile.exists() || tokensFile.length() <= 0L) {
            onError("sonnx tokens.txt missing/empty | $pathSummary")
            return null
        }
        if (!isMmsModel && (resolvedDataDir == null || !resolvedDataDir.isDirectory || espeakCount <= 0)) {
            onError("sonnx espeak-ng-data missing/empty (files=$espeakCount) | $pathSummary")
            return null
        }

        val tts = synchronized(instanceLock) {
            if (keepOnlyOneLoaded && !cachedInstances.containsKey(key) && cachedInstances.isNotEmpty()) {
                val keysToDrop = cachedInstances.keys.toList()
                keysToDrop.forEach { oldKey ->
                    cachedInstances.remove(oldKey)?.let { oldObj ->
                        runCatching { ttsCls.getMethod("release").invoke(oldObj) }
                    }
                }
            }
            cachedInstances[key] ?: buildOfflineTts(modelFile, tokensFile, resolvedDataDir, isMmsModel).also {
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

            // Attempt 1: original text
            val attempt1 = invokeGenerate(genMethod, tts, text, "attempt1")
            if (isCancelled()) return null
            if (attempt1 != null && attempt1.samples.isNotEmpty()) {
                onDiagnostic(pathSummary, attempt1.sampleRate, attempt1.samples.size)
                return attempt1
            }

            // Attempt 2: trimmed + ASCII-normalized retry
            val normalized = SherpaTtsEngine.normalizeToAscii(text)
            if (normalized.isNotBlank()) {
                Log.w(
                    SherpaTtsEngine.TAG,
                    "sonnx attempt1 returned 0 samples; retrying ASCII-normalized text=\"$normalized\""
                )
                val attempt2 = invokeGenerate(genMethod, tts, normalized, "attempt2-ascii")
                if (isCancelled()) return null
                if (attempt2 != null && attempt2.samples.isNotEmpty()) {
                    onDiagnostic(pathSummary, attempt2.sampleRate, attempt2.samples.size)
                    return attempt2
                }
                val sr = attempt2?.sampleRate ?: attempt1?.sampleRate ?: 0
                val count = attempt2?.samples?.size ?: 0
                onDiagnostic(pathSummary, sr, count)
                onError("sonnx synthesis produced no audio (0 samples after ASCII retry, sr=$sr) | $pathSummary")
                return null
            }

            val sr = attempt1?.sampleRate ?: 0
            onDiagnostic(pathSummary, sr, 0)
            onError("sonnx synthesis produced no audio (0 samples, sr=$sr, empty ASCII retry) | $pathSummary")
            null
        } finally {
            if (activeTtsInstance === tts) activeTtsInstance = null
            if (activeThread === Thread.currentThread()) activeThread = null
        }
    }

    private fun invokeGenerate(
        genMethod: java.lang.reflect.Method,
        tts: Any,
        inputText: String,
        label: String
    ): SherpaSynthesizedAudio? {
        val audioObj = genMethod.invoke(tts, inputText, 0, 1.0f)
        if (audioObj == null) {
            Log.w(SherpaTtsEngine.TAG, "sonnx generate($label) returned null for len=${inputText.length}")
            return null
        }
        val samples = readFieldOrGetter(audioObj, "samples", "getSamples") as? FloatArray ?: FloatArray(0)
        val sampleRate = (readFieldOrGetter(audioObj, "sampleRate", "getSampleRate") as? Int) ?: 22050
        Log.i(
            SherpaTtsEngine.TAG,
            "sonnx generate($label) sampleRate=$sampleRate samples=${samples.size} textLen=${inputText.length}"
        )
        return SherpaSynthesizedAudio(samples, sampleRate)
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
        // Piper/VITS requires absolute filesystem path to espeak-ng-data under filesDir/tts_models/<model>/
        if (!isMmsModel && dataDir != null && dataDir.isDirectory) {
            setFieldOrSetter(vitsConfig, "dataDir", dataDir.absolutePath)
        }

        val modelConfig = modelConfigCls.getDeclaredConstructor().newInstance()
        setFieldOrSetter(modelConfig, "vits", vitsConfig)
        setFieldOrSetter(modelConfig, "numThreads", 2)
        setFieldOrSetter(modelConfig, "debug", true)
        setFieldOrSetter(modelConfig, "provider", "cpu")

        val ttsConfig = ttsConfigCls.getDeclaredConstructor().newInstance()
        setFieldOrSetter(ttsConfig, "model", modelConfig)

        Log.i(
            SherpaTtsEngine.TAG,
            "Initializing OfflineTts | model=${modelFile.absolutePath} | tokens=${tokensFile.absolutePath} | " +
                "dataDir=${if (isMmsModel) "<none/mms>" else dataDir?.absolutePath.orEmpty()}"
        )
        val instance = instantiateOfflineTts(ttsConfig)
        verifySelfTestOrRelease(instance, modelFile, tokensFile, dataDir, isMmsModel)
        return instance
    }

    /**
     * Phase 1 self-test: calls `generate("Hello")` immediately after loading `OfflineTts`.
     * If 0 samples are returned (for example when an AAR ignores `dataDir`), releases the
     * instance and marks `sonnx` as "not ready" so `TtsManager` falls through cleanly.
     */
    private fun verifySelfTestOrRelease(
        tts: Any,
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        isMmsModel: Boolean
    ) {
        val pathSummary = SherpaTtsEngine.buildPathStatusSuffix(modelFile, tokensFile, dataDir, isMmsModel)
        val result = try {
            val genMethod = ttsCls.getMethod(
                "generate",
                String::class.java,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            invokeGenerate(genMethod, tts, "Hello", "self-test")
        } catch (t: Throwable) {
            val detail = "sonnx self-test generate(\"Hello\") threw ${SherpaTtsEngine.formatThrowable(t)}"
            runCatching { ttsCls.getMethod("release").invoke(tts) }
            onDiagnostic(pathSummary, 0, 0)
            onSelfTestFailed(detail)
            throw IllegalStateException(detail, t)
        }
        val sr = result?.sampleRate ?: 0
        val count = result?.samples?.size ?: 0
        onDiagnostic(pathSummary, sr, count)
        if (result == null || count == 0) {
            val detail = "self-test generate(\"Hello\") returned 0 samples (sr=$sr)"
            Log.e(SherpaTtsEngine.TAG, "sonnx $detail | $pathSummary")
            runCatching { ttsCls.getMethod("release").invoke(tts) }
            onSelfTestFailed(detail)
            throw IllegalStateException(detail)
        }
        Log.i(SherpaTtsEngine.TAG, "sonnx self-test PASSED: generate(\"Hello\") sr=$sr samples=$count")
    }

    /**
     * Pinned `k2-fsa/sherpa-onnx` Kotlin API (`v2.0.4`) exposes:
     *   `public OfflineTts(android.content.res.AssetManager assetManager, OfflineTtsConfig config)`
     * Passing `null` for `assetManager` triggers filesystem loading via `newFromFile(config)`.
     */
    private fun instantiateOfflineTts(ttsConfig: Any): Any {
        val ctors = ttsCls.constructors
        val availableDesc = ctors.joinToString("; ") { c ->
            c.parameterTypes.joinToString(", ", prefix = "(", postfix = ")") { it.name }
        }
        Log.i(SherpaTtsEngine.TAG, "OfflineTts constructors in linked AAR: $availableDesc")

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

    override fun isAnyWarm(): Boolean = cachedInstances.isNotEmpty()

    override fun warmUp(
        modelFile: File,
        tokensFile: File,
        dataDir: File?,
        isMmsModel: Boolean
    ): Boolean {
        val key = modelFile.absolutePath
        val resolvedDataDir = if (isMmsModel) null else dataDir?.absoluteFile
        if (!modelFile.exists() || modelFile.length() <= 0L) return false
        if (!tokensFile.exists() || tokensFile.length() <= 0L) return false
        if (!isMmsModel && (resolvedDataDir == null || !resolvedDataDir.isDirectory || SherpaTtsEngine.countFilesRecursive(resolvedDataDir) <= 0)) {
            return false
        }
        return try {
            synchronized(instanceLock) {
                if (!cachedInstances.containsKey(key)) {
                    cachedInstances[key] = buildOfflineTts(modelFile, tokensFile, resolvedDataDir, isMmsModel)
                }
            }
            true
        } catch (t: Throwable) {
            val detail = SherpaTtsEngine.formatThrowable(t)
            onError("sonnx warm-up failed: $detail")
            false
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
        fun createOrNoOp(
            ensureModelFilesComplete: (File) -> Unit,
            onDiagnostic: (diagnosticLine: String, sampleRate: Int?, sampleCount: Int?) -> Unit,
            onError: (String) -> Unit,
            onSelfTestFailed: (String) -> Unit
        ): SherpaTtsBackend {
            return try {
                val ttsCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
                val ttsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
                val modelConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
                val vitsConfigCls = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")
                ReflectiveSherpaTtsBackend(
                    ttsCls = ttsCls,
                    ttsConfigCls = ttsConfigCls,
                    modelConfigCls = modelConfigCls,
                    vitsConfigCls = vitsConfigCls,
                    ensureModelFilesComplete = ensureModelFilesComplete,
                    onDiagnostic = onDiagnostic,
                    onError = onError,
                    onSelfTestFailed = onSelfTestFailed
                )
            } catch (t: Throwable) {
                val detail = SherpaTtsEngine.formatThrowable(t)
                Log.e(SherpaTtsEngine.TAG, "Failed linking Sherpa-ONNX classes: $detail", t)
                onError(detail)
                NoOpSherpaTtsBackend
            }
        }
    }
}
