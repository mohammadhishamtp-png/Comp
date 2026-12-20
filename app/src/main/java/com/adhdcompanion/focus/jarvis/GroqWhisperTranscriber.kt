package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

sealed interface WhisperResult {
    data class Transcript(val text: String) : WhisperResult
    data object NoSpeech : WhisperResult
    data object Cancelled : WhisperResult
    data class Error(val reason: String) : WhisperResult
}

/**
 * Zero-tick primary STT engine using Android [AudioRecord] (16kHz mono PCM)
 * + RMS voice-activity gate + 1200ms silence cutoff + Groq Whisper
 * (`whisper-large-v3-turbo`).
 * Supports Auto (English + Malayalam), Malayalam (`ml`), and English (`en`).
 *
 * Eliminates Android's SpeechRecognizer start/stop chime completely.
 * Temp WAV files are stored in `cacheDir` and deleted immediately after upload.
 */
class GroqWhisperTranscriber(
    context: Context,
    private val prefs: SecurePrefsManager
) {
    private val appContext = context.applicationContext
    private val cancelled = AtomicBoolean(false)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun isAvailable(): Boolean {
        return prefs.hasGroqApiKey() && hasMicPermission()
    }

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
            return@withContext WhisperResult.Error("No Groq API key configured.")
        }
        if (!hasMicPermission()) {
            return@withContext WhisperResult.Error("Microphone permission missing.")
        }

        cancelled.set(false)
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            return@withContext WhisperResult.Error("AudioRecord buffer unavailable.")
        }
        val bufferSize = maxOf(minBufBytes, SAMPLE_RATE_HZ / 5 * 2)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (t: Throwable) {
            return@withContext WhisperResult.Error("AudioRecord init failed: ${t.message}")
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return@withContext WhisperResult.Error("AudioRecord failed to initialize.")
        }

        val pcmOut = ByteArrayOutputStream()
        val readBuf = ShortArray(CHUNK_SAMPLES)
        var speechDetected = false
        var speechStartTime = 0L
        var lastVoiceTime = 0L
        val sessionStartTime = System.currentTimeMillis()

        try {
            recorder.startRecording()
            onListeningStateChanged(true)

            while (!cancelled.get()) {
                val readCount = recorder.read(readBuf, 0, readBuf.size)
                if (readCount <= 0) continue

                val rms = computeRms(readBuf, readCount)
                val now = System.currentTimeMillis()

                if (!speechDetected) {
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        speechDetected = true
                        speechStartTime = now
                        lastVoiceTime = now
                        onSpeechStarted()
                        writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    } else if (now - sessionStartTime >= IDLE_WAIT_TIMEOUT_MS) {
                        return@withContext WhisperResult.NoSpeech
                    }
                } else {
                    writeShortsLittleEndian(pcmOut, readBuf, readCount)
                    if (rms >= SPEECH_RMS_THRESHOLD) {
                        lastVoiceTime = now
                    }
                    val silenceElapsed = now - lastVoiceTime
                    val totalSpeechElapsed = now - speechStartTime
                    if (silenceElapsed >= SILENCE_CUTOFF_MS || totalSpeechElapsed >= MAX_UTTERANCE_MS) {
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            return@withContext WhisperResult.Error("Audio capture error: ${t.message}")
        } finally {
            onListeningStateChanged(false)
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder.release() }
        }

        if (cancelled.get()) return@withContext WhisperResult.Cancelled
        val pcmBytes = pcmOut.toByteArray()
        if (!speechDetected || pcmBytes.size < MIN_SPEECH_BYTES) {
            return@withContext WhisperResult.NoSpeech
        }

        val tempWav = File(appContext.cacheDir, "kairos_whisper_${System.currentTimeMillis()}.wav")
        return@withContext try {
            writeWavFile(tempWav, pcmBytes, SAMPLE_RATE_HZ, CHANNELS, BITS_PER_SAMPLE)
            uploadToGroqWhisper(groqKey, tempWav)
        } catch (e: IOException) {
            WhisperResult.Error(e.message ?: "Whisper network error.")
        } catch (t: Throwable) {
            WhisperResult.Error(t.message ?: "Whisper transcription failed.")
        } finally {
            runCatching {
                if (tempWav.exists()) tempWav.delete()
            }
        }
    }

    private fun uploadToGroqWhisper(groqKey: String, wavFile: File): WhisperResult {
        val wavMediaType = "audio/wav".toMediaType()
        val languageParam = when (prefs.sttLanguageMode) {
            SecurePrefsManager.STT_LANG_ML -> "ml"
            SecurePrefsManager.STT_LANG_EN -> "en"
            else -> null // Auto mode: omit language field so Whisper detects English + Malayalam
        }

        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                wavFile.name,
                wavFile.asRequestBody(wavMediaType)
            )
            .addFormDataPart("model", WHISPER_MODEL)
            .addFormDataPart("temperature", "0")

        if (!languageParam.isNullOrBlank()) {
            builder.addFormDataPart("language", languageParam)
        } else {
            // Gentle bilingual prompt helps Whisper preserve Manglish/English + Malayalam script
            builder.addFormDataPart("prompt", "English and Malayalam voice commands for Kairos.")
        }

        val multipartBody = builder.build()

        val request = Request.Builder()
            .url(GROQ_TRANSCRIPTIONS_URL)
            .addHeader("Authorization", "Bearer $groqKey")
            .post(multipartBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return WhisperResult.Error("Whisper HTTP ${response.code}")
            }
            val text = runCatching {
                JsonParser.parseString(rawBody).asJsonObject.get("text")?.asString?.trim().orEmpty()
            }.getOrDefault("")
            return if (text.isNotBlank()) {
                WhisperResult.Transcript(text)
            } else {
                WhisperResult.NoSpeech
            }
        }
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

    companion object {
        private const val GROQ_TRANSCRIPTIONS_URL = "https://api.groq.com/openai/v1/audio/transcriptions"
        const val WHISPER_MODEL = "whisper-large-v3-turbo"

        private const val SAMPLE_RATE_HZ = 16_000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val CHUNK_SAMPLES = 1_600 // 100ms chunks
        private const val SPEECH_RMS_THRESHOLD = 950.0
        private const val SILENCE_CUTOFF_MS = 1_200L
        private const val IDLE_WAIT_TIMEOUT_MS = 12_000L
        private const val MAX_UTTERANCE_MS = 15_000L
        private const val MIN_SPEECH_BYTES = SAMPLE_RATE_HZ * 2 / 4 // >= 250ms audio
    }
}
