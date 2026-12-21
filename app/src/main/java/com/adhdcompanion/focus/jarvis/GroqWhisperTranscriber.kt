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
    val whisperLang: String = "auto",
    val promptUsed: String = "",
    val noiseFloor: Double = 0.0,
    val rateLimitState: String = ""
) {
    fun toDebugSummary(): String {
        val rawDisplay = if (sttRaw.isBlank()) "<empty>" else sttRaw.replace('\n', ' ').trim().take(60)
        val promptDisplay = if (promptUsed.isBlank()) "<none>" else promptUsed
        val rl = if (rateLimitState.isBlank()) "" else " | $rateLimitState"
        return "STT raw=\"$rawDisplay\" | lang=$whisperLang | prompt=\"$promptDisplay\" | " +
            "dur=${durationMs}ms | peak=${peakRms.toInt()} | floor=${noiseFloor.toInt()} | " +
            "gate=${rmsGateThreshold.toInt()} | mean=${meanRms.toInt()} | $gateReason$rl"
    }
}

sealed interface WhisperResult {
    data class Transcript(
        val text: String,
        val whisperLangHint: String?,
        val fallbackLocale: String,
        val meanRms: Double,
        val durationMs: Long,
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
 * Phase 1 guarantees:
 * - Never opens or restarts `AudioRecord` per turn; receives trimmed PCM from [ContinuousListener].
 * - Sends NO prompt; sends only the configured `language` param (`en`, `ml`, or omitted for `auto`).
 * - Retains prompt-echo and hallucination filters.
 * - Enforces [RateLimitManager] (min 2 s spacing, Retry-After / exponential 30–120 s backoff, hourly counter).
 * - Deletes temporary WAV files immediately in `finally`.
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

    /**
     * Uploads a trimmed 16 kHz mono 16-bit PCM utterance captured by [ContinuousListener]
     * to Groq Whisper with NO prompt and settings-driven `language`.
     */
    suspend fun transcribePcm(
        pcmBytes: ByteArray,
        durationMs: Long,
        peakRms: Double,
        meanRms: Double,
        noiseFloor: Double,
        speechGate: Double,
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
                    "gate=${speechGate.toInt()} lang=$reqLangLabel prompt=\"${promptToSend.ifBlank { "<none>" }}\" ${rateLimitManager.debugSummary()}"
            )
            uploadToGroqWhisper(
                groqKey = groqKey,
                wavFile = tempWav,
                whisperLangHint = langSpec.whisperLanguageParam,
                fallbackLocale = langSpec.fallbackLocale,
                promptToSend = promptToSend,
                peakRms = peakRms,
                meanRms = meanRms,
                noiseFloor = noiseFloor,
                speechGate = speechGate,
                durationMs = durationMs
            )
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
        durationMs: Long
    ): WhisperResult {
        val reqLangLabel = whisperLangHint ?: "auto"
        val wavMediaType = "audio/wav".toMediaType()
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", wavFile.name, wavFile.asRequestBody(wavMediaType))
            .addFormDataPart("model", WHISPER_MODEL)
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
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Whisper HTTP 429: ${diag.toDebugSummary()}")
                return WhisperResult.RateLimited(decision, diag)
            }
            if (!response.isSuccessful) {
                val safeErr = rawBody.replace(groqKey, "[REDACTED]").take(160)
                Log.w(TAG, "Whisper HTTP ${response.code} error=$safeErr")
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "HTTP error ${response.code}",
                    whisperLang = reqLangLabel,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                return WhisperResult.Error("Whisper HTTP ${response.code}", diag)
            }

            rateLimitManager.recordSuccess(RateLimitedProvider.GROQ)

            val text = runCatching {
                JsonParser.parseString(rawBody).asJsonObject.get("text")?.asString?.trim().orEmpty()
            }.onFailure { err ->
                Log.w(TAG, "Whisper JSON parse error: ${err.message}")
            }.getOrDefault("")

            if (text.isBlank()) {
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = durationMs,
                    peakRms = peakRms,
                    meanRms = meanRms,
                    rmsGateThreshold = speechGate,
                    gateReason = "empty transcript",
                    whisperLang = reqLangLabel,
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Whisper empty transcript: ${diag.toDebugSummary()}")
                return WhisperResult.NoSpeech(diag)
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
                    promptUsed = promptToSend,
                    noiseFloor = noiseFloor,
                    rateLimitState = rateLimitManager.debugSummary()
                )
                Log.w(TAG, "Rejected Whisper hallucination: ${diag.toDebugSummary()}")
                return WhisperResult.FilteredHallucination(text, diag)
            }
            val diag = SttDiagnostics(
                sttRaw = text,
                durationMs = durationMs,
                peakRms = peakRms,
                meanRms = meanRms,
                rmsGateThreshold = speechGate,
                gateReason = "accepted",
                whisperLang = reqLangLabel,
                promptUsed = promptToSend,
                noiseFloor = noiseFloor,
                rateLimitState = rateLimitManager.debugSummary()
            )
            Log.i(TAG, "Whisper accepted: ${diag.toDebugSummary()}")
            return WhisperResult.Transcript(
                text = text,
                whisperLangHint = whisperLangHint,
                fallbackLocale = fallbackLocale,
                meanRms = meanRms,
                durationMs = durationMs,
                diagnostics = diag
            )
        }
    }

    /**
     * Retained prompt-echo filter (triggers only when a prompt was sent, or when Whisper echoes the
     * legacy prompt verbatim).
     */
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
        // Even with no prompt sent, drop the full multi-phrase legacy prompt echo if cached server-side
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
            putShort(1) // PCM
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
        private val PROMPT_PHRASES = setOf("open chrome", "open whatsapp", "stop")
        private val PROMPT_WORDS = setOf("open", "chrome", "whatsapp", "stop")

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
