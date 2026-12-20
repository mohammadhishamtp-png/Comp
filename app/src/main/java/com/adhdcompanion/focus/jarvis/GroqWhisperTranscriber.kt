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

sealed interface WhisperResult {
    data class Transcript(
        val text: String,
        val whisperLangHint: String?,
        val fallbackLocale: String,
        val meanRms: Double,
        val durationMs: Long
    ) : WhisperResult

    data class FilteredHallucination(val rawText: String) : WhisperResult
    data object NoSpeech : WhisperResult
    data object Cancelled : WhisperResult
    data class Error(val reason: String) : WhisperResult
}

/**
 * Zero-tick primary STT engine using Android [AudioRecord] (16kHz mono 16-bit PCM)
 * + 300ms circular pre-roll ring buffer (preserves first syllable, e.g. "open Chrome")
 * + RMS voice-activity gate + 1200ms silence cutoff + Groq Whisper (`whisper-large-v3-turbo`).
 *
 * Guarantees:
 * - Never mutes STREAM_MUSIC, ringer mode, or DND.
 * - Rejects known Whisper hallucination strings and very-low-RMS audio.
 * - Deletes temporary WAV files immediately in `finally`.
 * - Shares language mapping with SpeechRecognizer via [AiModelConfig.resolveSttLanguage].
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
        val groqKey = prefs.groqApiKey?.trim().orEmpty()
        if (groqKey.isEmpty()) {
            Log.w(TAG, "Whisper unavailable: no Groq API key configured.")
            return@withContext WhisperResult.Error("No Groq API key configured.")
        }
        if (!hasMicPermission()) {
            Log.w(TAG, "Whisper unavailable: RECORD_AUDIO permission missing.")
            return@withContext WhisperResult.Error("Microphone permission missing.")
        }

        val langSpec = AiModelConfig.resolveSttLanguage(prefs.sttLanguageMode)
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
            return@withContext WhisperResult.Error("AudioRecord buffer unavailable.")
        }
        val bufferSize = maxOf(minBufBytes, SAMPLE_RATE_HZ / 5 * 2)

        audioManager?.let { am ->
            val musicVol = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            Log.i(TAG, "Starting AudioRecord mode=${am.mode} musicActive=${am.isMusicActive} musicVol=$musicVol whisperLang=${langSpec.whisperLanguageParam ?: "auto"} fallback=${langSpec.fallbackLocale}")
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
            return@withContext WhisperResult.Error("AudioRecord init failed: ${t.message}")
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            isStartingOrRecording = false
            Log.e(TAG, "AudioRecord state not initialized: ${recorder.state}")
            runCatching { recorder.release() }
            return@withContext WhisperResult.Error("AudioRecord failed to initialize.")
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
        val sessionStartTime = System.currentTimeMillis()

        try {
            recorder.startRecording()
            onListeningStateChanged(true)

            while (!cancelled.get()) {
                val readCount = recorder.read(readBuf, 0, readBuf.size)
                if (readCount < 0) {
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
                        Log.i(TAG, "VAD triggered rms=${rms.toInt()} preRollSamples=${preRoll.size()}")
                        onSpeechStarted()
                        val preRollSnap = preRoll.drainToArray()
                        writeShortsLittleEndian(pcmOut, preRollSnap, preRollSnap.size)
                        writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    } else {
                        preRoll.write(readBuf, readCount)
                        if (now - sessionStartTime >= IDLE_WAIT_TIMEOUT_MS) {
                            Log.d(TAG, "VAD idle timeout ${IDLE_WAIT_TIMEOUT_MS}ms (peakRms=${peakRms.toInt()})")
                            return@withContext WhisperResult.NoSpeech
                        }
                    }
                } else {
                    writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    if (rms >= SPEECH_RMS_THRESHOLD * 0.75) {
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
            return@withContext WhisperResult.Error("Audio capture error: ${t.message}")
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

        if (cancelled.get()) {
            Log.d(TAG, "Whisper capture cancelled.")
            return@withContext WhisperResult.Cancelled
        }

        val pcmBytes = pcmOut.toByteArray()
        val meanRms = if (activeChunkCount > 0) activeRmsSum / activeChunkCount else 0.0
        val durationMs = (pcmBytes.size.toLong() * 1000L) / (SAMPLE_RATE_HZ * BYTES_PER_SAMPLE)

        if (!speechDetected || pcmBytes.size < MIN_SPEECH_BYTES || meanRms < MIN_MEAN_RMS_FLOOR) {
            Log.d(TAG, "Dropped empty/low-RMS audio (detected=$speechDetected bytes=${pcmBytes.size} meanRms=${meanRms.toInt()} dur=${durationMs}ms)")
            return@withContext WhisperResult.NoSpeech
        }

        val tempWav = File(appContext.cacheDir, "kairos_whisper_${System.currentTimeMillis()}.wav")
        return@withContext try {
            writeWavFile(tempWav, pcmBytes, SAMPLE_RATE_HZ, CHANNELS, BITS_PER_SAMPLE)
            Log.i(TAG, "Uploading WAV bytes=${tempWav.length()} dur=${durationMs}ms meanRms=${meanRms.toInt()} lang=${langSpec.whisperLanguageParam ?: "auto"}")
            uploadToGroqWhisper(groqKey, tempWav, langSpec.whisperLanguageParam, langSpec.fallbackLocale, meanRms, durationMs)
        } catch (e: IOException) {
            Log.w(TAG, "Whisper IO error: ${e.message}")
            WhisperResult.Error(e.message ?: "Whisper network error.")
        } catch (t: Throwable) {
            Log.w(TAG, "Whisper transcription error: ${t.message}")
            WhisperResult.Error(t.message ?: "Whisper transcription failed.")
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
        meanRms: Double,
        durationMs: Long
    ): WhisperResult {
        val wavMediaType = "audio/wav".toMediaType()
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", wavFile.name, wavFile.asRequestBody(wavMediaType))
            .addFormDataPart("model", WHISPER_MODEL)
            .addFormDataPart("temperature", "0")
            .addFormDataPart("prompt", COMMAND_VOCAB_BIAS_PROMPT)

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
                val safeErr = rawBody.replace(groqKey, "[REDACTED]").take(300)
                Log.w(TAG, "Whisper HTTP ${response.code} error=$safeErr")
                return WhisperResult.Error("Whisper HTTP ${response.code}")
            }
            val text = runCatching {
                JsonParser.parseString(rawBody).asJsonObject.get("text")?.asString?.trim().orEmpty()
            }.onFailure { err ->
                Log.w(TAG, "Whisper JSON parse error: ${err.message}")
            }.getOrDefault("")

            if (text.isBlank()) {
                Log.w(TAG, "Whisper HTTP ${response.code} returned empty transcript.")
                return WhisperResult.NoSpeech
            }
            if (isKnownHallucination(text)) {
                Log.w(TAG, "Rejected Whisper hallucination: \"$text\"")
                return WhisperResult.FilteredHallucination(text)
            }
            Log.i(TAG, "Whisper raw STT transcript: \"$text\" (lang=${whisperLangHint ?: "auto"})")
            return WhisperResult.Transcript(
                text = text,
                whisperLangHint = whisperLangHint,
                fallbackLocale = fallbackLocale,
                meanRms = meanRms,
                durationMs = durationMs
            )
        }
    }

    private fun isKnownHallucination(raw: String): Boolean {
        val norm = raw.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?;:'\"()\\[\\]{}_\\-…]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (norm.isEmpty()) return true
        if (norm.length <= 1 && !norm[0].isLetterOrDigit()) return true
        return HALLUCINATION_EXACT.contains(norm) ||
            HALLUCINATION_SUBSTRINGS.any { norm.contains(it) }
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
        private const val SPEECH_RMS_THRESHOLD = 620.0
        private const val MIN_MEAN_RMS_FLOOR = 420.0
        private const val SILENCE_CUTOFF_MS = 1_200L
        private const val IDLE_WAIT_TIMEOUT_MS = 12_000L
        private const val MAX_UTTERANCE_MS = 15_000L
        private const val MIN_SPEECH_BYTES = SAMPLE_RATE_HZ * BYTES_PER_SAMPLE / 4 // >= 250ms

        private const val COMMAND_VOCAB_BIAS_PROMPT =
            "Open Chrome, WhatsApp, YouTube, Camera, Settings, Termux, Messages, Gmail, Maps. " +
                "Stop, lock device, silent mode on, silent mode off, call, send message, voice note. " +
                "തുറക്കൂ, നിർത്തൂ, അയയ്ക്കുക, ലോക്ക്, Chrome thurakku, open cheyyu, nirthu."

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
