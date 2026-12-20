package com.adhdcompanion.focus.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * MediaPlayer-based Neural Cloud TTS engine with disk LRU/age caching (`cacheDir/tts_<hash>.mp3`)
 * designed specifically for HyperOS / Redmi Pad SE 4G devices where Google TTS voice-data downloads
 * may be hidden and local Malayalam TTS sounds robotic.
 *
 * Routing behavior:
 * - Detects Malayalam Unicode (`[\u0D00-\u0D7F]`) and strips Markdown, emojis, URLs, JSON blocks,
 *   and debug tags before synthesis.
 * - Uses cloud TTS when `forceLocal == false`, network is available, encrypted endpoint + API key
 *   are configured in Settings, AND either Malayalam is detected OR `Prefer Neural Cloud TTS` is ON.
 * - Supports Google Cloud TTS REST (`texttospeech.googleapis.com` JSON `audioContent`) as well as
 *   OpenAI-compatible / custom proxy endpoints returning raw MP3/WAV bytes or `{ "audioContent": "..." }`.
 * - Caches synthesized files in `cacheDir/tts_<hash>.mp3` (auto-pruned: >24h old removed, max 20 files).
 * - On ANY network error, missing key, timeout, offline state, or playback error, invokes
 *   [onFallbackLocal] immediately so Android `TextToSpeech` takes over seamlessly.
 */
class TtsManager(
    context: Context,
    private val prefs: SecurePrefsManager
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val requestGeneration = AtomicInteger(0)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private var activeCloudJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    /**
     * Returns `true` if [rawText] should be attempted via Neural Cloud TTS right now.
     */
    fun shouldUseCloudTts(rawText: String, forceLocal: Boolean = false): Boolean {
        if (forceLocal) return false
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isBlank()) return false
        if (!prefs.hasCloudTtsConfig()) return false
        if (!isNetworkAvailable()) return false
        return containsMalayalam(cleaned) || prefs.preferNeuralCloudTts
    }

    /**
     * Attempts to speak [rawText] using cached or freshly fetched Neural Cloud TTS via `MediaPlayer`.
     * If cloud TTS is skipped or fails for any reason, invokes [onFallbackLocal] with the cleaned text.
     * Always invokes [onDone] on the main thread when playback completes (unless barged in).
     */
    fun speakCloudOrFallback(
        rawText: String,
        forceLocal: Boolean = false,
        onFallbackLocal: (cleanedText: String) -> Unit,
        onDone: (() -> Unit)? = null
    ) {
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isBlank()) {
            mainHandler.post { onDone?.invoke() }
            return
        }

        if (!shouldUseCloudTts(cleaned, forceLocal)) {
            mainHandler.post { onFallbackLocal(cleaned) }
            return
        }

        val endpoint = prefs.cloudTtsEndpoint.orEmpty()
        val apiKey = prefs.cloudTtsApiKey.orEmpty()
        val languageCode = if (containsMalayalam(cleaned)) "ml-IN" else "en-IN"
        val myGen = requestGeneration.incrementAndGet()

        stopCloudPlaybackOnly()

        activeCloudJob = scope.launch {
            val cachedOrFetched = withContext(Dispatchers.IO) {
                runCatching {
                    pruneCache()
                    val cacheKey = sha256Short("$endpoint|$languageCode|$cleaned")
                    val cachedMp3 = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.mp3")
                    val cachedWav = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.wav")
                    when {
                        cachedMp3.isFile && cachedMp3.length() > MIN_AUDIO_BYTES -> {
                            cachedMp3.setLastModified(System.currentTimeMillis())
                            cachedMp3
                        }
                        cachedWav.isFile && cachedWav.length() > MIN_AUDIO_BYTES -> {
                            cachedWav.setLastModified(System.currentTimeMillis())
                            cachedWav
                        }
                        else -> fetchAndCacheAudio(endpoint, apiKey, languageCode, cleaned, cacheKey)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Cloud TTS failed, falling back to local TTS: ${err.message}")
                }.getOrNull()
            }

            // Barge-in or newer utterance superseded this request
            if (myGen != requestGeneration.get()) return@launch

            if (cachedOrFetched == null || !cachedOrFetched.exists()) {
                onFallbackLocal(cleaned)
                return@launch
            }

            val started = playAudioFile(
                file = cachedOrFetched,
                generation = myGen,
                onDone = onDone,
                onPlaybackError = {
                    if (myGen == requestGeneration.get()) {
                        runCatching { cachedOrFetched.delete() }
                        onFallbackLocal(cleaned)
                    }
                }
            )
            if (!started && myGen == requestGeneration.get()) {
                onFallbackLocal(cleaned)
            }
        }
    }

    /**
     * Cancels any in-flight cloud TTS fetch and cleanly stops, resets, and releases `MediaPlayer`.
     */
    fun stopSpeaking() {
        requestGeneration.incrementAndGet()
        stopCloudPlaybackOnly()
    }

    private fun stopCloudPlaybackOnly() {
        activeCloudJob?.cancel()
        activeCloudJob = null
        releaseMediaPlayerSafely()
    }

    private fun releaseMediaPlayerSafely() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        runCatching {
            if (mp.isPlaying) mp.stop()
        }
        runCatching { mp.reset() }
        runCatching { mp.release() }
    }

    private fun playAudioFile(
        file: File,
        generation: Int,
        onDone: (() -> Unit)?,
        onPlaybackError: () -> Unit
    ): Boolean {
        return try {
            releaseMediaPlayerSafely()
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    releaseMediaPlayerSafely()
                    if (generation == requestGeneration.get()) {
                        mainHandler.post { onDone?.invoke() }
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "MediaPlayer error what=$what extra=$extra")
                    releaseMediaPlayerSafely()
                    if (generation == requestGeneration.get()) {
                        mainHandler.post { onPlaybackError() }
                    }
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            true
        } catch (t: Throwable) {
            Log.w(TAG, "MediaPlayer prepare/start failed: ${t.message}")
            releaseMediaPlayerSafely()
            false
        }
    }

    private fun fetchAndCacheAudio(
        endpoint: String,
        apiKey: String,
        languageCode: String,
        text: String,
        cacheKey: String
    ): File {
        val isGoogleCloudTts = endpoint.contains("texttospeech.googleapis.com", ignoreCase = true)
        val requestUrl = if (isGoogleCloudTts && !endpoint.contains("key=")) {
            val sep = if (endpoint.contains("?")) "&" else "?"
            "$endpoint${sep}key=$apiKey"
        } else {
            endpoint
        }

        val payload: Map<String, Any> = if (isGoogleCloudTts) {
            mapOf(
                "input" to mapOf("text" to text),
                "voice" to mapOf(
                    "languageCode" to languageCode,
                    "ssmlGender" to "NEUTRAL"
                ),
                "audioConfig" to mapOf(
                    "audioEncoding" to "MP3",
                    "speakingRate" to if (languageCode == "ml-IN") 0.96 else 1.0
                )
            )
        } else {
            // OpenAI-compatible / custom proxy TTS schema (works with custom Malayalam neural servers too)
            mapOf(
                "model" to "tts-1",
                "input" to text,
                "text" to text,
                "voice" to "alloy",
                "language" to languageCode,
                "response_format" to "mp3"
            )
        }

        val requestBuilder = Request.Builder()
            .url(requestUrl)
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))

        if (!isGoogleCloudTts) {
            requestBuilder.addHeader("Authorization", "Bearer $apiKey")
            requestBuilder.addHeader("xi-api-key", apiKey)
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Cloud TTS HTTP ${response.code}")
            }
            val body = response.body ?: throw IOException("Cloud TTS returned empty body.")
            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
            val bytes: ByteArray
            val ext: String

            if (contentType.contains("application/json")) {
                val rawJson = body.string()
                val root = JsonParser.parseString(rawJson).asJsonObject
                val b64 = root.get("audioContent")?.asString
                    ?: root.get("audio")?.asString
                    ?: throw IOException("Cloud TTS JSON missing audioContent field.")
                bytes = Base64.decode(b64, Base64.DEFAULT)
                ext = if (rawJson.contains("wav", ignoreCase = true) && !rawJson.contains("mp3", ignoreCase = true)) {
                    "wav"
                } else {
                    "mp3"
                }
            } else {
                bytes = body.bytes()
                ext = if (contentType.contains("wav") || contentType.contains("wave")) "wav" else "mp3"
            }

            if (bytes.size <= MIN_AUDIO_BYTES) {
                throw IOException("Cloud TTS returned unexpectedly small audio (${bytes.size} bytes).")
            }

            val outFile = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.$ext")
            val tmpFile = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.$ext.tmp")
            FileOutputStream(tmpFile).use { it.write(bytes) }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            pruneCache()
            return outFile
        }
    }

    /**
     * Keeps `cacheDir/tts_*` bounded: removes files older than 24 hours and trims
     * remaining files to at most the 20 most recently used entries.
     */
    fun pruneCache() {
        runCatching {
            val now = System.currentTimeMillis()
            val files = appContext.cacheDir
                .listFiles { _, name -> name.startsWith(CACHE_PREFIX) }
                ?.toList()
                .orEmpty()
                .toMutableList()

            val iterator = files.iterator()
            while (iterator.hasNext()) {
                val file = iterator.next()
                if (now - file.lastModified() > MAX_CACHE_AGE_MS || file.name.endsWith(".tmp")) {
                    file.delete()
                    iterator.remove()
                }
            }

            if (files.size > MAX_CACHE_FILES) {
                files.sortByDescending { it.lastModified() }
                files.drop(MAX_CACHE_FILES).forEach { it.delete() }
            }
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                append("%02x".format(Locale.US, digest[i]))
            }
        }
    }

    fun release() {
        stopSpeaking()
        scope.cancel()
    }

    companion object {
        private const val TAG = "TtsManager"
        private const val CACHE_PREFIX = "tts_"
        private const val MAX_CACHE_FILES = 20
        private const val MAX_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        private const val MIN_AUDIO_BYTES = 128

        private val MALAYALAM_REGEX = Regex("[\\u0D00-\\u0D7F]")
        private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```")
        private val INLINE_JSON_REGEX = Regex("\\{\\s*\"[a-zA-Z0-9_]+\"\\s*:[\\s\\S]*?\\}")
        private val DEBUG_TAG_REGEX = Regex("<[^>]+>|\\[[a-z_]{3,28}]")
        private val URL_REGEX = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^]]+)]\\([^)]+\\)")
        private val MARKDOWN_CHARS_REGEX = Regex("[*_`~#>|\\[\\]{}]")
        private val EMOJI_AND_SYMBOL_REGEX = Regex("[\\p{So}\\p{Sk}\\uFE0F\\u200D]")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun containsMalayalam(text: String): Boolean = MALAYALAM_REGEX.containsMatchIn(text)

        /**
         * Strips code blocks, inline JSON objects, debug/action tags, URLs, Markdown,
         * and emojis so both cloud neural TTS and local Android TTS sound clean and natural.
         */
        fun sanitizeForSpeech(raw: String): String {
            return raw
                .replace(CODE_BLOCK_REGEX, " ")
                .replace(INLINE_JSON_REGEX, " ")
                .replace(MARKDOWN_LINK_REGEX, "$1")
                .replace(URL_REGEX, " ")
                .replace(DEBUG_TAG_REGEX, " ")
                .replace(Regex("(?m)^\\s*[-•+]\\s+"), "")
                .replace(MARKDOWN_CHARS_REGEX, " ")
                .replace(EMOJI_AND_SYMBOL_REGEX, " ")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
        }
    }
}
