package com.adhdcompanion.focus.jarvis

import android.content.Context
import android.os.Process
import android.util.Log
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline English STT engine backed by `com.alphacephei:vosk-android` (`vosk-model-small-en-in-0.4`).
 *
 * - Copies bundled `assets/vosk_model_en/` into `filesDir/vosk_model_en/` off the main thread,
 *   comparing recursive file counts so partial copies are automatically repaired.
 * - Loads [Model] lazily on a low-priority background thread so startup stays lean on 4 GB RAM.
 * - Used as (a) an English-only pre-check to skip empty/`[unk]` noise clips before calling cloud
 *   APIs, and (b) the offline last-resort STT fallback when Groq & Gemini are rate limited or offline.
 */
class VoskSttEngine(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelLock = Any()
    private val copyAttempted = AtomicBoolean(false)

    @Volatile
    private var model: Model? = null

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var isWarming: Boolean = false

    val modelDir: File
        get() = File(appContext.filesDir, MODEL_DIR_NAME)

    init {
        ensureModelCopiedAsync()
    }

    fun isModelFilesPresent(): Boolean {
        val dir = modelDir
        return dir.isDirectory &&
            (File(dir, "am").isDirectory || File(dir, "conf").isDirectory || File(dir, "graph").isDirectory)
    }

    fun isWarm(): Boolean = model != null

    fun isReady(): Boolean = model != null || isModelFilesPresent()

    fun statusSummary(): String {
        return when {
            model != null -> "Vosk EN ready (warm)"
            isWarming -> "Vosk EN warming…"
            isModelFilesPresent() -> "Vosk EN files ready (cold)"
            !lastError.isNullOrBlank() -> "Vosk unavailable: $lastError"
            else -> "Vosk model missing (filesDir/$MODEL_DIR_NAME/)"
        }
    }

    fun ensureModelCopiedAsync(onComplete: (() -> Unit)? = null) {
        if (!copyAttempted.compareAndSet(false, true)) {
            onComplete?.invoke()
            return
        }
        scope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            try {
                copyAssetDirRecursive(MODEL_DIR_NAME, modelDir)
                Log.i(TAG, "Vosk model asset sync complete: ${statusSummary()}")
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Vosk asset sync failed/skipped: $lastError")
            }
            onComplete?.invoke()
        }
    }

    fun warmUpAsync() {
        if (model != null || isWarming) return
        isWarming = true
        scope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            try {
                copyAssetDirRecursive(MODEL_DIR_NAME, modelDir)
                ensureModelLoadedBlocking()
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Vosk warm-up failed: $lastError")
            } finally {
                isWarming = false
            }
        }
    }

    /**
     * Transcribes 16 kHz mono 16-bit PCM bytes offline.
     * Returns trimmed text (which may be empty or `"[unk]"`), or `null` if Vosk is unavailable.
     */
    fun transcribePcm(pcmBytes: ByteArray): String? {
        if (pcmBytes.isEmpty()) return ""
        val loadedModel = ensureModelLoadedBlocking() ?: return null
        return synchronized(modelLock) {
            try {
                Recognizer(loadedModel, SAMPLE_RATE_HZ.toFloat()).use { recognizer ->
                    recognizer.acceptWaveForm(pcmBytes, pcmBytes.size)
                    val finalJson = recognizer.finalResult.orEmpty()
                    val text = runCatching {
                        JsonParser.parseString(finalJson).asJsonObject.get("text")?.asString?.trim().orEmpty()
                    }.getOrDefault("")
                    Log.i(TAG, "Vosk transcript=\"$text\" bytes=${pcmBytes.size}")
                    text
                }
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Vosk transcribe failed: $lastError")
                null
            }
        }
    }

    private fun ensureModelLoadedBlocking(): Model? {
        model?.let { return it }
        synchronized(modelLock) {
            model?.let { return it }
            if (!isModelFilesPresent()) {
                lastError = "model missing under filesDir/$MODEL_DIR_NAME/"
                return null
            }
            return try {
                val created = Model(modelDir.absolutePath)
                model = created
                lastError = null
                Log.i(TAG, "Vosk model loaded from ${modelDir.absolutePath}")
                created
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                Log.w(TAG, "Vosk Model load error: $lastError", t)
                null
            }
        }
    }

    private fun copyAssetDirRecursive(assetPath: String, targetDir: File) {
        val entries = runCatching { appContext.assets.list(assetPath).orEmpty() }.getOrDefault(emptyArray())
        if (entries.isEmpty()) return
        if (!targetDir.exists()) targetDir.mkdirs()

        val assetCount = countAssetFilesRecursive(assetPath)
        val localCount = countLocalFilesRecursive(targetDir)
        if (assetCount > 0 && localCount >= assetCount) {
            val hasEmpty = targetDir.walkTopDown().any { it.isFile && it.length() <= 0L }
            if (!hasEmpty) return
        }

        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val subEntries = runCatching { appContext.assets.list(childAsset).orEmpty() }.getOrDefault(emptyArray())
            val outFile = File(targetDir, entry)
            if (subEntries.isNotEmpty()) {
                copyAssetDirRecursive(childAsset, outFile)
            } else {
                if (outFile.exists() && outFile.length() > 0L) continue
                outFile.parentFile?.mkdirs()
                val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
                appContext.assets.open(childAsset).use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (outFile.exists()) outFile.delete()
                if (!tmp.renameTo(outFile)) {
                    tmp.copyTo(outFile, overwrite = true)
                    tmp.delete()
                }
            }
        }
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

    private fun countLocalFilesRecursive(dir: File): Int {
        if (!dir.isDirectory) return 0
        return runCatching { dir.walkTopDown().count { it.isFile } }.getOrDefault(0)
    }

    fun release() {
        synchronized(modelLock) {
            runCatching { model?.close() }
            model = null
        }
        scope.cancel()
    }

    companion object {
        private const val TAG = "KairosDebug"
        const val MODEL_DIR_NAME = "vosk_model_en"
        private const val SAMPLE_RATE_HZ = ContinuousListener.SAMPLE_RATE_HZ

        fun isEmptyOrUnknown(transcript: String?): Boolean {
            if (transcript == null) return true
            val cleaned = transcript.lowercase()
                .replace("[unk]", " ")
                .replace(Regex("[^\\p{L}\\p{N}\\s]+"), " ")
                .trim()
            return cleaned.isEmpty()
        }
    }
}
