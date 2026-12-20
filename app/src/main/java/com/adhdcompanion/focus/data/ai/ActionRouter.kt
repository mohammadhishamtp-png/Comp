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
import java.util.concurrent.TimeUnit

enum class JarvisActionType(val wireName: String) {
    OPEN_APP("open_app"),
    LOCK_DEVICE("lock_device"),
    PAY_UPI("pay_upi"),
    RUN_TERMUX("run_termux"),
    SPEAK_ONLY("speak_only");

    companion object {
        fun fromWire(value: String?): JarvisActionType? {
            val normalized = value?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wireName == normalized }
        }
    }
}

data class JarvisActionParams(
    val appName: String = "",
    val upiId: String = "",
    val name: String = "",
    val amount: String = "",
    val script: String = ""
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
 * Lightweight Groq tool-routing client (temperature = 0.2).
 *
 * - Device-control requests return strict JSON parsed into [JarvisActionCommand].
 * - Normal questions/chat return plain text via [ActionRouteResult.PlainText].
 * - Uses `openai/gpt-oss-120b` by default with `openai/gpt-oss-20b` fallback.
 */
class ActionRouter(
    private val prefs: SecurePrefsManager,
    client: OkHttpClient? = null
) {
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient = client ?: OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun route(userInput: String): ActionRouteResult = withContext(Dispatchers.IO) {
        val trimmed = userInput.trim()
        if (trimmed.isBlank()) {
            return@withContext ActionRouteResult.Unavailable("No voice command received.")
        }

        val apiKey = prefs.groqApiKey
        if (apiKey.isNullOrBlank()) {
            return@withContext ActionRouteResult.Unavailable("Groq API key not configured.")
        }

        val models = listOf(GROQ_PRIMARY_MODEL, GROQ_FALLBACK_MODEL)
        var lastError: String? = null

        for (model in models) {
            try {
                val rawContent = callGroq(apiKey = apiKey, model = model, userInput = trimmed)
                return@withContext parseResponse(rawContent, modelUsed = model)
            } catch (err: Exception) {
                lastError = err.message ?: model
            }
        }

        ActionRouteResult.Unavailable(lastError ?: "Groq action routing failed.")
    }

    private fun callGroq(
        apiKey: String,
        model: String,
        userInput: String
    ): String {
        val payload = mapOf(
            "model" to model,
            "stream" to false,
            "temperature" to ROUTING_TEMPERATURE,
            "max_tokens" to 256,
            "messages" to listOf(
                mapOf("role" to "system", "content" to SYSTEM_PROMPT_ACTION_ROUTER),
                mapOf("role" to "user", "content" to userInput)
            )
        )

        val request = Request.Builder()
            .url(GROQ_CHAT_URL)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .post(gson.toJson(payload).toRequestBody(jsonMediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val bodyString = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Groq $model HTTP ${response.code}")
            }
            val root = JsonParser.parseString(bodyString).asJsonObject
            val choices = root.getAsJsonArray("choices")
                ?: throw IOException("Groq $model returned no choices")
            if (choices.size() == 0) {
                throw IOException("Groq $model returned empty choices")
            }
            val content = choices[0].asJsonObject
                .getAsJsonObject("message")
                ?.get("content")
                ?.takeIf { !it.isJsonNull }
                ?.asString
                ?.trim()
            if (content.isNullOrBlank()) {
                throw IOException("Groq $model returned empty content")
            }
            return content
        }
    }

    internal fun parseResponse(rawContent: String, modelUsed: String): ActionRouteResult {
        val cleaned = rawContent.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val jsonObject = extractJsonObject(cleaned)
        if (jsonObject != null) {
            val actionType = JarvisActionType.fromWire(jsonObject.optString("action"))
            if (actionType != null) {
                val paramsObj = jsonObject.getAsJsonObjectOrNull("params")
                val params = JarvisActionParams(
                    appName = paramsObj?.optString("app_name").orEmpty(),
                    upiId = paramsObj?.optString("upi_id").orEmpty(),
                    name = paramsObj?.optString("name").orEmpty(),
                    amount = paramsObj?.optString("amount").orEmpty(),
                    script = paramsObj?.optString("script").orEmpty()
                )
                val reply = jsonObject.optString("reply")
                    .ifBlank { defaultReplyFor(actionType) }
                return ActionRouteResult.Action(
                    command = JarvisActionCommand(
                        action = actionType,
                        params = params,
                        reply = reply
                    ),
                    modelUsed = modelUsed
                )
            }
        }

        return ActionRouteResult.PlainText(
            text = rawContent.trim(),
            modelUsed = modelUsed
        )
    }

    private fun extractJsonObject(text: String): JsonObject? {
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        return runCatching {
            val element = JsonParser.parseString(text)
            if (element.isJsonObject) element.asJsonObject else null
        }.getOrNull()
    }

    private fun JsonObject.getAsJsonObjectOrNull(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
    }

    private fun JsonObject.optString(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }

    private fun defaultReplyFor(action: JarvisActionType): String = when (action) {
        JarvisActionType.OPEN_APP -> "Opening app."
        JarvisActionType.LOCK_DEVICE -> "Locking screen."
        JarvisActionType.PAY_UPI -> "Opening UPI payment for confirmation."
        JarvisActionType.RUN_TERMUX -> "Running Termux script."
        JarvisActionType.SPEAK_ONLY -> "Done."
    }

    companion object {
        private const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
        const val GROQ_PRIMARY_MODEL = "openai/gpt-oss-120b"
        const val GROQ_FALLBACK_MODEL = "openai/gpt-oss-20b"
        const val ROUTING_TEMPERATURE = 0.2

        const val SYSTEM_PROMPT_ACTION_ROUTER =
            "You are Kairos, a fast Android voice assistant on a 4GB RAM tablet.\n" +
                "If the user asks to perform a device action (open an app, lock the screen, send a UPI payment, run a Termux script, or give a brief spoken acknowledgment), respond with ONLY a raw valid JSON object (no markdown fences, no extra prose):\n" +
                "{\n" +
                "  \"action\": \"open_app | lock_device | pay_upi | run_termux | speak_only\",\n" +
                "  \"params\": {\n" +
                "    \"app_name\": \"\",\n" +
                "    \"upi_id\": \"\",\n" +
                "    \"name\": \"\",\n" +
                "    \"amount\": \"\",\n" +
                "    \"script\": \"\"\n" +
                "  },\n" +
                "  \"reply\": \"Short spoken confirmation under 12 words\"\n" +
                "}\n" +
                "Rules:\n" +
                "- Always pick exactly one action string from the list.\n" +
                "- For pay_upi: copy any missing upi_id or amount as \"\". Never invent payment details.\n" +
                "- For run_termux: use ~/storage/ paths only (never /sdcard).\n" +
                "- Keep \"reply\" natural and strictly under 12 words.\n" +
                "- For normal questions, explanations, or general chat, respond in concise plain text as usual (NOT JSON)."
    }
}
