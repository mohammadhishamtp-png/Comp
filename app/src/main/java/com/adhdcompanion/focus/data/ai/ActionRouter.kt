package com.adhdcompanion.focus.data.ai

import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class JarvisActionType(val wireName: String) {
    OPEN_APP("open_app"),
    LOCK_DEVICE("lock_device"),
    PAY_UPI("pay_upi"),
    RUN_TERMUX("run_termux"),
    OPEN_URL("open_url"),
    BROWSE_AND_DOWNLOAD("browse_and_download"),
    AUTO_TASK("auto_task"),
    FIND_FILE("find_file"),
    SEND_VOICE_NOTE("send_voice_note"),
    SEND_WHATSAPP("send_whatsapp"),
    SEND_SMS("send_sms"),
    PLACE_CALL("place_call"),
    SCREEN_AGENT("screen_agent"),
    SET_SILENT_MODE("set_silent_mode"),
    SPEAK_ONLY("speak_only");

    companion object {
        fun fromWire(value: String?): JarvisActionType? {
            val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

data class JarvisActionParams(
    val appName: String = "",
    val upiId: String = "",
    val name: String = "",
    val amount: String = "",
    val script: String = "",
    val url: String = "",
    val query: String = "",
    val contact: String = "",
    val contactOrNumber: String = "",
    val message: String = "",
    val spokenMessage: String = "",
    val goal: String = "",
    val filename: String = "",
    val useTermux: Boolean = false,
    val silentEnabled: Boolean = false
)

data class JarvisActionCommand(
    val action: JarvisActionType,
    val params: JarvisActionParams,
    val reply: String
)

sealed interface ActionRouteResult {
    data class Action(
        val command: JarvisActionCommand,
        val modelUsed: String
    ) : ActionRouteResult

    data class PlainText(
        val text: String,
        val modelUsed: String
    ) : ActionRouteResult

    data class Unavailable(
        val reason: String
    ) : ActionRouteResult
}

/**
 * Autonomous Groq tool-calling / action router for Hisham.
 * Routes device, web download, messaging, Termux, and screen-agent requests to strict JSON
 * at temperature = 0.2 while keeping normal Q&A as plain text.
 * Uses `openai/gpt-oss-120b` primary with `openai/gpt-oss-20b` fallback.
 */
class ActionRouter(
    private val prefs: SecurePrefsManager,
    private val rateLimitManager: RateLimitManager = RateLimitManager()
) {

    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun route(
        userMessage: String,
        historySummary: String = "",
        memoryBlock: String = ""
    ): ActionRouteResult = withContext(Dispatchers.IO) {
        val groqKey = prefs.groqApiKey?.trim().orEmpty()
        if (groqKey.isEmpty()) {
            return@withContext ActionRouteResult.Unavailable("No Groq API key configured.")
        }

        val models = listOf(PRIMARY_MODEL, FALLBACK_MODEL)
        var lastError = "Groq request failed."

        val userPayload = buildString {
            if (memoryBlock.isNotBlank()) {
                append(memoryBlock.trim())
                append("\n\n")
            }
            if (historySummary.isNotBlank()) {
                append("Recent conversation context (use to resolve pronouns like 'that', 'it', 'the second one'):\n")
                append(historySummary.trim())
                append("\n\n")
            }
            append("Latest request:\n")
            append(userMessage)
        }

        val rlCheck = rateLimitManager.tryAcquire(
            provider = RateLimitedProvider.GROQ,
            consumeHourlySlot = false,
            enforceMinInterval = false
        )
        if (!rlCheck.allowed) {
            return@withContext ActionRouteResult.Unavailable(rlCheck.reason ?: "Groq rate limited.")
        }

        for (model in models) {
            try {
                val raw = callGroq(groqKey, model, SYSTEM_PROMPT, userPayload)
                val parsed = parseActionJson(raw)
                return@withContext if (parsed != null) {
                    ActionRouteResult.Action(command = parsed, modelUsed = model)
                } else {
                    ActionRouteResult.PlainText(text = raw.trim(), modelUsed = model)
                }
            } catch (e: RateLimitException) {
                return@withContext ActionRouteResult.Unavailable(e.message ?: "Groq rate limited.")
            } catch (e: IOException) {
                lastError = e.message ?: "Network error contacting Groq."
            } catch (e: Exception) {
                lastError = e.message ?: "Groq routing error."
            }
        }
        ActionRouteResult.Unavailable(lastError)
    }

    private class RateLimitException(message: String) : IOException(message)

    /**
     * Picks the best download link index from a numbered list of extracted DOM links
     * using Groq at temperature = 0.2.
     */
    suspend fun selectBestLinkIndex(
        userGoal: String,
        numberedLinks: List<String>
    ): Int? = withContext(Dispatchers.IO) {
        val groqKey = prefs.groqApiKey?.trim().orEmpty()
        if (groqKey.isEmpty() || numberedLinks.isEmpty()) return@withContext null

        val prompt = buildString {
            append("Goal from Hisham: $userGoal\n")
            append("Candidate links (0-based index):\n")
            numberedLinks.take(40).forEachIndexed { idx, line ->
                append("$idx: $line\n")
            }
            append("Respond with ONLY the integer index of the single best downloadable file link, or -1 if none match.")
        }

        for (model in listOf(FALLBACK_MODEL, PRIMARY_MODEL)) {
            val raw = runCatching {
                callGroq(
                    groqKey = groqKey,
                    model = model,
                    systemPrompt = "You are a precise file link selector. Output only a single integer index.",
                    userMessage = prompt
                )
            }.getOrNull() ?: continue
            val match = Regex("-?\\d+").find(raw)?.value?.toIntOrNull()
            if (match != null && match in numberedLinks.indices) {
                return@withContext match
            }
            if (match == -1) return@withContext null
        }
        null
    }

    private fun callGroq(
        groqKey: String,
        model: String,
        systemPrompt: String,
        userMessage: String
    ): String {
        val body = JsonObject().apply {
            addProperty("model", model)
            addProperty("temperature", ROUTING_TEMPERATURE)
            addProperty("max_completion_tokens", 512)
            add("messages", gson.toJsonTree(
                listOf(
                    mapOf("role" to "system", "content" to systemPrompt),
                    mapOf("role" to "user", "content" to userMessage)
                )
            ))
        }

        val request = Request.Builder()
            .url(GROQ_CHAT_URL)
            .addHeader("Authorization", "Bearer $groqKey")
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(body).toRequestBody(jsonMediaType))
            .build()

        val acquire = rateLimitManager.tryAcquire(
            provider = RateLimitedProvider.GROQ,
            consumeHourlySlot = true,
            enforceMinInterval = false
        )
        if (!acquire.allowed) {
            throw RateLimitException(acquire.reason ?: "Groq rate limited.")
        }

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (response.code == 429) {
                val decision = rateLimitManager.recordRateLimited(
                    RateLimitedProvider.GROQ,
                    response.header("Retry-After")
                )
                throw RateLimitException(decision.reason ?: "Groq HTTP 429")
            }
            if (!response.isSuccessful) {
                throw IOException("Groq HTTP ${response.code}: ${rawBody.take(180)}")
            }
            rateLimitManager.recordSuccess(RateLimitedProvider.GROQ)
            val root = JsonParser.parseString(rawBody).asJsonObject
            val choices = root.getAsJsonArray("choices")
            if (choices == null || choices.size() == 0) {
                throw IOException("Groq returned empty choices.")
            }
            val message = choices[0].asJsonObject.getAsJsonObject("message")
            return message?.get("content")?.asString?.trim()
                ?: throw IOException("Groq message content missing.")
        }
    }

    internal fun parseActionJson(raw: String): JarvisActionCommand? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (!cleaned.startsWith("{") || !cleaned.endsWith("}")) return null

        return runCatching {
            val obj = JsonParser.parseString(cleaned).asJsonObject
            val action = JarvisActionType.fromWire(obj.get("action")?.asString) ?: return null
            val paramsObj = obj.getAsJsonObject("params")
            val params = JarvisActionParams(
                appName = paramsObj.optString("app_name"),
                upiId = paramsObj.optString("upi_id"),
                name = paramsObj.optString("name"),
                amount = paramsObj.optString("amount"),
                script = paramsObj.optString("script"),
                url = paramsObj.optString("url"),
                query = paramsObj.optString("query"),
                contact = paramsObj.optString("contact"),
                contactOrNumber = paramsObj.optString("contact_or_number")
                    .ifBlank { paramsObj.optString("contact") },
                message = paramsObj.optString("message"),
                spokenMessage = paramsObj.optString("spoken_message"),
                goal = paramsObj.optString("goal"),
                filename = paramsObj.optString("filename"),
                useTermux = paramsObj?.get("use_termux")?.takeIf { !it.isJsonNull }?.let {
                    runCatching { it.asBoolean }.getOrDefault(false)
                } ?: false,
                silentEnabled = paramsObj?.get("silent_enabled")?.takeIf { !it.isJsonNull }?.let {
                    runCatching { it.asBoolean }.getOrDefault(false)
                } ?: false
            )
            val reply = obj.optString("reply").ifBlank { "On it." }
            JarvisActionCommand(action = action, params = params, reply = reply)
        }.getOrNull()
    }

    private fun JsonObject?.optString(key: String): String {
        val elem = this?.get(key) ?: return ""
        return if (elem.isJsonNull) "" else runCatching { elem.asString.trim() }.getOrDefault("")
    }

    companion object {
        private const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
        const val PRIMARY_MODEL = AiModelConfig.GROQ_PRIMARY_MODEL
        const val FALLBACK_MODEL = AiModelConfig.GROQ_BACKUP_MODEL
        const val ROUTING_TEMPERATURE = 0.2

        private const val SYSTEM_PROMPT = """
You are Kairos, a fast, capable autonomous Android agent running on Hisham's Redmi Pad SE 4G.
Understand English, Malayalam (മലയാളം), and Manglish naturally.
LANGUAGE LOCK: Reply ONLY in English or Malayalam, matching the user's language (English or Manglish -> English; Malayalam -> Malayalam). NEVER reply in Italian, Spanish, French, Hindi, German, or any other language.
Do NOT force the name "Hisham" into every reply — only use "Hisham" when asked who you are/who owns the device, or in security alerts.

If the request is a normal knowledge, study, math, coding, or chat question, respond in concise plain text (NO JSON), keeping spoken replies to at most 25 words (or 2 short sentences) unless detailed prose is genuinely needed on screen.

If the request asks to perform ANY device, calling, web, file, messaging, payment, Termux, or multi-step screen action, respond with ONLY ONE strict JSON object (no markdown fences, no extra prose):
{
  "action": "open_app | lock_device | pay_upi | run_termux | open_url | browse_and_download | auto_task | find_file | place_call | send_voice_note | send_whatsapp | send_sms | screen_agent | set_silent_mode | speak_only",
  "params": {
    "app_name": "",
    "upi_id": "",
    "name": "",
    "amount": "",
    "script": "",
    "url": "",
    "query": "",
    "contact": "",
    "contact_or_number": "",
    "message": "",
    "spoken_message": "",
    "goal": "",
    "filename": "",
    "use_termux": false,
    "silent_enabled": false
  },
  "reply": "Short natural spoken confirmation in English or Malayalam, max 20 words (no forced name)"
}

Rules:
- For calling someone ("call mom", "umma-ne vilikku", "call John and say I'm late") use "place_call" with contact_or_number and optional spoken_message.
- For explicit silent/DND requests ("silent mode on/off") use "set_silent_mode" with silent_enabled=true/false.
- For web downloads ("open this site, find the PDF, download it") use "browse_and_download" with url + query/filename. Set use_termux=true if yt-dlp, curl, video download, or Termux is mentioned.
- For multi-step on-screen app control use "screen_agent" or "auto_task" with goal describing what to achieve.
- For Termux scripts/commands ALWAYS use ~/storage/ paths, never /sdcard.
- For pay_upi, populate upi_id, name, and amount; NEVER claim to enter the UPI PIN automatically.
- For send_voice_note, send_whatsapp, or send_sms, populate contact and message (Kairos auto-injects and clicks Send directly; never claim to stop at a wa.me draft).
- Keep "reply" concise, natural, strictly English or Malayalam, and under 25 words.
"""
    }
}
