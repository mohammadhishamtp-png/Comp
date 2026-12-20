package com.adhdcompanion.focus.jarvis

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ScreenAgentRunResult(
    val success: Boolean,
    val stepsExecuted: Int,
    val spokenSummary: String
)

private data class ScreenStepCommand(
    val action: String,
    val text: String = "",
    val x: Float = 0f,
    val y: Float = 0f,
    val url: String = "",
    val reply: String = ""
)

/**
 * Multi-step autonomous screen agent (up to 15 steps) for Hisham.
 * Each step: capture 720p JPEG + UI tree -> Gemini (`gemini-3.5-flash-lite` for fast turns,
 * optional `gemini-helium` for complex reasoning with automatic fallback) -> execute action
 * -> wait 700ms -> repeat until `done` or global STOP AGENT kill-switch.
 * Never clicks or bypasses UPI PIN screens.
 */
class ScreenAgentLoop(
    context: Context,
    private val prefs: SecurePrefsManager,
    private val webDownloadAgent: WebDownloadAgent
) {
    private val appContext = context.applicationContext
    private val gson = Gson()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun runGoal(
        goal: String,
        maxSteps: Int = MAX_STEPS,
        useComplexReasoning: Boolean = false,
        onSpeakUpdate: (String) -> Unit
    ): ScreenAgentRunResult {
        val service = JarvisAccessibilityService.instance
            ?: return ScreenAgentRunResult(
                success = false,
                stepsExecuted = 0,
                spokenSummary = "Please enable Kairos Voice Control in Accessibility first."
            )

        val apiKey = prefs.geminiApiKey?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return ScreenAgentRunResult(
                success = false,
                stepsExecuted = 0,
                spokenSummary = "Please add your Gemini key in Settings first."
            )
        }

        JarvisAgentBus.clearStop()
        JarvisAgentBus.updateState {
            it.copy(
                isScreenAgentRunning = true,
                screenAgentStep = 0,
                screenAgentMaxSteps = maxSteps,
                statusText = "Starting task…"
            )
        }

        val stepLog = mutableListOf<String>()
        var executed = 0

        try {
            for (step in 1..maxSteps) {
                if (JarvisAgentBus.isStopRequested()) {
                    return ScreenAgentRunResult(false, executed, "Stopped.")
                }

                if (service.isSensitivePaymentScreenActive()) {
                    onSpeakUpdate("Payment PIN screen detected. Please finish manually.")
                    return ScreenAgentRunResult(
                        success = false,
                        stepsExecuted = executed,
                        spokenSummary = "Paused for manual UPI PIN entry."
                    )
                }

                JarvisAgentBus.updateState {
                    it.copy(
                        isScreenAgentRunning = true,
                        screenAgentStep = step,
                        statusText = "Step $step/$maxSteps: ${goal.take(36)}"
                    )
                }

                val screenshotB64 = service.captureScreenBase64(maxDimensionPx = 720, quality = 70)
                // When takeScreenshot returns null (DRM / FLAG_SECURE), UI-tree text still drives navigation.
                val uiTree = service.extractUiTreeText(maxItems = 45)
                val command = requestNextStep(
                    apiKey = apiKey,
                    goal = goal,
                    step = step,
                    maxSteps = maxSteps,
                    uiTree = uiTree,
                    recentSteps = stepLog.takeLast(5),
                    screenshotBase64 = screenshotB64,
                    useComplexReasoning = useComplexReasoning
                ) ?: return ScreenAgentRunResult(
                    success = false,
                    stepsExecuted = executed,
                    spokenSummary = "Lost track of the screen."
                )

                val ok = executeStep(service, command, onSpeakUpdate)
                executed = step
                stepLog.add("step $step: ${command.action}(${command.text.ifBlank { command.url }}) -> $ok")

                if (command.action == "done") {
                    val summary = command.reply.ifBlank { "Task complete." }
                    return ScreenAgentRunResult(true, executed, summary)
                }

                delay(STEP_DELAY_MS)
            }

            return ScreenAgentRunResult(
                success = false,
                stepsExecuted = executed,
                spokenSummary = "Reached $maxSteps steps without finishing."
            )
        } finally {
            JarvisAgentBus.updateState {
                it.copy(isScreenAgentRunning = false, screenAgentStep = 0)
            }
        }
    }

    private fun executeStep(
        service: JarvisAccessibilityService,
        cmd: ScreenStepCommand,
        onSpeakUpdate: (String) -> Unit
    ): Boolean {
        return when (cmd.action.lowercase(Locale.ROOT)) {
            "tap_text" -> service.clickNodeByText(cmd.text)
            "tap_xy" -> service.tapXY(cmd.x, cmd.y)
            "type_text" -> service.typeTextInFocusedField(cmd.text)
            "click_send" -> service.clickSendButton()
            "enter" -> service.pressEnterOnFocusedField()
            "scroll_down" -> service.scrollDirection(scrollDown = true)
            "scroll_up" -> service.scrollDirection(scrollDown = false)
            "back" -> service.goBack()
            "home" -> service.goHome()
            "open_url" -> {
                val safe = webDownloadAgent.normalizeUrl(cmd.url) ?: return false
                runCatching {
                    appContext.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(safe)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    true
                }.getOrDefault(false)
            }
            "download_url" -> {
                val safe = webDownloadAgent.normalizeUrl(cmd.url) ?: return false
                webDownloadAgent.enqueueSystemDownload(safe, cmd.text, onSpeakUpdate).success
            }
            "done" -> true
            else -> false
        }
    }

    private suspend fun requestNextStep(
        apiKey: String,
        goal: String,
        step: Int,
        maxSteps: Int,
        uiTree: String,
        recentSteps: List<String>,
        screenshotBase64: String?,
        useComplexReasoning: Boolean
    ): ScreenStepCommand? = withContext(Dispatchers.IO) {
        val promptText = buildString {
            append("Goal: $goal\n")
            append("Step $step of $maxSteps.\n")
            if (recentSteps.isNotEmpty()) {
                append("Recent actions:\n${recentSteps.joinToString("\n")}\n")
            }
            if (screenshotBase64.isNullOrBlank()) {
                append("(Screenshot unavailable — rely on UI tree nodes below.)\n")
            }
            append("Visible UI nodes:\n$uiTree\n\n")
            append(
                """
Respond with ONLY one JSON object (no markdown):
{"action":"tap_text|tap_xy|type_text|click_send|enter|scroll_down|scroll_up|open_url|download_url|back|home|done","text":"","x":0,"y":0,"url":"","reply":"Short natural status"}
Rules:
- For messaging, chat, SMS, WhatsApp, or post flows, NEVER stop at a draft composer: type the text and use "click_send" (or tap the Send button / "അയയ്ക്കുക") and confirm it sent before outputting "done".
- Never interact with UPI PIN or banking password screens; if seen, output action="done" asking the user to enter it manually.
""".trimIndent()
            )
        }

        val parts = mutableListOf<Map<String, Any>>(
            mapOf("text" to promptText)
        )
        if (!screenshotBase64.isNullOrBlank()) {
            parts.add(
                mapOf(
                    "inline_data" to mapOf(
                        "mime_type" to "image/jpeg",
                        "data" to screenshotBase64
                    )
                )
            )
        }

        val body = mapOf(
            "contents" to listOf(mapOf("parts" to parts)),
            "generationConfig" to mapOf("temperature" to 0.2, "maxOutputTokens" to 256)
        )

        val modelOrder = if (useComplexReasoning) {
            listOf(GEMINI_COMPLEX_MODEL, GEMINI_VISION_MODEL)
        } else {
            listOf(GEMINI_VISION_MODEL, GEMINI_COMPLEX_MODEL)
        }

        for (modelId in modelOrder) {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent?key=$apiKey")
                .addHeader("Content-Type", "application/json")
                .post(gson.toJson(body).toRequestBody(jsonMediaType))
                .build()

            val parsed = runCatching {
                httpClient.newCall(request).execute().use { response ->
                    val raw = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw IOException("Gemini HTTP ${response.code}")
                    val root = JsonParser.parseString(raw).asJsonObject
                    val text = root
                        .getAsJsonArray("candidates")
                        ?.get(0)?.asJsonObject
                        ?.getAsJsonObject("content")
                        ?.getAsJsonArray("parts")
                        ?.get(0)?.asJsonObject
                        ?.get("text")?.asString
                        ?: return@use null
                    parseStepJson(text)
                }
            }.getOrNull()

            if (parsed != null) return@withContext parsed
        }
        null
    }

    private fun parseStepJson(raw: String): ScreenStepCommand? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            val obj = JsonParser.parseString(cleaned.substring(start, end + 1)).asJsonObject
            ScreenStepCommand(
                action = obj.optStr("action"),
                text = obj.optStr("text"),
                x = obj.get("x")?.takeIf { !it.isJsonNull }?.let { runCatching { it.asFloat }.getOrDefault(0f) } ?: 0f,
                y = obj.get("y")?.takeIf { !it.isJsonNull }?.let { runCatching { it.asFloat }.getOrDefault(0f) } ?: 0f,
                url = obj.optStr("url"),
                reply = obj.optStr("reply")
            )
        }.getOrNull()
    }

    private fun JsonObject.optStr(key: String): String {
        val elem = get(key) ?: return ""
        return if (elem.isJsonNull) "" else runCatching { elem.asString.trim() }.getOrDefault("")
    }

    companion object {
        const val MAX_STEPS = 15
        private const val STEP_DELAY_MS = 700L
        private const val GEMINI_VISION_MODEL = AiModelConfig.GEMINI_VISION_FAST_MODEL
        private const val GEMINI_COMPLEX_MODEL = AiModelConfig.GEMINI_PLANNING_MODEL
    }
}
