package com.adhdcompanion.focus.tts

import android.content.Context
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.jarvis.JarvisAgentBus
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class SpeechifyVoice(
    val id: String,
    val displayName: String,
    val locale: String
)

/**
 * Unified TTS router driven by [SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER]:
 *   `sonnx -> Android TTS (scored, non-espeak en-IN / ml-IN) -> Custom HTTP (only if endpoint set) -> Speechify (OFF by default)`
 *
 * Phase 1b guarantees:
 * - Traceable `stopSpeaking(reason, caller)` logs every stop under `KairosTTS`.
 * - Logs `"TTS done engine=... played=Xms expected=Yms"` or `"TTS CUT reason=... played=Xms expected=Yms"`.
 * - Transient audio focus pauses / ducks and resumes (4 s window); only permanent loss stops speech.
 * - Non-Latin / non-Malayalam script safety skips English `sonnx` and routes to Android TTS.
 * - Auto-mode 3 s timeout applies ONLY to first audio of chunk 0 while cold; warm engine uses NO timeout.
 * - Mid-reply failure hands remaining text cleanly to the next engine (Android TTS).
 * - Exposes `fetchSpeechifyVoices(apiKey)` calling `GET /v1/voices`.
 */
class TtsManager(
    context: Context,
    private val prefs: SecurePrefsManager,
    val sherpaTtsEngine: SherpaTtsEngine = SherpaTtsEngine(context),
    private val audioFocusCoordinator: AudioFocusCoordinator = AudioFocusCoordinator(context),
    private val cueManager: CueManager = CueManager(prefs)
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val requestGeneration = AtomicLong(0L)

    @Volatile
    private var activeTurnId: Long = -1L

    @Volatile
    private var activeTimeoutRunnable: Runnable? = null

    @Volatile
    private var activeEngineLabel: String = "none"

    @Volatile
    private var activePlaybackStartMs: Long = 0L

    @Volatile
    private var activeExpectedDurationMs: Long = 0L

    @Volatile
    private var activeMediaStarted: Boolean = false

    @Volatile
    private var activePausedByFocus: Boolean = false

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private var activeCloudJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    fun shouldUseCloudTts(rawText: String, forceLocal: Boolean = false): Boolean {
        if (forceLocal) return false
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isBlank()) return false

        val mode = prefs.ttsEngineMode
        return when (mode) {
            SecurePrefsManager.TTS_ENGINE_ANDROID -> false
            SecurePrefsManager.TTS_ENGINE_SONNX -> sherpaTtsEngine.hasAnyReadyModel()
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> isNetworkAvailable() && prefs.hasCustomHttpTtsConfig()
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> isNetworkAvailable() && prefs.hasSpeechifyConfig()
            else -> {
                if (sherpaTtsEngine.hasAnyReadyModel()) {
                    true
                } else if (prefs.preferNeuralCloudTts && isNetworkAvailable()) {
                    prefs.hasCustomHttpTtsConfig() || prefs.hasSpeechifyConfig()
                } else {
                    false
                }
            }
        }
    }

    /**
     * Fetches the available Speechify voices via `GET /v1/voices`.
     * Returns full redacted API error text on failure so Settings can display it wrapped.
     */
    suspend fun fetchSpeechifyVoices(apiKey: String): Result<List<SpeechifyVoice>> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter a Speechify API key first."))
        }
        if (!isNetworkAvailable()) {
            return@withContext Result.failure(IOException("Device is offline."))
        }
        val request = Request.Builder()
            .url(SPEECHIFY_VOICES_ENDPOINT)
            .addHeader("Authorization", "Bearer $cleanKey")
            .addHeader("Accept", "application/json")
            .get()
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val safeDetail = extractReadableError(rawBody, cleanKey)
                    Log.w(TAG, "Speechify GET /v1/voices HTTP ${response.code}: $safeDetail")
                    throw IOException("Speechify GET /v1/voices HTTP ${response.code}: $safeDetail")
                }
                val parsedRoot = JsonParser.parseString(rawBody)
                val voicesArray = when {
                    parsedRoot.isJsonObject -> parsedRoot.asJsonObject.getAsJsonArray("voices")
                    parsedRoot.isJsonArray -> parsedRoot.asJsonArray
                    else -> null
                } ?: throw IOException("Speechify /v1/voices returned unexpected JSON.")

                val list = mutableListOf<SpeechifyVoice>()
                for (elem in voicesArray) {
                    if (!elem.isJsonObject) continue
                    val obj = elem.asJsonObject
                    val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                    if (id.isBlank()) continue
                    val displayName = obj.get("display_name")?.takeIf { !it.isJsonNull }?.asString?.trim()
                        ?.ifBlank { null }
                        ?: obj.get("name")?.takeIf { !it.isJsonNull }?.asString?.trim()?.ifBlank { null }
                        ?: id
                    val locale = obj.get("locale")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
                    list.add(SpeechifyVoice(id = id, displayName = displayName, locale = locale))
                }
                list.sortedWith(compareBy({ !it.locale.startsWith("en", ignoreCase = true) }, { it.displayName.lowercase(Locale.US) }))
            }
        }
    }

    fun speakCloudOrFallback(
        rawText: String,
        forceLocal: Boolean = false,
        turnId: Long = requestGeneration.get() + 1L,
        onFallbackLocal: (cleanedText: String) -> Unit,
        onFallbackSegment: ((segment: BilingualTextSplitter.ScriptSegment, onSegmentDone: () -> Unit) -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        val cleaned = sanitizeForSpeech(rawText)
        if (cleaned.isBlank()) {
            mainHandler.post { onDone?.invoke() }
            return
        }

        if (forceLocal) {
            Log.i(TAG, "TTS engine chosen: Android TTS (forceLocal=true, turnId=$turnId)")
            mainHandler.post { onFallbackLocal(cleaned) }
            return
        }

        val hasMalayalam = containsMalayalam(cleaned)
        val languageCode = if (hasMalayalam) "ml-IN" else "en-IN"
        val chain = buildEngineChain()
        val isAutoMode = prefs.ttsEngineMode == SecurePrefsManager.TTS_ENGINE_AUTO
        Log.i(TAG, "TTS routing turnId=$turnId mode=${prefs.ttsEngineMode} auto=$isAutoMode lang=$languageCode chain=${chain.joinToString(" -> ")}")

        val myGen = requestGeneration.incrementAndGet()
        activeTurnId = turnId
        stopInternalOnly(reason = "new_turn", caller = "TtsManager.speakCloudOrFallback")
        tryEngineAtIndex(
            chain = chain,
            index = 0,
            isAutoMode = isAutoMode,
            cleaned = cleaned,
            languageCode = languageCode,
            generation = myGen,
            turnId = turnId,
            onFallbackLocal = onFallbackLocal,
            onFallbackSegment = onFallbackSegment,
            onDone = onDone
        )
    }

    fun testEngine(
        engineMode: String,
        onAndroidTest: (sampleText: String, callback: (Boolean, String) -> Unit) -> Unit,
        onResult: (passed: Boolean, detail: String) -> Unit
    ) {
        val sampleText = "Kairos voice test passed."
        val myGen = requestGeneration.incrementAndGet()
        val testTurnId = -myGen
        activeTurnId = testTurnId
        stopInternalOnly(reason = "engine_test", caller = "TtsManager.testEngine")

        when (engineMode) {
            SecurePrefsManager.TTS_ENGINE_SONNX -> {
                val status = sherpaTtsEngine.getStatus()
                if (!sherpaTtsEngine.hasAnyReadyModel()) {
                    audioFocusCoordinator.abandonAll()
                    onResult(false, "FAIL: ${status.summary}")
                    return
                }
                audioFocusCoordinator.requestPlaybackFocus(testTurnId, buildFocusCallbacks(myGen, "sonnx_test"))
                sherpaTtsEngine.speak(
                    text = sampleText,
                    preferMalayalam = false,
                    onUnavailable = { reason ->
                        audioFocusCoordinator.abandonAll()
                        onResult(false, "FAIL: $reason")
                    },
                    onDone = {
                        audioFocusCoordinator.abandonAll()
                        cueManager.markTtsPlaybackEnded()
                        onResult(true, "PASS (${status.enModelName ?: status.mlModelName ?: "sonnx"})")
                    }
                )
            }

            SecurePrefsManager.TTS_ENGINE_ANDROID -> {
                onAndroidTest(sampleText, onResult)
            }

            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> {
                val endpoint = prefs.cloudTtsEndpoint?.trim().orEmpty()
                val apiKey = prefs.cloudTtsApiKey?.trim().orEmpty()
                if (endpoint.isBlank() || apiKey.isBlank() || endpoint.contains("speechify.ai", ignoreCase = true)) {
                    onResult(false, "FAIL: Set Custom HTTP endpoint and API key first.")
                    return
                }
                if (!isNetworkAvailable()) {
                    onResult(false, "FAIL: Device is offline.")
                    return
                }
                fetchAndPlayHttpEngine(
                    engineName = "CustomHTTP",
                    endpoint = endpoint,
                    apiKey = apiKey,
                    languageCode = "en-IN",
                    cleaned = sampleText,
                    voiceId = "default",
                    generation = myGen,
                    turnId = testTurnId,
                    onAudioStarted = null,
                    onSuccessDone = { onResult(true, "PASS (Custom HTTP)") },
                    onFailNext = { err -> onResult(false, "FAIL: $err") }
                )
            }

            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> {
                val apiKey = prefs.speechifyApiKey?.trim().orEmpty()
                val voiceId = prefs.speechifyVoiceId?.trim().orEmpty()
                if (!prefs.speechifyEnabled) {
                    onResult(false, "FAIL: Enable Speechify toggle first.")
                    return
                }
                if (apiKey.isBlank()) {
                    onResult(false, "FAIL: Speechify API key is required.")
                    return
                }
                if (voiceId.isBlank()) {
                    onResult(false, "FAIL: Speechify Voice ID is required (use Load voices or enter an ID).")
                    return
                }
                if (!isNetworkAvailable()) {
                    onResult(false, "FAIL: Device is offline.")
                    return
                }
                val endpoint = normalizeSpeechifyEndpoint(
                    prefs.speechifyEndpoint ?: SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT
                )
                fetchAndPlayHttpEngine(
                    engineName = "Speechify",
                    endpoint = endpoint,
                    apiKey = apiKey,
                    languageCode = "en-IN",
                    cleaned = sampleText,
                    voiceId = voiceId,
                    generation = myGen,
                    turnId = testTurnId,
                    onAudioStarted = null,
                    onSuccessDone = { onResult(true, "PASS (Speechify)") },
                    onFailNext = { err -> onResult(false, "FAIL: $err") }
                )
            }

            else -> onResult(false, "FAIL: Unknown engine $engineMode")
        }
    }

    private fun buildFocusCallbacks(generation: Long, engineTag: String): AudioFocusCoordinator.FocusCallbacks {
        return object : AudioFocusCoordinator.FocusCallbacks {
            override fun onPermanentLoss() {
                if (generation == requestGeneration.get()) {
                    stopSpeaking(reason = "permanent_audio_focus_loss", caller = "TtsManager.$engineTag")
                }
            }

            override fun onPauseTransient() {
                if (generation != requestGeneration.get()) return
                activePausedByFocus = true
                sherpaTtsEngine.pausePlayback()
                mediaPlayer?.let { mp ->
                    runCatching { if (mp.isPlaying) mp.pause() }
                }
            }

            override fun onDuck(ducked: Boolean) {
                if (generation != requestGeneration.get()) return
                sherpaTtsEngine.setDucked(ducked)
                mediaPlayer?.let { mp ->
                    val vol = if (ducked) DUCK_VOLUME else 1.0f
                    runCatching { mp.setVolume(vol, vol) }
                }
            }

            override fun onResumeFromTransient() {
                if (generation != requestGeneration.get()) return
                activePausedByFocus = false
                sherpaTtsEngine.resumePlayback()
                mediaPlayer?.let { mp ->
                    runCatching { if (!mp.isPlaying) mp.start() }
                }
            }
        }
    }

    private fun buildEngineChain(): List<String> {
        return when (prefs.ttsEngineMode) {
            SecurePrefsManager.TTS_ENGINE_ANDROID -> listOf(SecurePrefsManager.TTS_ENGINE_ANDROID)
            SecurePrefsManager.TTS_ENGINE_SONNX -> listOf(
                SecurePrefsManager.TTS_ENGINE_SONNX,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> listOf(
                SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> listOf(
                SecurePrefsManager.TTS_ENGINE_SPEECHIFY,
                SecurePrefsManager.TTS_ENGINE_ANDROID
            )
            else -> {
                val baseOrder = SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER
                if (prefs.preferNeuralCloudTts) {
                    baseOrder.filter { it != SecurePrefsManager.TTS_ENGINE_ANDROID } +
                        SecurePrefsManager.TTS_ENGINE_ANDROID
                } else {
                    baseOrder
                }
            }
        }
    }

    private fun cancelActiveTimeout() {
        val r = activeTimeoutRunnable ?: return
        activeTimeoutRunnable = null
        mainHandler.removeCallbacks(r)
    }

    private fun armAutoTimeout(
        engineName: String,
        generation: Long,
        settled: AtomicBoolean,
        onTimeout: (String) -> Unit
    ) {
        cancelActiveTimeout()
        val runnable = Runnable {
            if (generation != requestGeneration.get()) return@Runnable
            if (!settled.compareAndSet(false, true)) return@Runnable
            Log.w(TAG, "$engineName timed out before first audio after ${AUTO_ENGINE_TIMEOUT_MS}ms — falling through immediately")
            sherpaTtsEngine.stopSpeaking(reason = "cold_first_audio_timeout", caller = "TtsManager.armAutoTimeout")
            activeCloudJob?.cancel()
            activeCloudJob = null
            releaseMediaPlayerSafely()
            audioFocusCoordinator.abandonAll()
            onTimeout("$engineName timeout (${AUTO_ENGINE_TIMEOUT_MS}ms)")
        }
        activeTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, AUTO_ENGINE_TIMEOUT_MS)
    }

    private fun tryEngineAtIndex(
        chain: List<String>,
        index: Int,
        isAutoMode: Boolean,
        cleaned: String,
        languageCode: String,
        generation: Long,
        turnId: Long,
        onFallbackLocal: (String) -> Unit,
        onFallbackSegment: ((BilingualTextSplitter.ScriptSegment, () -> Unit) -> Unit)?,
        onDone: (() -> Unit)?
    ) {
        if (generation != requestGeneration.get()) return
        cancelActiveTimeout()

        val engine = chain.getOrNull(index)
        if (engine == null) {
            Log.w(TAG, "All TTS engines exhausted for turnId=$turnId — invoking onFallbackLocal Android TTS last-resort")
            audioFocusCoordinator.abandonAll()
            mainHandler.post { onFallbackLocal(cleaned) }
            return
        }

        val settled = AtomicBoolean(false)
        val next: (String) -> Unit = { reason ->
            if (generation == requestGeneration.get()) {
                cancelActiveTimeout()
                Log.w(TAG, "TTS engine '$engine' failed/skipped ($reason) -> next engine index=${index + 1}")
                tryEngineAtIndex(
                    chain = chain,
                    index = index + 1,
                    isAutoMode = isAutoMode,
                    cleaned = cleaned,
                    languageCode = languageCode,
                    generation = generation,
                    turnId = turnId,
                    onFallbackLocal = onFallbackLocal,
                    onFallbackSegment = onFallbackSegment,
                    onDone = onDone
                )
            }
        }

        when (engine) {
            SecurePrefsManager.TTS_ENGINE_SONNX -> {
                // Script safety: never send non-Latin / non-Malayalam scripts to English sonnx voice
                if (!BilingualTextSplitter.isLatinOrMalayalamScriptOnly(cleaned)) {
                    Log.w(TAG, "Skipping sonnx: reply contains non-Latin/non-Malayalam script; falling back to Android TTS")
                    next("unsupported script for sonnx")
                    return
                }
                val segments = BilingualTextSplitter.splitSentenceChunks(cleaned, maxWords = 12)
                if (!sherpaTtsEngine.hasAnyReadyModel() || segments.isEmpty()) {
                    Log.i(TAG, "Skipping sonnx: ${sherpaTtsEngine.statusSummary()}")
                    next("sonnx unavailable")
                    return
                }
                val isWarm = sherpaTtsEngine.isAnyWarm()
                if (isAutoMode && !isWarm) {
                    Log.i(TAG, "sonnx cold — warming in background and using next engine immediately")
                    sherpaTtsEngine.warmUpAsync()
                    next("sonnx warming (cold)")
                    return
                }
                activeEngineLabel = "sonnx"
                Log.i(TAG, "TTS engine chosen: sonnx streaming (${segments.size} chunks, warm=$isWarm)")
                audioFocusCoordinator.requestPlaybackFocus(turnId, buildFocusCallbacks(generation, "sonnx"))
                // 3 s timeout applies ONLY to first audio of first chunk while cold; warm engine uses NO timeout.
                if (isAutoMode && !isWarm) {
                    armAutoTimeout("sonnx", generation, settled) { reason -> next(reason) }
                }
                val segFallback: (BilingualTextSplitter.ScriptSegment, () -> Unit) -> Unit =
                    onFallbackSegment ?: { _, done -> done() }

                sherpaTtsEngine.speakSegments(
                    segments = segments,
                    onAndroidFallbackSegment = segFallback,
                    onAudioStarted = {
                        if (settled.compareAndSet(false, true)) {
                            cancelActiveTimeout()
                            JarvisAgentBus.updateState { it.copy(lastTtsEngine = "sonnx") }
                        }
                    },
                    onMidReplyFallback = { remainingText ->
                        cancelActiveTimeout()
                        audioFocusCoordinator.abandonAll()
                        if (generation == requestGeneration.get()) {
                            Log.w(TAG, "Mid-reply handoff from sonnx -> Android TTS (${remainingText.length} chars left)")
                            JarvisAgentBus.updateState { it.copy(lastTtsEngine = "android") }
                            mainHandler.post { onFallbackLocal(remainingText) }
                        }
                    },
                    onFailedBeforeAudio = { reason ->
                        cancelActiveTimeout()
                        audioFocusCoordinator.abandonAll()
                        if (settled.compareAndSet(false, true)) {
                            next(reason)
                        }
                    },
                    onDone = {
                        cancelActiveTimeout()
                        audioFocusCoordinator.abandonAll()
                        if (generation == requestGeneration.get()) {
                            settled.set(true)
                            cueManager.markTtsPlaybackEnded()
                            mainHandler.post { onDone?.invoke() }
                        }
                    }
                )
            }

            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> {
                val endpoint = prefs.cloudTtsEndpoint?.trim().orEmpty()
                val apiKey = prefs.cloudTtsApiKey?.trim().orEmpty()
                if (!prefs.hasCustomHttpTtsConfig() || !isNetworkAvailable()) {
                    Log.i(TAG, "Skipping Custom HTTP TTS (configured=${prefs.hasCustomHttpTtsConfig()}, online=${isNetworkAvailable()})")
                    next("custom http unavailable")
                    return
                }
                activeEngineLabel = "custom_http"
                Log.i(TAG, "TTS engine chosen: Custom HTTP lang=$languageCode")
                if (isAutoMode) {
                    armAutoTimeout("CustomHTTP", generation, settled) { reason -> next(reason) }
                }
                fetchAndPlayHttpEngine(
                    engineName = "CustomHTTP",
                    endpoint = endpoint,
                    apiKey = apiKey,
                    languageCode = languageCode,
                    cleaned = cleaned,
                    voiceId = "default",
                    generation = generation,
                    turnId = turnId,
                    onAudioStarted = {
                        if (settled.compareAndSet(false, true)) {
                            cancelActiveTimeout()
                            JarvisAgentBus.updateState { it.copy(lastTtsEngine = "custom_http") }
                        }
                    },
                    onSuccessDone = {
                        cancelActiveTimeout()
                        settled.set(true)
                        onDone?.invoke()
                    },
                    onFailNext = { err ->
                        cancelActiveTimeout()
                        if (settled.compareAndSet(false, true)) {
                            next(err)
                        }
                    }
                )
            }

            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> {
                val apiKey = prefs.effectiveSpeechifyApiKey().orEmpty()
                val voiceId = prefs.speechifyVoiceId?.trim().orEmpty()
                if (!prefs.hasSpeechifyConfig() || apiKey.isBlank() || voiceId.isBlank() || !isNetworkAvailable()) {
                    Log.i(TAG, "Skipping Speechify (enabled=${prefs.speechifyEnabled}, hasKey=${apiKey.isNotBlank()}, hasVoiceId=${voiceId.isNotBlank()}, online=${isNetworkAvailable()})")
                    next("speechify unavailable")
                    return
                }
                val rawEndpoint = prefs.speechifyEndpoint ?: SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT
                val normalizedEndpoint = normalizeSpeechifyEndpoint(rawEndpoint)
                activeEngineLabel = "speechify"
                Log.i(TAG, "TTS engine chosen: Speechify endpoint=$normalizedEndpoint lang=$languageCode")
                if (isAutoMode) {
                    armAutoTimeout("Speechify", generation, settled) { reason -> next(reason) }
                }
                fetchAndPlayHttpEngine(
                    engineName = "Speechify",
                    endpoint = normalizedEndpoint,
                    apiKey = apiKey,
                    languageCode = languageCode,
                    cleaned = cleaned,
                    voiceId = voiceId,
                    generation = generation,
                    turnId = turnId,
                    onAudioStarted = {
                        if (settled.compareAndSet(false, true)) {
                            cancelActiveTimeout()
                            JarvisAgentBus.updateState { it.copy(lastTtsEngine = "speechify") }
                        }
                    },
                    onSuccessDone = {
                        cancelActiveTimeout()
                        settled.set(true)
                        onDone?.invoke()
                    },
                    onFailNext = { err ->
                        cancelActiveTimeout()
                        if (settled.compareAndSet(false, true)) {
                            next(err)
                        }
                    }
                )
            }

            else -> {
                activeEngineLabel = "android"
                Log.i(TAG, "TTS engine chosen: Android TTS (lang=$languageCode, turnId=$turnId)")
                JarvisAgentBus.updateState { it.copy(lastTtsEngine = "android") }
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
        generation: Long,
        turnId: Long,
        onAudioStarted: (() -> Unit)?,
        onSuccessDone: (() -> Unit)?,
        onFailNext: (String) -> Unit
    ) {
        activeCloudJob?.cancel()
        activeCloudJob = scope.launch {
            var lastError = "synthesis failed"
            val cachedOrFetched = withContext(Dispatchers.IO) {
                runCatching {
                    pruneCache()
                    val voiceKey = voiceId.orEmpty().ifBlank { "default" }
                    val cacheKey = sha256Short("$engineName|$voiceKey|$languageCode|$cleaned")
                    val cachedMp3 = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.mp3")
                    val cachedWav = File(appContext.cacheDir, "$CACHE_PREFIX$cacheKey.wav")
                    when {
                        cachedMp3.isFile && cachedMp3.length() > MIN_AUDIO_BYTES -> {
                            Log.i(TAG, "$engineName cache HIT: ${cachedMp3.name}")
                            cachedMp3.setLastModified(System.currentTimeMillis())
                            cachedMp3
                        }
                        cachedWav.isFile && cachedWav.length() > MIN_AUDIO_BYTES -> {
                            Log.i(TAG, "$engineName cache HIT: ${cachedWav.name}")
                            cachedWav.setLastModified(System.currentTimeMillis())
                            cachedWav
                        }
                        else -> fetchAndCacheAudio(engineName, endpoint, apiKey, languageCode, cleaned, voiceId, cacheKey)
                    }
                }.onFailure { err ->
                    lastError = (err.message ?: err.javaClass.simpleName).take(1000)
                    Log.w(TAG, "$engineName synthesis failed: $lastError")
                }.getOrNull()
            }

            if (generation != requestGeneration.get()) return@launch

            if (cachedOrFetched == null || !cachedOrFetched.exists()) {
                audioFocusCoordinator.abandonAll()
                onFailNext(lastError)
                return@launch
            }

            val started = playAudioFile(
                engineName = engineName,
                file = cachedOrFetched,
                generation = generation,
                turnId = turnId,
                onStarted = onAudioStarted,
                onDone = onSuccessDone,
                onPlaybackError = { errMsg ->
                    if (generation == requestGeneration.get()) {
                        runCatching { cachedOrFetched.delete() }
                        onFailNext(errMsg)
                    }
                }
            )
            if (!started && generation == requestGeneration.get()) {
                audioFocusCoordinator.abandonAll()
                onFailNext("MediaPlayer start failed")
            }
        }
    }

    fun stopSpeaking(reason: String = "unspecified", caller: String = "unknown") {
        Log.d(TAG, "TtsManager.stopSpeaking reason=$reason caller=$caller")
        requestGeneration.incrementAndGet()
        stopInternalOnly(reason = reason, caller = caller)
    }

    private fun stopInternalOnly(reason: String, caller: String) {
        if (activeMediaStarted) {
            val played = (System.currentTimeMillis() - activePlaybackStartMs).coerceAtLeast(0L)
            Log.w(TAG, "TTS CUT reason=$reason caller=$caller engine=$activeEngineLabel played=${played}ms expected=${activeExpectedDurationMs}ms")
        }
        activeMediaStarted = false
        activePausedByFocus = false
        cancelActiveTimeout()
        activeCloudJob?.cancel()
        activeCloudJob = null
        sherpaTtsEngine.stopSpeaking(reason = reason, caller = caller)
        releaseMediaPlayerSafely()
        audioFocusCoordinator.abandonAll()
    }

    private fun releaseMediaPlayerSafely() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.reset() }
        runCatching { mp.release() }
    }

    private fun playAudioFile(
        engineName: String,
        file: File,
        generation: Long,
        turnId: Long,
        onStarted: (() -> Unit)?,
        onDone: (() -> Unit)?,
        onPlaybackError: (String) -> Unit
    ): Boolean {
        return try {
            releaseMediaPlayerSafely()
            val focusGranted = audioFocusCoordinator.requestPlaybackFocus(turnId, buildFocusCallbacks(generation, engineName))
            Log.i(TAG, "AudioFocus request for MediaPlayer ($engineName) turnId=$turnId granted=$focusGranted")

            val mp = MediaPlayer().apply {
                setAudioAttributes(audioFocusCoordinator.speechAudioAttributes)
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    val playedMs = if (activePlaybackStartMs > 0L) (System.currentTimeMillis() - activePlaybackStartMs).coerceAtLeast(0L) else 0L
                    val expectedMs = activeExpectedDurationMs
                    activeMediaStarted = false
                    activePausedByFocus = false
                    Log.i(TAG, "TTS done engine=$engineName played=${playedMs}ms expected=${expectedMs}ms")
                    releaseMediaPlayerSafely()
                    audioFocusCoordinator.abandonAll()
                    if (generation == requestGeneration.get()) {
                        cueManager.markTtsPlaybackEnded()
                        mainHandler.post { onDone?.invoke() }
                    }
                }
                setOnErrorListener { _, what, extra ->
                    activeMediaStarted = false
                    activePausedByFocus = false
                    releaseMediaPlayerSafely()
                    audioFocusCoordinator.abandonAll()
                    if (generation == requestGeneration.get()) {
                        mainHandler.post { onPlaybackError("MediaPlayer error $what/$extra") }
                    }
                    true
                }
                prepare()
                activeExpectedDurationMs = runCatching { duration.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                activePlaybackStartMs = System.currentTimeMillis()
                activeMediaStarted = true
                activeEngineLabel = engineName
                start()
            }
            mediaPlayer = mp
            onStarted?.invoke()
            true
        } catch (t: Throwable) {
            activeMediaStarted = false
            Log.w(TAG, "MediaPlayer prepare/start failed: ${t.message}")
            releaseMediaPlayerSafely()
            audioFocusCoordinator.abandonAll()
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
            isSpeechify -> {
                val cleanVoiceId = voiceId?.trim().orEmpty()
                if (cleanVoiceId.isBlank() || cleanVoiceId == "default") {
                    throw IOException("Speechify Voice ID is required before synthesis.")
                }
                val modelName = prefs.speechifyModel.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_MODEL }
                mapOf(
                    "input" to text,
                    "voice_id" to cleanVoiceId,
                    "audio_format" to "mp3",
                    "language" to languageCode,
                    "model" to modelName
                )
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
                val safeDetail = extractReadableError(errBody, apiKey)
                Log.w(TAG, "$engineName HTTP ${response.code}: $safeDetail")
                throw IOException("$engineName HTTP ${response.code}: $safeDetail")
            }

            val body = response.body ?: throw IOException("$engineName returned empty body.")
            val bytes: ByteArray
            val ext: String

            if (contentType.contains("application/json")) {
                val rawJson = body.string()
                val root = JsonParser.parseString(rawJson).asJsonObject
                val b64 = root.get("audio_data")?.asString
                    ?: root.get("audioContent")?.asString
                    ?: root.get("audio")?.asString
                    ?: throw IOException("$engineName JSON missing audio_data/audioContent.")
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
            return outFile
        }
    }

    private fun extractReadableError(rawBody: String, apiKey: String): String {
        val redacted = rawBody.replace(apiKey, "[REDACTED]").trim()
        if (redacted.isEmpty()) return "Empty error response"
        val parsed = runCatching {
            val obj = JsonParser.parseString(redacted).asJsonObject
            obj.get("message")?.takeIf { !it.isJsonNull }?.asString
                ?: obj.get("detail")?.takeIf { !it.isJsonNull }?.asString
                ?: obj.get("error")?.let { elem ->
                    if (elem.isJsonObject) {
                        elem.asJsonObject.get("message")?.takeIf { !it.isJsonNull }?.asString
                    } else if (!elem.isJsonNull) {
                        elem.asString
                    } else null
                }
        }.getOrNull()
        return (parsed?.takeIf { it.isNotBlank() } ?: redacted)
            .replace('\n', ' ')
            .take(1000)
    }

    fun normalizeSpeechifyEndpoint(raw: String): String {
        val trimmed = raw.trim().ifBlank { SecurePrefsManager.DEFAULT_SPEECHIFY_ENDPOINT }
        return if (trimmed.contains("/v1/audio/stream", ignoreCase = true)) {
            val normalized = trimmed.replace("/v1/audio/stream", "/v1/audio/speech", ignoreCase = true)
            Log.w(TAG, "Speechify /v1/audio/stream normalized to $normalized.")
            normalized
        } else {
            trimmed
        }
    }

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
        stopSpeaking(reason = "manager_release", caller = "TtsManager.release")
        sherpaTtsEngine.release()
        scope.cancel()
    }

    companion object {
        private const val TAG = "KairosTTS"
        private const val CACHE_PREFIX = "tts_"
        private const val MAX_CACHE_FILES = 20
        private const val MAX_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        private const val MIN_AUDIO_BYTES = 128
        private const val AUTO_ENGINE_TIMEOUT_MS = 3_000L
        private const val DUCK_VOLUME = 0.25f
        const val SPEECHIFY_VOICES_ENDPOINT = "https://api.speechify.ai/v1/voices"

        private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```")
        private val INLINE_JSON_REGEX = Regex("\\{\\s*\"[a-zA-Z0-9_]+\"\\s*:[\\s\\S]*?\\}")
        private val DEBUG_TAG_REGEX = Regex("<[^>]+>|\\[[a-z_]{3,28}]")
        private val URL_REGEX = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
        private val MARKDOWN_LINK_REGEX = Regex("\\[([^]]+)]\\([^)]+\\)")
        private val MARKDOWN_CHARS_REGEX = Regex("[*_`~#>|\\[\\]{}]")
        private val EMOJI_AND_SYMBOL_REGEX = Regex("[\\p{So}\\p{Sk}\\uFE0F\\u200D]")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        fun containsMalayalam(text: String): Boolean = BilingualTextSplitter.containsMalayalam(text)

        fun engineShortLabel(mode: String): String = when (mode) {
            SecurePrefsManager.TTS_ENGINE_AUTO -> "Auto"
            SecurePrefsManager.TTS_ENGINE_SONNX -> "sonnx"
            SecurePrefsManager.TTS_ENGINE_ANDROID -> "Android TTS"
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> "Custom HTTP"
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> "Speechify"
            else -> mode
        }

        fun engineDisplayLabel(mode: String): String = when (mode) {
            SecurePrefsManager.TTS_ENGINE_AUTO -> "Auto"
            SecurePrefsManager.TTS_ENGINE_SONNX -> "sonnx (Sherpa-ONNX offline)"
            SecurePrefsManager.TTS_ENGINE_ANDROID -> "Android TTS (en-IN / ml-IN)"
            SecurePrefsManager.TTS_ENGINE_CUSTOM_HTTP -> "Custom HTTP (optional)"
            SecurePrefsManager.TTS_ENGINE_SPEECHIFY -> "Speechify (optional, off by default)"
            else -> mode
        }

        fun autoOrderDisplayLabel(): String =
            SecurePrefsManager.DEFAULT_TTS_AUTO_ORDER.joinToString(" -> ") { engineShortLabel(it) }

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
