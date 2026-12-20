package com.adhdcompanion.focus.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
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
 * Unified TTS router supporting:
 *   `Auto (Speechify -> sonnx -> Custom HTTP -> Android TTS)`
 *   `sonnx (Sherpa-ONNX offline)`
 *   `Speechify (cached batch MediaPlayer)`
 *   `Custom HTTP (Google Cloud TTS / OpenAI-compatible / proxy)`
 *   `Android TTS (scored non-espeak ml-IN / en-IN fallback)`
 *
 * Key guarantees:
 * - Normalizes `https://api.speechify.ai/v1/audio/stream` -> `https://api.speechify.ai/v1/audio/speech`
 *   with a clear log warning so batch `MediaPlayer` caching never fails silently on chunked stream responses.
 * - Never logs API keys; logs chosen engine, HTTP status, redacted error bodies, cache hits, and AudioFocus state.
 * - Uses `AudioFocusRequest` (`AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, `USAGE_ASSISTANT`/`CONTENT_TYPE_SPEECH`),
 *   never mutes `STREAM_MUSIC`, and always calls `stop()`/`reset()`/`release()` on `MediaPlayer` plus
 *   abandons audio focus on completion, error, and barge-in.
 * - Keeps `cacheDir/tts_<hash>.mp3` bounded (24h TTL, max 20 files).
 */
class TtsManager(
    context: Context,
    private val prefs: SecurePrefsManager,
    val sherpaTtsEngine: SherpaTtsEngine = SherpaTtsEngine(context)
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val requestGeneration = AtomicInteger(0)

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var activeFocusRequest: AudioFocusRequest? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private var activeCloudJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    private val speechAudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /**
     * Returns `true` when [TtsManager] should attempt Speechify, `sonnx`, or Custom HTTP
     * before falling back to local Android `TextToSpeech`.
     */
    fun shouldUseCloudTts(rawText: String, forceLocal: Boolean = false): Boolean {
        if (forceLocal) return false
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isBlank()) return false

        val mode = prefs.ttsEngineMode
        val hasMl = containsMalayalam(cleaned)
        return when (mode) {
            SecurePrefsManager.TTS_ENGINE_ANDROID -> false
            SecurePrefsManager.TTS_ENGINE_SONNX -> sherpaTtsEngine.isReadyForLanguage(hasMl)
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> isNetworkAvailable() && prefs.hasSpeechifyConfig()
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> isNetworkAvailable() && prefs.hasCustomHttpTtsConfig()
            else -> {
                // AUTO: Speechify -> sonnx -> Custom HTTP -> Android TTS
                val wantsNeural = hasMl || prefs.preferNeuralCloudTts
                if (!wantsNeural) {
                    sherpaTtsEngine.isReadyForLanguage(false)
                } else {
                    (isNetworkAvailable() && prefs.hasSpeechifyConfig()) ||
                        sherpaTtsEngine.isReadyForLanguage(hasMl) ||
                        (isNetworkAvailable() && prefs.hasCustomHttpTtsConfig())
                }
            }
        }
    }

    /**
     * Runs the configured TTS chain cleanly with instant local fallback on any failure.
     * [onDone] is invoked ONLY after playback genuinely completes (so the 500ms post-TTS
     * listening cooldown never starts early).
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

        if (forceLocal) {
            Log.i(TAG, "TTS engine chosen: Android TTS (forceLocal=true)")
            mainHandler.post { onFallbackLocal(cleaned) }
            return
        }

        val hasMalayalam = containsMalayalam(cleaned)
        val languageCode = if (hasMalayalam) "ml-IN" else "en-IN"
        val chain = buildEngineChain(hasMalayalam)
        Log.i(TAG, "TTS routing mode=${prefs.ttsEngineMode} lang=$languageCode chain=${chain.joinToString(" -> ")}")

        val myGen = requestGeneration.incrementAndGet()
        stopInternalOnly()
        tryEngineAtIndex(
            chain = chain,
            index = 0,
            cleaned = cleaned,
            languageCode = languageCode,
            hasMalayalam = hasMalayalam,
            generation = myGen,
            onFallbackLocal = onFallbackLocal,
            onDone = onDone
        )
    }

    private fun buildEngineChain(hasMalayalam: Boolean): List<String> {
        return when (prefs.ttsEngineMode) {
            SecurePrefsManager.TTS_ENGINE_ANDROID -> listOf(SecurePrefsManager.TTS_ENGINE_ANDROID)
            SecurePrefsManager.TTS_ENGINE_SONNX -> listOf(
                SecurePrefsManager.TTS_ENGINE_SONNX,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> listOf(
                SecurePrefsManager.TTS_ENGINE_SPEECHIFY,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> listOf(
                SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            else -> {
                // AUTO: Speechify -> sonnx -> Custom HTTP -> Android TTS
                if (!hasMalayalam && !prefs.preferNeuralCloudTts) {
                    listOf(SecurePrefsManager.TTS_ENGINE_SONNX, SecurePrefsManager.TTS_ENGINE_ANDROID)
                } else {
                    listOf(
                        SecurePrefsManager.TTS_ENGINE_SPEECHIFY,
                        SecurePrefsManager.TTS_ENGINE_SONNX,
                        SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP,
                        SecurePrefsManager.TTS_ENGINE_ANDROID
                    )
                }
            }
        }
    }

    private fun tryEngineAtIndex(
        chain: List<String>,
        index: Int,
        cleaned: String,
        languageCode: String,
        hasMalayalam: Boolean,
        generation: Int,
        onFallbackLocal: (String) -> Unit,
        onDone: (() -> Unit)?
    ) {
        if (generation != requestGeneration.get()) return
        val engine = chain.getOrNull(index) ?: SecurePrefsManager.TTS_ENGINE_ANDROID
        val next = {
            if (generation == requestGeneration.get()) {
                tryEngineAtIndex(chain, index + 1, cleaned, languageCode, hasMalayalam, generation, onFallbackLocal, onDone)
            }
        }

        when (engine) {
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> {
                val apiKey = prefs.effectiveSpeechifyApiKey().orEmpty()
                if (apiKey.isBlank() || !isNetworkAvailable()) {
                    Log.i(TAG, "Skipping Speechify (hasKey=${apiKey.isNotBlank()}, online=${isNetworkAvailable()})")
                    next()
                    return
                }
                val rawEndpoint = prefs.speechifyEndpoint
                    ?.takeIf { it.isNotBlank() }
                    ?: prefs.cloudTtsEndpoint?.takeIf { it.contains("speechify.ai", ignoreCase = true) }
                    ?: SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT
                val normalizedEndpoint = normalizeSpeechifyEndpoint(rawEndpoint)
                Log.i(TAG, "TTS engine chosen: Speechify endpoint=$normalizedEndpoint lang=$languageCode")
                fetchAndPlayHttpEngine(
                    engineName = "Speechify",
                    endpoint = normalizedEndpoint,
                    apiKey = apiKey,
                    languageCode = languageCode,
                    cleaned = cleaned,
                    voiceId = prefs.speechifyVoiceId,
                    generation = generation,
                    onSuccessDone = onDone,
                    onFailNext = next
                )
            }

            SecurePrefsManager.TTS_ENGINE_SONNX -> {
                if (!sherpaTtsEngine.isReadyForLanguage(hasMalayalam)) {
                    Log.i(TAG, "Skipping sonnx: ${sherpaTtsEngine.statusSummary()}")
                    next()
                    return
                }
                Log.i(TAG, "TTS engine chosen: sonnx (Sherpa-ONNX)")
                val focusGranted = requestTransientAudioFocus()
                Log.i(TAG, "AudioFocus request for sonnx granted=$focusGranted")
                sherpaTtsEngine.speak(
                    text = cleaned,
                    preferMalayalam = hasMalayalam,
                    onUnavailable = { reason ->
                        abandonAudioFocus()
                        Log.w(TAG, "sonnx fell back: $reason")
                        next()
                    },
                    onDone = {
                        abandonAudioFocus()
                        if (generation == requestGeneration.get()) {
                            mainHandler.post { onDone?.invoke() }
                        }
                    }
                )
            }

            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> {
                val endpoint = prefs.cloudTtsEndpoint?.trim().orEmpty()
                val apiKey = prefs.cloudTtsApiKey?.trim().orEmpty()
                if (endpoint.isBlank() || apiKey.isBlank() || !isNetworkAvailable() ||
                    endpoint.contains("speechify.ai", ignoreCase = true)
                ) {
                    Log.i(TAG, "Skipping Custom HTTP TTS (configured=${endpoint.isNotBlank() && apiKey.isNotBlank()}, online=${isNetworkAvailable()})")
                    next()
                    return
                }
                Log.i(TAG, "TTS engine chosen: Custom HTTP endpoint=$endpoint lang=$languageCode")
                fetchAndPlayHttpEngine(
                    engineName = "CustomHTTP",
                    endpoint = endpoint,
                    apiKey = apiKey,
                    languageCode = languageCode,
                    cleaned = cleaned,
                    voiceId = null,
                    generation = generation,
                    onSuccessDone = onDone,
                    onFailNext = next
                )
            }

            else -> {
                Log.i(TAG, "TTS engine chosen: Android TTS fallback (lang=$languageCode)")
                mainHandler.post { onFallbackLocal(cleaned) }
            }
        }
    }

    private fun fetchAndPlayHttpEngine(
        engineName: String,
        endpoint: String,
        apiKey: String,
        languageCode: String,
        cleaned: String,
        voiceId: String?,
        generation: Int,
        onSuccessDone: (() -> Unit)?,
        onFailNext: () -> Unit
    ) {
        activeCloudJob?.cancel()
        activeCloudJob = scope.launch {
            val cachedOrFetched = withContext(Dispatchers.IO) {
                runCatching {
                    pruneCache()
                    val cacheKey = sha256Short("$engineName|$endpoint|$languageCode|${voiceId.orEmpty()}|$cleaned")
                    val cachedMp3 = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.mp3")
                    val cachedWav = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.wav")
                    when {
                        cachedMp3.isFile && cachedMp3.length() > MIN_AUDIO_BYTES -> {
                            Log.i(TAG, "$engineName cache HIT: ${cachedMp3.name} (${cachedMp3.length()} bytes)")
                            cachedMp3.setLastModified(System.currentTimeMillis())
                            cachedMp3
                        }
                        cachedWav.isFile && cachedWav.length() > MIN_AUDIO_BYTES -> {
                            Log.i(TAG, "$engineName cache HIT: ${cachedWav.name} (${cachedWav.length()} bytes)")
                            cachedWav.setLastModified(System.currentTimeMillis())
                            cachedWav
                        }
                        else -> fetchAndCacheAudio(engineName, endpoint, apiKey, languageCode, cleaned, voiceId, cacheKey)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "$engineName synthesis failed: ${err.message}")
                }.getOrNull()
            }

            if (generation != requestGeneration.get()) return@launch

            if (cachedOrFetched == null || !cachedOrFetched.exists()) {
                onFailNext()
                return@launch
            }

            val started = playAudioFile(
                file = cachedOrFetched,
                generation = generation,
                onDone = onSuccessDone,
                onPlaybackError = {
                    if (generation == requestGeneration.get()) {
                        runCatching { cachedOrFetched.delete() }
                        onFailNext()
                    }
                }
            )
            if (!started && generation == requestGeneration.get()) {
                onFailNext()
            }
        }
    }

    /**
     * Unified stop hook for barge-in: cancels any in-flight cloud TTS fetch, immediately stops
     * `sonnx` (`SherpaTtsEngine`), calls `stop()`/`reset()`/`release()` on `MediaPlayer`,
     * and abandons AudioFocus cleanly.
     */
    fun stopSpeaking() {
        requestGeneration.incrementAndGet()
        stopInternalOnly()
    }

    private fun stopInternalOnly() {
        activeCloudJob?.cancel()
        activeCloudJob = null
        sherpaTtsEngine.stopSpeaking()
        releaseMediaPlayerSafely()
        abandonAudioFocus()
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

    private fun requestTransientAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange ->
                Log.i(TAG, "AudioFocus changed: $focusChange")
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    // Release playback cleanly on focus loss without touching STREAM_MUSIC
                    releaseMediaPlayerSafely()
                }
            }, mainHandler)
            .build()
        activeFocusRequest = req
        val res = runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        runCatching {
            val res = am.abandonAudioFocusRequest(req)
            Log.i(TAG, "AudioFocus abandoned result=$res")
        }
    }

    private fun playAudioFile(
        file: File,
        generation: Int,
        onDone: (() -> Unit)?,
        onPlaybackError: () -> Unit
    ): Boolean {
        return try {
            releaseMediaPlayerSafely()
            val focusGranted = requestTransientAudioFocus()
            Log.i(TAG, "AudioFocus request for MediaPlayer granted=$focusGranted file=${file.name}")

            val mp = MediaPlayer().apply {
                setAudioAttributes(speechAudioAttributes)
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    Log.i(TAG, "MediaPlayer playback completed: ${file.name}")
                    releaseMediaPlayerSafely()
                    abandonAudioFocus()
                    if (generation == requestGeneration.get()) {
                        mainHandler.post { onDone?.invoke() }
                    }
                }
                setOnErrorListener { _, what, extra ->
                    Log.w(TAG, "MediaPlayer error what=$what extra=$extra file=${file.name}")
                    releaseMediaPlayerSafely()
                    abandonAudioFocus()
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
            abandonAudioFocus()
            false
        }
    }

    private fun fetchAndCacheAudio(
        engineName: String,
        endpoint: String,
        apiKey: String,
        languageCode: String,
        text: String,
        voiceId: String?,
        cacheKey: String
    ): File {
        val isSpeechify = endpoint.contains("speechify.ai", ignoreCase = true)
        val isGoogleCloudTts = endpoint.contains("texttospeech.googleapis.com", ignoreCase = true)

        val requestUrl = if (isGoogleCloudTts && !endpoint.contains("key=")) {
            val sep = if (endpoint.contains("?")) "&" else "?"
            "$endpoint${sep}key=$apiKey"
        } else {
            endpoint
        }

        val payload: Map<String, Any> = when {
            isSpeechify -> buildMap {
                put("input", text)
                put("audio_format", "mp3")
                put("language", languageCode)
                put("model", if (languageCode == "ml-IN") "simba-multilingual" else "simba-english")
                if (!voiceId.isNullOrBlank()) {
                    put("voice_id", voiceId)
                }
            }
            isGoogleCloudTts -> mapOf(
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
            else -> mapOf(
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
            .addHeader("Accept", "application/json, audio/mpeg, audio/wav, */*")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))

        if (!isGoogleCloudTts) {
            requestBuilder.addHeader("Authorization", "Bearer $apiKey")
            if (!isSpeechify) {
                requestBuilder.addHeader("xi-api-key", apiKey)
            }
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.US)
            if (!response.isSuccessful) {
                val errBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                val safeErr = errBody.replace(apiKey, "[REDACTED]").take(300)
                Log.w(TAG, "$engineName HTTP ${response.code} body=$safeErr")
                throw IOException("$engineName HTTP ${response.code}")
            }

            Log.i(TAG, "$engineName HTTP ${response.code} contentType=$contentType")
            val body = response.body ?: throw IOException("$engineName returned empty body.")
            val bytes: ByteArray
            val ext: String

            if (contentType.contains("application/json")) {
                val rawJson = body.string()
                val root = JsonParser.parseString(rawJson).asJsonObject
                // Speechify /v1/audio/speech returns `audio_data` (base64); Google Cloud TTS returns `audioContent`
                val b64 = root.get("audio_data")?.asString
                    ?: root.get("audioContent")?.asString
                    ?: root.get("audio")?.asString
                    ?: throw IOException("$engineName JSON missing audio_data/audioContent field.")
                val fmt = root.get("audio_format")?.asString?.lowercase(Locale.US).orEmpty()
                bytes = Base64.decode(b64, Base64.DEFAULT)
                ext = if (fmt.contains("wav") || (rawJson.contains("wav", true) && !rawJson.contains("mp3", true))) {
                    "wav"
                } else {
                    "mp3"
                }
            } else {
                bytes = body.bytes()
                ext = if (contentType.contains("wav") || contentType.contains("wave")) "wav" else "mp3"
            }

            if (bytes.size <= MIN_AUDIO_BYTES) {
                throw IOException("$engineName returned unexpectedly small audio (${bytes.size} bytes).")
            }

            val outFile = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.$ext")
            val tmpFile = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.$ext.tmp")
            FileOutputStream(tmpFile).use { it.write(bytes) }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            pruneCache()
            Log.i(TAG, "$engineName cached ${outFile.name} (${bytes.size} bytes)")
            return outFile
        }
    }

    /**
     * Normalizes Speechify endpoints so batch `MediaPlayer` caching always calls
     * `https://api.speechify.ai/v1/audio/speech` instead of `/v1/audio/stream`.
     */
    fun normalizeSpeechifyEndpoint(raw: String): String {
        val trimmed = raw.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT }
        return if (trimmed.contains("/v1/audio/stream", ignoreCase = true)) {
            val normalized = trimmed.replace("/v1/audio/stream", "/v1/audio/speech", ignoreCase = true)
            Log.w(
                TAG,
                "Speechify /v1/audio/stream endpoint normalized to $normalized for cached batch MediaPlayer playback."
            )
            normalized
        } else {
            trimmed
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
        sherpaTtsEngine.release()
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
         * and emojis so cloud neural TTS, sonnx, and Android TTS sound clean and natural.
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
