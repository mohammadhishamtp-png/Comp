package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class SttDiagnostics(
    val sttRaw: String,
    val durationMs: Long,
    val peakRms: Double,
    val meanRms: Double,
    val rmsGateThreshold: Double,
    val gateReason: String,
    val whisperLang: String = "auto",
    val promptUsed: String = ""
) {
    fun toDebugSummary(): String {
        val rawDisplay = if (sttRaw.isBlank()) "<empty>" else sttRaw.replace('\n', ' ').trim().take(60)
        val promptDisplay = if (promptUsed.isBlank()) "<none>" else promptUsed
        return "STT raw=\"$rawDisplay\" | lang=$whisperLang | prompt=\"$promptDisplay\" | " +
            "dur=${durationMs}ms | peakRms=${peakRms.toInt()} | " +
            "gate=${rmsGateThreshold.toInt()} | meanRms=${meanRms.toInt()} | $gateReason"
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

    data class Cancelled(
        val diagnostics: SttDiagnostics
    ) : WhisperResult

    data class Error(
        val reason: String,
        val diagnostics: SttDiagnostics
    ) : WhisperResult
}

/**
 * Zero-tick primary STT engine using Android [AudioRecord] (16kHz mono 16-bit PCM)
 * + 300ms circular pre-roll ring buffer (preserves first syllable, e.g. "open Chrome")
 * + tablet-tuned RMS voice-activity gate + 1200ms silence cutoff + Groq Whisper (`whisper-large-v3-turbo`).
 *
 * Guarantees:
 * - Short English-only prompt (`"Open Chrome. Open WhatsApp. Stop."`) sent ONLY when language mode is English.
 * - Auto and Malayalam modes send NO prompt.
 * - Echo detection filters transcripts that equal a prompt phrase or have >= 60% words from the prompt.
 * - Verifies `recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING` immediately after `startRecording()`.
 * - Reports full [SttDiagnostics] (including exact Whisper language and prompt used) on every exit path.
 * - Deletes temporary WAV files immediately in `finally`.
 */
class GroqWhisperTranscriber(
    context: Context,
    private val prefs: SecurePrefsManager
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val cancelled = AtomicBoolean(false)

    @Volatile
    var isStartingOrRecording: Boolean = false
        private set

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

    fun cancel() {
        cancelled.set(true)
    }

    @SuppressLint("MissingPermission")
    suspend fun listenAndTranscribe(
        onSpeechStarted: () -> Unit = {},
        onListeningStateChanged: (Boolean) -> Unit = {}
    ): WhisperResult = withContext(Dispatchers.IO) {
        val langSpec = AiModelConfig.resolveSttLanguage(prefs.sttLanguageMode)
        val reqLangLabel = langSpec.whisperLanguageParam ?: "auto"
        val promptToSend = if (langSpec.mode == "en") COMMAND_VOCAB_BIAS_PROMPT else ""

        val groqKey = prefs.groqApiKey?.trim().orEmpty()
        if (groqKey.isEmpty()) {
            Log.w(TAG, "Whisper unavailable: no Groq API key configured.")
            val diag = SttDiagnostics("", 0L, 0.0, 0.0, SPEECH_RMS_THRESHOLD, "no Groq API key", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("No Groq API key configured.", diag)
        }
        if (!hasMicPermission()) {
            Log.w(TAG, "Whisper unavailable: RECORD_AUDIO permission missing.")
            val diag = SttDiagnostics("", 0L, 0.0, 0.0, SPEECH_RMS_THRESHOLD, "RECORD_AUDIO missing", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("Microphone permission missing.", diag)
        }

        cancelled.set(false)
        isStartingOrRecording = true

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            isStartingOrRecording = false
            Log.e(TAG, "AudioRecord.getMinBufferSize returned $minBufBytes")
            val diag = SttDiagnostics("", 0L, 0.0, 0.0, SPEECH_RMS_THRESHOLD, "AudioRecord buffer=$minBufBytes", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("AudioRecord buffer unavailable.", diag)
        }
        val bufferSize = maxOf(minBufBytes, SAMPLE_RATE_HZ / 5 * 2)

        audioManager?.let { am ->
            val musicVol = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            Log.i(
                TAG,
                "Starting AudioRecord mode=${am.mode} musicActive=${am.isMusicActive} musicVol=$musicVol " +
                    "gate=${SPEECH_RMS_THRESHOLD.toInt()} floor=${MIN_MEAN_RMS_FLOOR.toInt()} " +
                    "whisperLang=$reqLangLabel prompt=\"${promptToSend.ifBlank { "<none>" }}\" fallback=${langSpec.fallbackLocale}"
            )
        }

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (t: Throwable) {
            isStartingOrRecording = false
            Log.e(TAG, "AudioRecord init failed: ${t.message}")
            val diag = SttDiagnostics("", 0L, 0.0, 0.0, SPEECH_RMS_THRESHOLD, "AudioRecord init failed", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("AudioRecord init failed: ${t.message}", diag)
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            isStartingOrRecording = false
            Log.e(TAG, "AudioRecord state not initialized: ${recorder.state}")
            runCatching { recorder.release() }
            val diag = SttDiagnostics("", 0L, 0.0, 0.0, SPEECH_RMS_THRESHOLD, "AudioRecord uninitialized (${recorder.state})", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("AudioRecord failed to initialize.", diag)
        }

        // 300ms pre-roll circular buffer preserves initial consonant/syllable before VAD trips
        val preRoll = ShortRingBuffer(PRE_ROLL_SAMPLES)
        val pcmOut = ByteArrayOutputStream()
        val readBuf = ShortArray(CHUNK_SAMPLES)
        var speechDetected = false
        var speechStartTime = 0L
        var lastVoiceTime = 0L
        var peakRms = 0.0
        var activeRmsSum = 0.0
        var activeChunkCount = 0
        var readErrorCode = 0
        val sessionStartTime = System.currentTimeMillis()

        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                Thread.sleep(80L)
            }
            val recState = recorder.recordingState
            Log.i(TAG, "AudioRecord.startRecording() recordingState=$recState (expected=${AudioRecord.RECORDSTATE_RECORDING})")
            if (recState != AudioRecord.RECORDSTATE_RECORDING) {
                val diag = SttDiagnostics(
                    sttRaw = "",
                    durationMs = System.currentTimeMillis() - sessionStartTime,
                    peakRms = 0.0,
                    meanRms = 0.0,
                    rmsGateThreshold = SPEECH_RMS_THRESHOLD,
                    gateReason = "AudioRecord not recording (state=$recState, mic busy?)",
                    whisperLang = reqLangLabel,
                    promptUsed = promptToSend
                )
                return@withContext WhisperResult.Error("AudioRecord not recording (state=$recState).", diag)
            }

            onListeningStateChanged(true)

            while (!cancelled.get()) {
                val readCount = recorder.read(readBuf, 0, readBuf.size)
                if (readCount < 0) {
                    readErrorCode = readCount
                    Log.w(TAG, "AudioRecord.read error code=$readCount")
                    break
                }
                if (readCount == 0) continue

                val rms = computeRms(readBuf, readCount)
                if (rms > peakRms) peakRms = rms
                val now = System.currentTimeMillis()

                if (!speechDetected) {
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        speechDetected = true
                        speechStartTime = now
                        lastVoiceTime = now
                        activeRmsSum += rms
                        activeChunkCount++
                        Log.i(TAG, "VAD triggered rms=${rms.toInt()} gate=${SPEECH_RMS_THRESHOLD.toInt()} preRollSamples=${preRoll.size()}")
                        onSpeechStarted()
                        val preRollSnap = preRoll.drainToArray()
                        writeShortsLittleEndian(pcmOut, preRollSnap, preRollSnap.size)
                        writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    } else {
                        preRoll.write(readBuf, readCount)
                        if (now - sessionStartTime >= IDLE_WAIT_TIMEOUT_MS) {
                            val idleDur = now - sessionStartTime
                            Log.d(TAG, "VAD idle timeout ${idleDur}ms (peakRms=${peakRms.toInt()} < gate=${SPEECH_RMS_THRESHOLD.toInt()})")
                            val diag = SttDiagnostics(
                                sttRaw = "",
                                durationMs = idleDur,
                                peakRms = peakRms,
                                meanRms = 0.0,
                                rmsGateThreshold = SPEECH_RMS_THRESHOLD,
                                gateReason = "too quiet (idle timeout)",
                                whisperLang = reqLangLabel,
                                promptUsed = promptToSend
                            )
                            return@withContext WhisperResult.NoSpeech(diag)
                        }
                    }
                } else {
                    writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    if (rms >= SPEECH_RMS_THRESHOLD * 0.70) {
                        activeRmsSum += rms
                        activeChunkCount++
                    }
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        lastVoiceTime = now
                    }
                    val silenceElapsed = now - lastVoiceTime
                    val totalSpeechElapsed = now - speechStartTime
                    if (silenceElapsed >= SILENCE_CUTOFF_MS || totalSpeechElapsed >= MAX_UTTERANCE_MS) {
                        Log.i(TAG, "VAD cutoff silence=${silenceElapsed}ms total=${totalSpeechElapsed}ms peakRms=${peakRms.toInt()}")
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Audio capture error: ${t.message}")
            val diag = SttDiagnostics(
                sttRaw = "",
                durationMs = System.currentTimeMillis() - sessionStartTime,
                peakRms = peakRms,
                meanRms = if (activeChunkCount > 0) activeRmsSum / activeChunkCount else 0.0,
                rmsGateThreshold = SPEECH_RMS_THRESHOLD,
                gateReason = "AudioRecord capture error: ${t.message}",
                whisperLang = reqLangLabel,
                promptUsed = promptToSend
            )
            return@withContext WhisperResult.Error("Audio capture error: ${t.message}", diag)
        } finally {
            isStartingOrRecording = false
            onListeningStateChanged(false)
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder.release() }
        }

        val pcmBytes = pcmOut.toByteArray()
        val meanRms = if (activeChunkCount > 0) activeRmsSum / activeChunkCount else 0.0
        val durationMs = (pcmBytes.size.toLong() * 1000L) / (SAMPLE_RATE_HZ * BYTES_PER_SAMPLE)

        if (cancelled.get()) {
            Log.d(TAG, "Whisper capture cancelled (dur=${durationMs}ms peakRms=${peakRms.toInt()}).")
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "cancelled", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Cancelled(diag)
        }

        if (readErrorCode < 0 && pcmBytes.size < MIN_SPEECH_BYTES) {
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "AudioRecord.read error $readErrorCode", reqLangLabel, promptToSend)
            return@withContext WhisperResult.Error("AudioRecord read error $readErrorCode.", diag)
        }

        if (!speechDetected) {
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "too quiet", reqLangLabel, promptToSend)
            Log.d(TAG, "Rejected audio: ${diag.toDebugSummary()}")
            return@withContext WhisperResult.NoSpeech(diag)
        }

        if (pcmBytes.size < MIN_SPEECH_BYTES) {
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "too short (${durationMs}ms < 250ms)", reqLangLabel, promptToSend)
            Log.d(TAG, "Rejected audio: ${diag.toDebugSummary()}")
            return@withContext WhisperResult.NoSpeech(diag)
        }

        if (meanRms < MIN_MEAN_RMS_FLOOR) {
            val diag = SttDiagnostics(
                "",
                durationMs,
                peakRms,
                meanRms,
                SPEECH_RMS_THRESHOLD,
                "too quiet (meanRms=${meanRms.toInt()} < floor=${MIN_MEAN_RMS_FLOOR.toInt()})",
                reqLangLabel,
                promptToSend
            )
            Log.d(TAG, "Rejected audio: ${diag.toDebugSummary()}")
            return@withContext WhisperResult.NoSpeech(diag)
        }

        val tempWav = File(appContext.cacheDir, "kairos_whisper_${System.currentTimeMillis()}.wav")
        return@withContext try {
            writeWavFile(tempWav, pcmBytes, SAMPLE_RATE_HZ, CHANNELS, BITS_PER_SAMPLE)
            Log.i(
                TAG,
                "Whisper request -> bytes=${tempWav.length()} dur=${durationMs}ms peakRms=${peakRms.toInt()} " +
                    "meanRms=${meanRms.toInt()} lang=$reqLangLabel prompt=\"${promptToSend.ifBlank { "<none>" }}\""
            )
            uploadToGroqWhisper(
                groqKey = groqKey,
                wavFile = tempWav,
                whisperLangHint = langSpec.whisperLanguageParam,
                fallbackLocale = langSpec.fallbackLocale,
                promptToSend = promptToSend,
                peakRms = peakRms,
                meanRms = meanRms,
                durationMs = durationMs
            )
        } catch (e: IOException) {
            Log.w(TAG, "Whisper IO error: ${e.message}")
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "HTTP/IO error: ${e.message?.take(60)}", reqLangLabel, promptToSend)
            WhisperResult.Error(e.message ?: "Whisper network error.", diag)
        } catch (t: Throwable) {
            Log.w(TAG, "Whisper transcription error: ${t.message}")
            val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "error: ${t.message?.take(60)}", reqLangLabel, promptToSend)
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
            if (!response.isSuccessful) {
                val safeErr = rawBody.replace(groqKey, "[REDACTED]").take(160)
                Log.w(TAG, "Whisper HTTP ${response.code} error=$safeErr")
                val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "HTTP error ${response.code}", reqLangLabel, promptToSend)
                return WhisperResult.Error("Whisper HTTP ${response.code}", diag)
            }
            val text = runCatching {
                JsonParser.parseString(rawBody).asJsonObject.get("text")?.asString?.trim().orEmpty()
            }.onFailure { err ->
                Log.w(TAG, "Whisper JSON parse error: ${err.message}")
            }.getOrDefault("")

            if (text.isBlank()) {
                val diag = SttDiagnostics("", durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "empty transcript", reqLangLabel, promptToSend)
                Log.w(TAG, "Whisper HTTP ${response.code} returned empty transcript: ${diag.toDebugSummary()}")
                return WhisperResult.NoSpeech(diag)
            }
            if (isPromptEcho(text, promptToSend)) {
                val diag = SttDiagnostics(text, durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "hallucination filter (prompt echo)", reqLangLabel, promptToSend)
                Log.w(TAG, "Rejected Whisper prompt echo: ${diag.toDebugSummary()}")
                return WhisperResult.FilteredHallucination(text, diag)
            }
            if (isKnownHallucination(text)) {
                val diag = SttDiagnostics(text, durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "hallucination filter", reqLangLabel, promptToSend)
                Log.w(TAG, "Rejected Whisper hallucination: ${diag.toDebugSummary()}")
                return WhisperResult.FilteredHallucination(text, diag)
            }
            val diag = SttDiagnostics(text, durationMs, peakRms, meanRms, SPEECH_RMS_THRESHOLD, "accepted", reqLangLabel, promptToSend)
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
     * Echo detection against the sent prompt:
     * Returns true if the normalized transcript (lowercased, punctuation stripped) equals
     * one of the prompt phrases OR has >= 60% of its words contained in the prompt text.
     * Only active when a prompt was actually sent (English mode).
     */
    internal fun isPromptEcho(raw: String, promptSent: String): Boolean {
        if (promptSent.isBlank()) return false
        val norm = normalizeForFilter(raw)
        if (norm.isEmpty()) return false
        if (PROMPT_PHRASES.contains(norm)) return true
        val words = norm.split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return false
        val overlap = words.count { PROMPT_WORDS.contains(it) }
        return overlap.toDouble() / words.size.toDouble() >= PROMPT_ECHO_OVERLAP_RATIO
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

    private fun computeRms(samples: ShortArray, count: Int): Double {
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = samples[i].toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / count.coerceAtLeast(1))
    }

    private fun writeShortsLittleEndian(out: ByteArrayOutputStream, samples: ShortArray, count: Int) {
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        out.write(bytes)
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

    /** Fixed-capacity ring buffer keeping the last ~300ms of PCM audio before VAD triggers. */
    private class ShortRingBuffer(private val capacity: Int) {
        private val data = ShortArray(capacity)
        private var writeIdx = 0
        private var count = 0

        fun write(src: ShortArray, len: Int) {
            for (i in 0 until len) {
                data[writeIdx] = src[i]
                writeIdx = (writeIdx + 1) % capacity
                if (count < capacity) count++
            }
        }

        fun size(): Int = count

        fun drainToArray(): ShortArray {
            val out = ShortArray(count)
            val start = (writeIdx - count + capacity) % capacity
            for (i in 0 until count) {
                out[i] = data[(start + i) % capacity]
            }
            writeIdx = 0
            count = 0
            return out
        }
    }

    companion object {
        private const val TAG = "GroqWhisperSTT"
        private const val GROQ_TRANSCRIPTIONS_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val WHISPER_MODEL = AiModelConfig.WHISPER_STT_MODEL

        private const val SAMPLE_RATE_HZ = 16_000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val BYTES_PER_SAMPLE = 2
        private const val CHUNK_SAMPLES = 1_600 // 100ms chunks
        private const val PRE_ROLL_MS = 300
        private const val PRE_ROLL_SAMPLES = SAMPLE_RATE_HZ * PRE_ROLL_MS / 1000 // 4800 samples
        const val SPEECH_RMS_THRESHOLD = 350.0
        const val MIN_MEAN_RMS_FLOOR = 220.0
        private const val SILENCE_CUTOFF_MS = 1_200L
        private const val IDLE_WAIT_TIMEOUT_MS = 12_000L
        private const val MAX_UTTERANCE_MS = 15_000L
        private const val MIN_SPEECH_BYTES = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE / 4 // >= 250ms

        private const val COMMAND_VOCAB_BIAS_PROMPT = "Open Chrome. Open WhatsApp. Stop."
        private const val PROMPT_ECHO_OVERLAP_RATIO = 0.60
        private val PROMPT_PHRASES = setOf("open chrome", "open whatsapp", "stop")
        private val PROMPT_WORDS = setOf("open", "chrome", "whatsapp", "stop")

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
