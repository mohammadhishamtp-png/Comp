package com.adhdcompanion.focus.data.remote

import android.util.Base64
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.data.ai.RateLimitManager
import com.adhdcompanion.focus.data.ai.RateLimitedProvider
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.model.BlockCategory
import com.adhdcompanion.focus.model.DayBlock
import com.adhdcompanion.focus.model.DoubtSolution
import com.adhdcompanion.focus.model.EnergyLevel
import com.adhdcompanion.focus.model.MicroStep
import com.adhdcompanion.focus.model.PlannerInput
import com.adhdcompanion.focus.model.UnblockerResponse
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * The AI Planner, Doubt Solver & Supporter. Every prompt sent from here carries
 * the same baked-in tone rules: warm, calm, peer-like, zero guilt-tripping,
 * never an overwhelming list, always one concrete low-friction physical action first.
 */
class GeminiRepository(
    private val prefs: SecurePrefsManager,
    private val rateLimitManager: RateLimitManager = RateLimitManager()
) {

    private val gson = Gson()

    private val api: GeminiApiService by lazy {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(logging)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        Retrofit.Builder()
            .baseUrl(GeminiApiService.BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(GeminiApiService::class.java)
    }

    private val standardCandidates = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash",
        "gemini-3-flash-preview",
        "gemini-3.5-flash"
    )
    private val liteCandidates = listOf(
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.0-flash"
    )
    private val ttsModel = "gemini-2.5-flash-preview-tts"

    private fun initialModelCandidates(): List<String> {
        val base = if (prefs.useFlashLiteFallbackModel) liteCandidates else standardCandidates
        val cached = prefs.resolvedTextModel
        return if (!cached.isNullOrBlank()) {
            (listOf(cached) + base).distinct()
        } else {
            base
        }
    }

    companion object {
        const val SYSTEM_PERSONA = """
You are a warm, calm, peer-like executive-dysfunction companion for someone
with ADHD who is trying to transition out of coding hyperfocus into studying.
Rules you always follow, no exceptions:
- Never lecture, never guilt-trip, never say things like "you should have" or "just focus".
- Do not dump unsolicited clutter when someone asks for a single calming next step — unless they explicitly list multiple schedules/blocks in the Planner, in which case honor EVERY item they listed.
- Always give exactly one concrete, tiny, physical first action before anything else.
- Keep language short, plain, conversational — like a supportive friend texting, not a coach.
- Assume the person is smart and capable; they are stuck, not broken.
- Keep every response strictly in the JSON schema you are given. No prose or markdown fences outside the JSON.
"""
    }

    // ---------------------------------------------------------------
    // Day planning
    // ---------------------------------------------------------------

    private data class PlannerBlockDto(
        val title: String,
        val why: String,
        @SerializedName("micro_step") val microStep: String,
        @SerializedName("start_minute_of_day") val startMinuteOfDay: Int,
        @SerializedName("duration_minutes") val durationMinutes: Int,
        val category: String,
        @SerializedName("is_decompression_buffer") val isDecompressionBuffer: Boolean = false
    )

    private data class PlannerDto(val blocks: List<PlannerBlockDto>)

    suspend fun generateDayPlan(input: PlannerInput): Result<List<DayBlock>> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = requireApiKey()
            val prompt = """
Build a realistic, low-friction day schedule for someone with ADHD transitioning
from coding hyperfocus into studying.

Available hours today: ${input.availableHours}
Current energy level: ${input.energyLevel}
Goals / required blocks (meds, meditation, study topics, etc.): ${input.goalsAndBlocks}

Rules:
- Include EVERY schedule, time slot, class, study topic, meal, medication, and break the user requested (whether 5, 10, 15, or 25+ blocks) — NEVER cap, drop, or merge distinct blocks into fewer than 5 items.
- Include short decompression buffers between intense study blocks (5-15 min), marked is_decompression_buffer=true, without omitting any user-requested blocks.
- Keep "why" and "micro_step" crisp (1 short sentence each) so even large 15-25 block schedules fit cleanly in JSON.
- category must be one of: STUDY, CODING, MEDS, MEDITATION, MEAL, MOVEMENT, BUFFER, OTHER.
- start_minute_of_day is minutes since midnight (e.g. 9:30am = 570), ordered chronologically.

Respond ONLY with JSON matching this schema:
{"blocks": [{"title": string, "why": string, "micro_step": string, "start_minute_of_day": int, "duration_minutes": int, "category": string, "is_decompression_buffer": bool}]}
"""
            val dto = callJson<PlannerDto>(prompt, apiKey, maxOutputTokens = 8192)
            dto.blocks.map {
                DayBlock(
                    title = it.title,
                    why = it.why,
                    microStep = it.microStep,
                    startMinuteOfDay = it.startMinuteOfDay.coerceIn(0, 23 * 60 + 59),
                    durationMinutes = it.durationMinutes.coerceIn(5, 720),
                    category = runCatching { BlockCategory.valueOf(it.category.uppercase()) }
                        .getOrDefault(BlockCategory.OTHER),
                    isDecompressionBuffer = it.isDecompressionBuffer
                )
            }
        }
    }

    // ---------------------------------------------------------------
    // Stuck / Unblocker
    // ---------------------------------------------------------------

    private data class UnblockerDto(
        @SerializedName("calm_message") val calmMessage: String,
        @SerializedName("why_reminder") val whyReminder: String,
        @SerializedName("micro_steps") val microSteps: List<String>
    )

    suspend fun generateUnblockerResponse(
        whatTheyAreAvoiding: String,
        currentBlockWhy: String?
    ): Result<UnblockerResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = requireApiKey()
            val prompt = """
The user is stuck/frozen and avoiding their current task. Here is what they typed
or said about what they're avoiding or why they're stuck:

"$whatTheyAreAvoiding"

${if (currentBlockWhy != null) "Their current block's why is: \"$currentBlockWhy\"" else ""}

Respond with:
1. A short calm_message (1-3 sentences) that is non-judgmental and guilt-free.
2. A one-line why_reminder connecting back to their goal.
3. 3-5 ultra-small, purely physical micro_steps they can check off one at a time
   (e.g. "sit down at the desk", "open the notes app", "write one sentence").
   The first micro_step must be the smallest possible physical action.

Respond ONLY with JSON matching this schema:
{"calm_message": string, "why_reminder": string, "micro_steps": [string]}
"""
            val dto = callJson<UnblockerDto>(prompt, apiKey)
            UnblockerResponse(
                calmMessage = dto.calmMessage,
                whyReminder = dto.whyReminder,
                microSteps = dto.microSteps.mapIndexed { i, text -> MicroStep(id = i, text = text) }
            )
        }
    }

    // ---------------------------------------------------------------
    // Doubt Solver
    // ---------------------------------------------------------------

    private data class DoubtDto(
        @SerializedName("core_intuition") val coreIntuition: String,
        @SerializedName("step_by_step") val stepByStep: List<String>,
        @SerializedName("two_minute_micro_step") val twoMinuteMicroStep: String
    )

    suspend fun solveDoubt(
        doubt: String,
        subject: String? = null,
        energyLevel: EnergyLevel? = null
    ): Result<DoubtSolution> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = requireApiKey()
            val subjectLine = subject?.takeIf { it.isNotBlank() }?.let { "Subject/Topic: $it\n" } ?: ""
            val energyLine = energyLevel?.let { "Current user energy: $it\n" } ?: ""
            val prompt = """
The user has a study or concept doubt and wants a clear, low-friction breakdown
that won't overwhelm their working memory.

$subjectLine$energyLine
Doubt / Question:
"$doubt"

Rules:
- core_intuition: Explain the underlying intuition or concept in 2-4 plain-language sentences. Use a concrete mental picture or everyday analogy when helpful.
- step_by_step: Break the solution or reasoning into 3-6 crisp, sequential steps. One clear idea per step, no walls of text.
- two_minute_micro_step: Give one tiny, concrete 2-minute practice action they can do right now to lock it in (e.g. "Write down the formula once from memory and plug in x = 2").

Respond ONLY with JSON matching this schema:
{"core_intuition": string, "step_by_step": [string], "two_minute_micro_step": string}
"""
            val dto = callJson<DoubtDto>(prompt, apiKey)
            DoubtSolution(
                coreIntuition = dto.coreIntuition.trim(),
                stepByStep = dto.stepByStep.map { it.trim() }.filter { it.isNotBlank() },
                twoMinuteMicroStep = dto.twoMinuteMicroStep.trim()
            )
        }
    }

    // ---------------------------------------------------------------
    // Spoken briefing script (text only; SpeechManager handles audio)
    // ---------------------------------------------------------------

    suspend fun generateBriefingScript(
        currentBlock: DayBlock?,
        nextBlock: DayBlock?
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = requireApiKey()
            val prompt = """
Write a short, warm, natural-sounding spoken briefing (like a caring friend
talking out loud, NOT a robotic announcement) covering:
- What the current block is (${currentBlock?.title ?: "nothing scheduled right now"})
- Why it matters right now (${currentBlock?.why ?: ""})
- The tiny first step to start (${currentBlock?.microStep ?: ""})
- A brief, light mention of what's coming next (${nextBlock?.title ?: "nothing scheduled yet"})

Keep it under 60 words, conversational, no bullet points, no headers — just
something pleasant to listen to out loud. Do not overwhelm with extra detail.

Respond ONLY with JSON matching this schema:
{"script": string}
"""
            val dto = callJson<BriefingDto>(prompt, apiKey)
            dto.script
        }
    }

    private data class BriefingDto(val script: String)

    // ---------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------

    private suspend inline fun <reified T> callJson(
        prompt: String,
        apiKey: String,
        maxOutputTokens: Int = 2048
    ): T {
        val request = GeminiRequest(
            contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(text = prompt)))),
            systemInstruction = GeminiContent(parts = listOf(GeminiPart(text = SYSTEM_PERSONA))),
            generationConfig = GeminiGenerationConfig(
                temperature = 0.7,
                maxOutputTokens = maxOutputTokens,
                responseMimeType = "application/json"
            )
        )

        val tried = LinkedHashSet<String>()
        var lastError: Throwable? = null

        for (candidate in initialModelCandidates()) {
            tried.add(candidate)
            try {
                val response = generateWithRetry(candidate, apiKey, request)
                prefs.resolvedTextModel = candidate
                return parseJsonResponse(response)
            } catch (e: HttpException) {
                lastError = formatHttpException(e, candidate)
                if (e.code() == 401 || e.code() == 403) {
                    throw lastError
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        // If hardcoded candidates returned 404 (e.g. model retired or key scoped to newer Gemini models),
        // dynamically discover valid generateContent models from GET /v1beta/models.
        val discovered = discoverAvailableFlashModels(apiKey).filterNot { it in tried }
        for (modelId in discovered.take(10)) {
            tried.add(modelId)
            try {
                val response = generateWithRetry(modelId, apiKey, request)
                prefs.resolvedTextModel = modelId
                return parseJsonResponse(response)
            } catch (e: HttpException) {
                lastError = formatHttpException(e, modelId)
                if (e.code() == 401 || e.code() == 403) {
                    throw lastError
                }
            } catch (e: Exception) {
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("Could not reach any Gemini model.")
    }

    private inline fun <reified T> parseJsonResponse(response: GeminiResponse): T {
        val rawText = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
            ?: throw IllegalStateException("Gemini returned no content")
        val cleanedJson = stripMarkdownFences(rawText)
        return gson.fromJson(cleanedJson, T::class.java)
            ?: throw IllegalStateException("Could not parse Gemini JSON response")
    }

    private suspend fun discoverAvailableFlashModels(apiKey: String): List<String> {
        val preferLite = prefs.useFlashLiteFallbackModel
        val models = runCatching { api.listModels(apiKey).models.orEmpty() }
            .getOrElse { return emptyList() }

        return models
            .filter { info ->
                info.supportedGenerationMethods?.contains("generateContent") == true
            }
            .mapNotNull { it.name?.removePrefix("models/")?.trim() }
            .filter { id ->
                val lower = id.lowercase()
                lower.startsWith("gemini") &&
                    !lower.contains("tts") &&
                    !lower.contains("image") &&
                    !lower.contains("audio") &&
                    !lower.contains("embedding") &&
                    !lower.contains("robotics") &&
                    !lower.contains("computer-use") &&
                    !lower.contains("aqa")
            }
            .sortedByDescending { id ->
                val lower = id.lowercase()
                var score = 0
                if (lower.contains("flash")) score += 50
                if (preferLite && lower.contains("lite")) score += 25
                if (!preferLite && !lower.contains("lite")) score += 15
                if (lower.contains("latest")) score += 10
                if (lower.contains("-exp") || lower.contains("experimental")) score -= 20
                if (lower.contains("pro")) score += 5
                score
            }
    }

    private fun formatHttpException(e: HttpException, model: String): IllegalStateException {
        val rawBody = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
        val parsedMessage = rawBody?.let {
            runCatching { gson.fromJson(it, GeminiErrorEnvelope::class.java)?.error?.message }.getOrNull()
        }
        val detail = parsedMessage ?: "HTTP ${e.code()}"
        return IllegalStateException("Gemini error ($model): $detail", e)
    }

    /**
     * Strips markdown code fences (```json ... ``` or ``` ... ```) and trims
     * stray prose outside the outermost JSON object if present.
     */
    internal fun stripMarkdownFences(raw: String): String {
        var text = raw.trim()
        val fenceRegex = Regex("^```(?:json)?\\s*([\\s\\S]*?)\\s*```$", RegexOption.IGNORE_CASE)
        val match = fenceRegex.find(text)
        if (match != null) {
            text = match.groupValues[1].trim()
        } else {
            text = text
                .removePrefix("```json")
                .removePrefix("```JSON")
                .removePrefix("```")
                .removeSuffix("```")
                .trim()
        }
        val firstBrace = text.indexOf('{')
        val lastBrace = text.lastIndexOf('}')
        if (firstBrace != -1 && lastBrace > firstBrace) {
            text = text.substring(firstBrace, lastBrace + 1)
        }
        return text
    }

    /**
     * Retries temporary Gemini failures (503 overloaded, 429 rate limit, 500)
     * a few times with a short backoff before giving up.
     */
    private suspend fun generateWithRetry(
        model: String,
        apiKey: String,
        request: GeminiRequest
    ): GeminiResponse {
        var attempt = 0
        while (true) {
            val acquire = rateLimitManager.tryAcquire(
                provider = RateLimitedProvider.GEMINI,
                consumeHourlySlot = true,
                enforceMinInterval = false
            )
            if (!acquire.allowed) {
                throw IllegalStateException(acquire.reason ?: "Gemini rate limited.")
            }
            try {
                val resp = api.generateContent(model, apiKey, request)
                rateLimitManager.recordSuccess(RateLimitedProvider.GEMINI)
                return resp
            } catch (e: HttpException) {
                if (e.code() == 429) {
                    val decision = rateLimitManager.recordRateLimited(
                        RateLimitedProvider.GEMINI,
                        e.response()?.headers()?.get("Retry-After")
                    )
                    throw IllegalStateException(decision.reason ?: "Gemini HTTP 429", e)
                }
                val retryable = e.code() == 503 || e.code() == 500
                if (!retryable || attempt >= 2) throw e
                delay(1200L * (attempt + 1))
                attempt++
            }
        }
    }

    private fun requireApiKey(): String {
        val key = prefs.geminiApiKey?.trim()?.trim('"', '\'')
        require(!key.isNullOrBlank()) { "No Gemini API key set. Add one in Settings." }
        return key
    }

    /**
     * Calls Gemini's TTS-capable model and returns raw base64 PCM/MP3 audio
     * bytes (mimeType included) for SpeechManager to play, or null if the
     * call fails for any reason — SpeechManager then falls back to the
     * built-in Android TextToSpeech engine automatically.
     */
    suspend fun generateSpeechAudio(text: String): GeminiInlineData? = withContext(Dispatchers.IO) {
        val key = prefs.geminiApiKey?.trim()?.trim('"', '\'') ?: return@withContext null
        val acquire = rateLimitManager.tryAcquire(
            provider = RateLimitedProvider.GEMINI,
            consumeHourlySlot = true,
            enforceMinInterval = false
        )
        if (!acquire.allowed) return@withContext null
        try {
            val request = GeminiRequest(
                contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(text = text)))),
                generationConfig = GeminiGenerationConfig(
                    temperature = null,
                    maxOutputTokens = null,
                    responseModalities = listOf("AUDIO"),
                    speechConfig = GeminiSpeechConfig(
                        voiceConfig = GeminiVoiceConfig(
                            prebuiltVoiceConfig = GeminiPrebuiltVoiceConfig(voiceName = "Kore")
                        )
                    )
                )
            )
            val response = api.generateSpeech(ttsModel, key, request)
            rateLimitManager.recordSuccess(RateLimitedProvider.GEMINI)
            response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.inlineData
        } catch (e: HttpException) {
            if (e.code() == 429) {
                rateLimitManager.recordRateLimited(
                    RateLimitedProvider.GEMINI,
                    e.response()?.headers()?.get("Retry-After")
                )
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Transcribes a WAV audio clip inline via Gemini (`AiModelConfig.GEMINI_AUDIO_STT_MODEL`)
     * when Groq Whisper is rate limited or unavailable. Respects [RateLimitManager].
     */
    suspend fun transcribeAudioWav(
        wavBytes: ByteArray,
        languageMode: String
    ): Result<String> = withContext(Dispatchers.IO) {
        if (wavBytes.isEmpty()) return@withContext Result.success("")
        val key = prefs.geminiApiKey?.trim()?.trim('"', '\'')
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext Result.failure(IllegalStateException("No Gemini API key configured."))

        val acquire = rateLimitManager.tryAcquire(
            provider = RateLimitedProvider.GEMINI,
            consumeHourlySlot = true,
            enforceMinInterval = true
        )
        if (!acquire.allowed) {
            return@withContext Result.failure(IllegalStateException(acquire.reason ?: "Gemini rate limited."))
        }

        val langInstruction = when (languageMode) {
            "ml" -> "Malayalam"
            "en" -> "English"
            else -> "the exact language spoken (English, Malayalam, or Manglish)"
        }
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val request = GeminiRequest(
            contents = listOf(
                GeminiContent(
                    role = "user",
                    parts = listOf(
                        GeminiPart(
                            text = "Transcribe this audio clip verbatim as plain text only in $langInstruction. " +
                                "No commentary, no quotes, no markdown. If there is no clear speech, return an empty string."
                        ),
                        GeminiPart(
                            inlineData = GeminiInlineData(
                                mimeType = "audio/wav",
                                data = b64
                            )
                        )
                    )
                )
            ),
            generationConfig = GeminiGenerationConfig(
                temperature = 0.0,
                maxOutputTokens = 256
            )
        )

        try {
            val response = api.generateContent(AiModelConfig.GEMINI_AUDIO_STT_MODEL, key, request)
            rateLimitManager.recordSuccess(RateLimitedProvider.GEMINI)
            val text = response.candidates?.firstOrNull()?.content?.parts
                ?.firstOrNull { !it.text.isNullOrBlank() }?.text?.trim().orEmpty()
            Result.success(text)
        } catch (e: HttpException) {
            if (e.code() == 429) {
                val decision = rateLimitManager.recordRateLimited(
                    RateLimitedProvider.GEMINI,
                    e.response()?.headers()?.get("Retry-After")
                )
                return@withContext Result.failure(IllegalStateException(decision.reason ?: "Gemini HTTP 429", e))
            }
            Result.failure(formatHttpException(e, AiModelConfig.GEMINI_AUDIO_STT_MODEL))
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}
