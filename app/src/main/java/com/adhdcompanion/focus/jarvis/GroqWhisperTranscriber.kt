package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.data.ai.RateLimitDecision
import com.adhdcompanion.focus.data.ai.RateLimitManager
import com.adhdcompanion.focus.data.ai.RateLimitedProvider
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.tts.BilingualTextSplitter
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class SttDiagnostics(
    val sttRaw: String,
    val durationMs: Long,
    val peakRms: Double,
    val meanRms: Double,
    val rmsGateThreshold: Double,
    val gateReason: String,
    val whisperLang: String = "en",
    val detectedLanguage: String = "",
    val retriedWithEn: Boolean = false,
    val gainApplied: Double = 1.0,
    val promptUsed: String = "",
    val noiseFloor: Double = 0.0,
    val rateLimitState: String = ""
) {
    fun toDebugSummary(): String {
        val rawDisplay = if (sttRaw.isBlank()) "<empty>" else sttRaw.replace('\n', ' ').trim().take(80)
        val promptDisplay = if (promptUsed.isBlank()) "<none>" else promptUsed
        val rl = if (rateLimitState.isBlank()) "" else " | $rateLimitState"
        val det = detectedLanguage.ifBlank { "?" }
        return "STT raw=\"$rawDisplay\" | reqLang=$whisperLang detLang=$det retryEn=$retriedWithEn " +
            "gain=${"%.2f".format(Locale.US, gainApplied)}x | prompt=\"$promptDisplay\" | " +
            "dur=${durationMs}ms | peak=${peakRms.toInt()} | floor=${noiseFloor.toInt()} | " +
            "gate=${rmsGateThreshold.toInt()} | mean=${meanRms.toInt()} | $gateReason$rl"
    }
}

sealed interface WhisperResult {
    data class Transcript(
        val text: String,
        val whisperLangHint: String?,
        val detectedLanguage: String,
        val retriedWithEn: Boolean,
        val gainApplied: Double,
        val fallbackLocale: String,
        val meanRms: Double,
        val durationMs: Long,
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class RejectedLanguage(
        val rawText: String,
        val detectedLanguage: String,
        val retriedWithEn: Boolean,
        val gainApplied: Double,
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class FilteredHallucination(
        val rawText: String,
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class NoSpeech(
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class RateLimited(
        val decision: RateLimitDecision,
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class Cancelled(
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class Error(
        val reason: String,
        val diagnostics: SttDiagnostics
    ) : WhisperResult
}

/**
 * Groq Whisper (`whisper-large-v3-turbo`) uploader paired with [ContinuousListener].
 *
 * Phase 1b language-lock guarantees:
 * - Requests `response_format=verbose_json` and `temperature=0`.
 * - Reads the detected `"language"` field. In Auto mode, accepts ONLY `en` and `ml`.
 * - If another language is detected in Auto mode (e.g. Italian), retries ONCE with `language=en`.
 * - If the retried transcript is still not plausible English or Malayalam, returns
 *   [WhisperResult.RejectedLanguage] so the service drops it and asks "Say that again."
 * - Logs raw transcript, detected language, retry status, and software gain applied.
 */
class GroqWhisperTranscriber(
    context: Context,
    private val prefs: SecurePrefsManager,
    private val rateLimitManager: RateLimitManager = RateLimitManager()
) {
    private val appContext = context.applicationContext

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun isAvailable(): Boolean = prefs.hasGroqApiKey() && hasMicPermission()

    fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun transcribePcm(
        pcmBytes: ByteArray,
        durationMs: Long,
        peakRms: Double,
        meanRms: Double,
        noiseFloor: Double,
        speechGate: Double,
        gainApplied: Double = 1.0,
        installedAppLabels: List<String> = emptyList()
    ): WhisperResult = withContext(Dispatchers.IO) {
        val langSpec = AiModelConfig.resolveSttLanguage(prefs.sttLanguageMode)
        val reqLangLabel = langSpec.whisperLanguageParam ?: "auto"
        val isCleanClip = noiseFloor <= 0.0 || peakRms >= noiseFloor * CLEAN_PROMPT_FLOOR_MULTIPLIER
        val promptToSend = if (
            prefs.whisperAppPromptEnabled &&
            langSpec.mode == "en" &&
            isCleanClip &&
            installedAppLabels.isNotEmpty()
        ) {
            installedAppLabels.take(12).joinToString(", ")
        } else {
            ""
        }

        val groqKey = prefs.groqApiKey?.trim().orEmpty()
        if (groqKey.isEmpty()) {
            val diag = SttDiagnostics(
                sttRaw = "",
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = "no Groq API key",
                whisperLang = reqLangLabel,
                gainApplied = gainApplied,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            return@withContext WhisperResult.Error("No Groq API key configured.", diag)
        }

        val rlDecision = rateLimitManager.tryAcquire(RateLimitedProvider.GROQ, consumeHourlySlot = true)
        if (!rlDecision.allowed) {
            val diag = SttDiagnostics(
                sttRaw = "",
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = rlDecision.reason ?: "rate limited",
                whisperLang = reqLangLabel,
                gainApplied = gainApplied,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            Log.w(TAG, "Upload skipped by RateLimitManager: ${diag.toDebugSummary()}")
            return@withContext WhisperResult.RateLimited(rlDecision, diag)
        }

        val tempWav = File(appContext.cacheDir, "kairos_whisper_${System.currentTimeMillis()}.wav")
        return@withContext try {
            writeWavFile(tempWav, pcmBytes, SAMPLE_RATE_HZ, CHANNELS, BITS_PER_SAMPLE)
            Log.i(
                TAG,
                "Whisper request -> bytes=${tempWav.length()} dur=${durationMs}ms " +
                    "peak=${peakRms.toInt()} mean=${meanRms.toInt()} floor=${noiseFloor.toInt()} " +
                    "gate=${speechGate.toInt()} gain=${"%.2f".format(Locale.US, gainApplied)}x " +
                    "lang=$reqLangLabel format=verbose_json temp=0 prompt=\"${promptToSend.ifBlank { "<none>" }}\" " +
                    rateLimitManager.debugSummary()
            )

            val firstResult = uploadToGroqWhisper(
                groqKey = groqKey,
                wavFile = tempWav,
                whisperLangHint = langSpec.whisperLanguageParam,
                fallbackLocale = langSpec.fallbackLocale,
                promptToSend = promptToSend,
                peakRms = peakRms,
                meanRms = meanRms,
                noiseFloor = noiseFloor,
                speechGate = speechGate,
                gainApplied = gainApplied,
                durationMs = durationMs,
                retriedWithEn = false
            )

            // Auto-mode language lock: if Whisper detects anything other than EN or ML, retry ONCE with language=en
            if (langSpec.mode == "auto" && firstResult is WhisperResult.RejectedLanguage && !firstResult.retriedWithEn) {
                Log.w(
                    TAG,
                    "Auto mode detected disallowed lang='${firstResult.detectedLanguage}' " +
                        "raw=\"${firstResult.rawText.take(60)}\" — retrying ONCE with language=en"
                )
                val retryGate = rateLimitManager.tryAcquire(
                    provider = RateLimitedProvider.GROQ,
                    consumeHourlySlot = true,
                    enforceMinInterval = false
                )
                if (!retryGate.allowed) {
                    return@withContext firstResult
                }
                val retryResult = uploadToGroqWhisper(
                    groqKey = groqKey,
                    wavFile = tempWav,
                    whisperLangHint = "en",
                    fallbackLocale = "en-IN",
                    promptToSend = "",
                    peakRms = peakRms,
                    meanRms = meanRms,
                    noiseFloor = noiseFloor,
                    speechGate = speechGate,
                    gainApplied = gainApplied,
                    durationMs = durationMs,
                    retriedWithEn = true
                )
                if (retryResult is WhisperResult.Transcript && !isPlausibleEnglishOrMalayalam(retryResult.text)) {
                    val rejDiag = retryResult.diagnostics.copy(
                        gateReason = "rejected after en retry (implausible script/text)"
                    )
                    Log.w(TAG, "Rejected after EN retry: ${rejDiag.toDebugSummary()}")
                    return@withContext WhisperResult.RejectedLanguage(
                        rawText = retryResult.text,
                        detectedLanguage = retryResult.detectedLanguage,
                        retriedWithEn = true,
                        gainApplied = gainApplied,
                        diagnostics = rejDiag
                    )
                }
                retryResult
            } else {
                firstResult
            }
        } catch (e: IOException) {
            Log.w(TAG, "Whisper IO error: ${e.message}")
            val diag = SttDiagnostics(
                sttRaw = "",
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = "HTTP/IO error: ${e.message?.take(60)}",
                whisperLang = reqLangLabel,
                gainApplied = gainApplied,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            WhisperResult.Error(e.message ?: "Whisper network error.", diag)
        } catch (t: Throwable) {
            Log.w(TAG, "Whisper transcription error: ${t.message}")
            val diag = SttDiagnostics(
                sttRaw = "",
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = "error: ${t.message?.take(60)}",
                whisperLang = reqLangLabel,
                gainApplied = gainApplied,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            WhisperResult.Error(t.message ?: "Whisper transcription failed.", diag)
        } finally {
            runCatching {
                if (tempWav.exists()) tempWav.delete()
            }
        }
    }

    private fun uploadToGroqWhisper(
        groqKey: String,
        wavFile: File,
        whisperLangHint: String?,
        fallbackLocale: String,
        promptToSend: String,
        peakRms: Double,
        meanRms: Double,
        noiseFloor: Double,
        speechGate: Double,
        gainApplied: Double,
        durationMs: Long,
        retriedWithEn: Boolean
    ): WhisperResult {
        val reqLangLabel = whisperLangHint ?: "auto"
        val wavMediaType = "audio/wav".toMediaType()
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", wavFile.name, wavFile.asRequestBody(wavMediaType))
            .addFormDataPart("model", WHISPER_MODEL)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")

        if (promptToSend.isNotBlank()) {
            builder.addFormDataPart("prompt", promptToSend)
        }
        if (!whisperLangHint.isNullOrBlank()) {
            builder.addFormDataPart("language", whisperLangHint)
        }

        val request = Request.Builder()
            .url(GROQ_TRANSCRIPTIONS_URL)
            .addHeader("Authorization", "Bearer $groqKey")
            .post(builder.build())
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (response.code == 429) {
                val retryAfter = response.header("Retry-After")
                val decision = rateLimitManager.recordRateLimited(RateLimitedProvider.GROQ, retryAfter)
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = decision.reason ?: "HTTP 429",
                    whisperLang = reqLangLabel,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Whisper HTTP 429: ${diag.toDebugSummary()}")
                return WhisperResult.RateLimited(decision, diag)
            }
            if (!response.isSuccessful) {
                val safeErr = rawBody.replace(groqKey, "[REDACTED]").take(240)
                Log.w(TAG, "Whisper HTTP ${response.code} error=$safeErr")
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "HTTP error ${response.code}",
                    whisperLang = reqLangLabel,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                return WhisperResult.Error("Whisper HTTP ${response.code}", diag)
            }

            rateLimitManager.recordSuccess(RateLimitedProvider.GROQ)

            val parsedObj = runCatching {
                JsonParser.parseString(rawBody).asJsonObject
            }.onFailure { err ->
                Log.w(TAG, "Whisper verbose_json parse error: ${err.message}")
            }.getOrNull()

            val text = parsedObj?.get("text")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val rawDetectedLang = parsedObj?.get("language")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
            val detectedLang = normalizeWhisperLanguage(rawDetectedLang)

            if (text.isBlank()) {
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "empty transcript",
                    whisperLang = reqLangLabel,
                    detectedLanguage = detectedLang,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Whisper empty transcript: ${diag.toDebugSummary()}")
                return WhisperResult.NoSpeech(diag)
            }

            // Enforce language lock in Auto mode (accept only en and ml)
            if (whisperLangHint == null) {
                val allowedLang = detectedLang == "en" || detectedLang == "ml" ||
                    (detectedLang.isBlank() && isPlausibleEnglishOrMalayalam(text))
                if (!allowedLang) {
                    val diag = SttDiagnostics(
                        sttRaw = text,
                        durationMs = durationMs,
                        peakRms = peakRms,
                        meanRms = meanRms,
                        rmsGateThreshold = speechGate,
                        gateReason = "disallowed language '$detectedLang'",
                        whisperLang = reqLangLabel,
                        detectedLanguage = detectedLang,
                        retriedWithEn = retriedWithEn,
                        gainApplied = gainApplied,
                        promptUsed = promptToSend,
                        noiseFloor = noiseFloor,
                        rateLimitState = rateLimitManager.debugSummary()
                    )
                    Log.w(TAG, "Rejected Whisper language: ${diag.toDebugSummary()}")
                    return WhisperResult.RejectedLanguage(
                        rawText = text,
                        detectedLanguage = detectedLang.ifBlank { "unknown" },
                        retriedWithEn = retriedWithEn,
                        gainApplied = gainApplied,
                        diagnostics = diag
                    )
                }
            }

            // Also reject non-Latin/non-Malayalam script even on forced language
            if (!isPlausibleEnglishOrMalayalam(text)) {
                val diag = SttDiagnostics(
                    sttRaw = text,
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "non-EN/ML script rejected",
                    whisperLang = reqLangLabel,
                    detectedLanguage = detectedLang,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Rejected Whisper foreign script: ${diag.toDebugSummary()}")
                return WhisperResult.RejectedLanguage(
                    rawText = text,
                    detectedLanguage = detectedLang.ifBlank { "unknown" },
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    diagnostics = diag
                )
            }

            if (isPromptEcho(text, promptToSend)) {
                val diag = SttDiagnostics(
                    sttRaw = text,
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "hallucination filter (prompt echo)",
                    whisperLang = reqLangLabel,
                    detectedLanguage = detectedLang,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Rejected Whisper prompt echo: ${diag.toDebugSummary()}")
                return WhisperResult.FilteredHallucination(text, diag)
            }

            if (isKnownHallucination(text)) {
                val diag = SttDiagnostics(
                    sttRaw = text,
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "hallucination filter",
                    whisperLang = reqLangLabel,
                    detectedLanguage = detectedLang,
                    retriedWithEn = retriedWithEn,
                    gainApplied = gainApplied,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Rejected Whisper hallucination: ${diag.toDebugSummary()}")
                return WhisperResult.FilteredHallucination(text, diag)
            }

            val resolvedLang = when {
                detectedLang == "ml" || BilingualTextSplitter.containsMalayalam(text) -> "ml"
                whisperLangHint == "ml" -> "ml"
                else -> "en"
            }
            val effectiveLocale = if (resolvedLang == "ml") "ml-IN" else fallbackLocale
            val diag = SttDiagnostics(
                sttRaw = text,
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = "accepted",
                whisperLang = reqLangLabel,
                detectedLanguage = detectedLang.ifBlank { resolvedLang },
                retriedWithEn = retriedWithEn,
                gainApplied = gainApplied,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            Log.i(TAG, "Whisper accepted: ${diag.toDebugSummary()}")
            return WhisperResult.Transcript(
                text = text,
                whisperLangHint = whisperLangHint ?: resolvedLang,
                detectedLanguage = detectedLang.ifBlank { resolvedLang },
                retriedWithEn = retriedWithEn,
                gainApplied = gainApplied,
                fallbackLocale = effectiveLocale,
                meanRms = meanRms,
                durationMs = durationMs,
                diagnostics = diag
            )
        }
    }

    private fun normalizeWhisperLanguage(raw: String): String {
        val low = raw.lowercase(Locale.ROOT).trim()
        return when (low) {
            "en", "english" -> "en"
            "ml", "malayalam" -> "ml"
            else -> low
        }
    }

    private fun isPlausibleEnglishOrMalayalam(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (!BilingualTextSplitter.isLatinOrMalayalamScriptOnly(trimmed)) return false
        // Reject heavy Romance/European diacritic hallucinations (e.g. "ho com'è il C-A") when clearly non-EN/ML
        val hasMalayalam = BilingualTextSplitter.containsMalayalam(trimmed)
        if (!hasMalayalam) {
            val accentedLetters = trimmed.count { it in '\u00C0'..'\u024F' }
            if (accentedLetters >= 1 && trimmed.split(Regex("\\s+")).size <= 6) {
                return false
            }
        }
        return true
    }

    internal fun isPromptEcho(raw: String, promptSent: String): Boolean {
        val norm = normalizeForFilter(raw)
        if (norm.isEmpty()) return false
        if (promptSent.isNotBlank()) {
            val promptNorm = normalizeForFilter(promptSent)
            if (norm == promptNorm) return true
            val dynamicPromptWords = promptNorm.split(' ').filter { it.isNotBlank() }.toSet()
            val words = norm.split(' ').filter { it.isNotBlank() }
            if (words.size >= 3 && dynamicPromptWords.isNotEmpty()) {
                val overlap = words.count { dynamicPromptWords.contains(it) }
                if (overlap.toDouble() / words.size.toDouble() >= PROMPT_ECHO_OVERLAP_RATIO) {
                    return true
                }
            }
            return false
        }
        return norm == LEGACY_PROMPT_ECHO_NORM
    }

    private fun isKnownHallucination(raw: String): Boolean {
        val norm = normalizeForFilter(raw)
        if (norm.isEmpty()) return true
        if (norm.length <= 1 && !norm[0].isLetterOrDigit()) return true
        return HALLUCINATION_EXACT.contains(norm) ||
            HALLUCINATION_SUBSTRINGS.any { norm.contains(it) }
    }

    private fun normalizeForFilter(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?;:'\"()\\[\\]{}_\\-…]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun writeWavFile(
        outFile: File,
        pcmData: ByteArray,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataLen = pcmData.size
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLen)
        }.array()

        FileOutputStream(outFile).use { fos ->
            fos.write(header)
            fos.write(pcmData)
        }
    }

    companion object {
        private const val TAG = "GroqWhisperSTT"
        private const val GROQ_TRANSCRIPTIONS_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val WHISPER_MODEL = AiModelConfig.WHISPER_STT_MODEL

        private const val SAMPLE_RATE_HZ = ContinuousListener.SAMPLE_RATE_HZ
        private const val CHANNELS = ContinuousListener.CHANNELS
        private const val BITS_PER_SAMPLE = ContinuousListener.BITS_PER_SAMPLE

        private const val PROMPT_ECHO_OVERLAP_RATIO = 0.60
        private const val CLEAN_PROMPT_FLOOR_MULTIPLIER = 6.0
        private const val LEGACY_PROMPT_ECHO_NORM = "open chrome open whatsapp stop"

        fun buildWavBytes(
            pcmData: ByteArray,
            sampleRate: Int = SAMPLE_RATE_HZ,
            channels: Int = CHANNELS,
            bitsPerSample: Int = BITS_PER_SAMPLE
        ): ByteArray {
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = channels * bitsPerSample / 8
            val dataLen = pcmData.size
            val out = ByteArray(44 + dataLen)
            val header = ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + dataLen)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1)
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(byteRate)
            header.putShort(blockAlign.toShort())
            header.putShort(bitsPerSample.toShort())
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataLen)
            System.arraycopy(pcmData, 0, out, 44, dataLen)
            return out
        }

        private val HALLUCINATION_EXACT = setOf(
            "thank you", "thanks", "thank you for watching", "thanks for watching",
            "you", "bye", "bye bye", "okay", "ok", "hmm", "uh", "um", "oh",
            "subtitles", "music", "applause", "silence"
        )

        private val HALLUCINATION_SUBSTRINGS = listOf(
            "thank you for watching",
            "thanks for watching",
            "subscribe to my channel",
            "amara.org",
            "subtitles by",
            "captioned by",
            "please subscribe"
        )
    }
}
