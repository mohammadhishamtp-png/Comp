package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VadState {
    STOPPED,
    LISTENING,
    SPEECH,
    TTS_HALF_DUPLEX,
    POST_TTS_COOLDOWN
}

data class VadTelemetry(
    val state: VadState = VadState.STOPPED,
    val noiseFloor: Double = 0.0,
    val speechGate: Double = ContinuousListener.MIN_SPEECH_GATE_RMS,
    val currentRms: Double = 0.0
)

sealed interface CapturedUtterance {
    data class Ready(
        val pcmBytes: ByteArray,
        val durationMs: Long,
        val peakRms: Double,
        val meanRms: Double,
        val noiseFloor: Double,
        val speechGate: Double,
        val speechFrameRatio: Double,
        val gainApplied: Double = 1.0
    ) : CapturedUtterance

    data class Rejected(
        val reason: String,
        val durationMs: Long,
        val peakRms: Double,
        val meanRms: Double,
        val noiseFloor: Double,
        val speechGate: Double,
        val speechFrameRatio: Double,
        val gainApplied: Double = 1.0
    ) : CapturedUtterance
}

/**
 * Single always-on `AudioRecord` (16 kHz mono 16-bit PCM, `AudioSource.VOICE_RECOGNITION`)
 * kept open for the lifetime of `JarvisForegroundService` — never stopped/restarted per turn.
 *
 * Phase 1b quiet-mic & barge-in calibration:
 * - Start gate = `max(120, floor * 5.0)` (3 consecutive 20 ms frames).
 * - Speech-frame threshold = `max(90, floor * 3.5)` with hysteresis (enter at gate, stay on
 *   until below speech-frame threshold).
 * - End of speech after `900 ms` below `max(floor * 1.8, 80)`.
 * - Minimum speech ratio = `20%` (measured against the speech-frame threshold).
 * - Minimum clip = `350 ms`. Noise-only rejection (`peak < floor * 4` or no silence end) kept.
 * - Software gain normalization: scales peak to ~0.3 of full scale (`max 12x`, never clips)
 *   before emitting PCM to Vosk / Groq / Gemini, and logs `gainApplied`.
 * - Attempts hardware `AutomaticGainControl` and logs explicit availability/enabled state.
 * - Barge-in ("Interrupt by voice", default OFF): measures playback-leak baseline during the
 *   first `400 ms` of each reply, never triggers within the first `800 ms`, and requires energy
 *   `> max(gate * 3.0, leakBaseline * 2.5)` for `600 ms` (30 consecutive 20 ms frames).
 */
class ContinuousListener(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null

    private val running = AtomicBoolean(false)
    private val isTtsSpeaking = AtomicBoolean(false)
    private val bargeInEnabled = AtomicBoolean(false)
    private val bargeInFiredForCurrentTts = AtomicBoolean(false)

    @Volatile
    private var ttsStartTimeMs: Long = 0L

    @Volatile
    private var postTtsCooldownUntilMs: Long = 0L

    private val _telemetry = MutableStateFlow(VadTelemetry())
    val telemetry: StateFlow<VadTelemetry> = _telemetry.asStateFlow()

    fun isRunning(): Boolean = running.get()

    fun setBargeInByVoiceEnabled(enabled: Boolean) {
        bargeInEnabled.set(enabled)
        Log.i(TAG, "Interrupt by voice (barge-in) enabled=$enabled")
    }

    fun isInCaptureOrCooldown(): Boolean {
        return _telemetry.value.state == VadState.SPEECH ||
            isTtsSpeaking.get() ||
            System.currentTimeMillis() < postTtsCooldownUntilMs
    }

    fun setTtsPlaying(playing: Boolean, postCooldownMs: Long = POST_TTS_COOLDOWN_MS) {
        val wasPlaying = isTtsSpeaking.getAndSet(playing)
        if (playing) {
            ttsStartTimeMs = System.currentTimeMillis()
            bargeInFiredForCurrentTts.set(false)
        } else if (wasPlaying) {
            postTtsCooldownUntilMs = System.currentTimeMillis() + postCooldownMs
        }
    }

    fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun start(
        onUtterance: (CapturedUtterance) -> Unit,
        onBargeIn: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!running.compareAndSet(false, true)) return
        if (!hasMicPermission()) {
            running.set(false)
            onError("RECORD_AUDIO permission missing")
            return
        }

        captureJob = scope.launch {
            val minBufBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufBytes <= 0) {
                running.set(false)
                onError("AudioRecord.getMinBufferSize failed ($minBufBytes)")
                return@launch
            }
            val bufferSize = maxOf(minBufBytes * 2, SAMPLE_RATE_HZ * BYTES_PER_SAMPLE)

            val recorder = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            } catch (t: Throwable) {
                running.set(false)
                onError("AudioRecord init failed: ${t.message}")
                return@launch
            }

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { recorder.release() }
                running.set(false)
                onError("AudioRecord not initialized (state=${recorder.state})")
                return@launch
            }

            val sessionId = recorder.audioSessionId
            val nsAvailable = NoiseSuppressor.isAvailable()
            val agcAvailable = AutomaticGainControl.isAvailable()
            val aecAvailable = AcousticEchoCanceler.isAvailable()

            val ns = if (nsAvailable) attachNoiseSuppressor(sessionId) else null
            val agc = if (agcAvailable) attachAutomaticGainControl(sessionId) else null
            val aec = if (aecAvailable) attachEchoCanceler(sessionId) else null

            Log.i(
                TAG,
                "ContinuousListener open: VOICE_RECOGNITION 16kHz mono session=$sessionId " +
                    "NS(avail=$nsAvailable,enabled=${ns?.enabled == true}) " +
                    "AGC(avail=$agcAvailable,enabled=${agc?.enabled == true}) " +
                    "AEC(avail=$aecAvailable,enabled=${aec?.enabled == true})"
            )

            try {
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Thread.sleep(80L)
                }
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    onError("AudioRecord failed to enter RECORDSTATE_RECORDING (state=${recorder.recordingState})")
                    return@launch
                }

                runCaptureLoop(
                    recorder = recorder,
                    onUtterance = onUtterance,
                    onBargeIn = onBargeIn,
                    onError = onError
                )
            } catch (t: Throwable) {
                if (isActive && running.get()) {
                    Log.e(TAG, "ContinuousListener loop error: ${t.message}", t)
                    onError("ContinuousListener error: ${t.message}")
                }
            } finally {
                running.set(false)
                _telemetry.value = VadTelemetry(state = VadState.STOPPED)
                runCatching { ns?.release() }
                runCatching { agc?.release() }
                runCatching { aec?.release() }
                runCatching {
                    if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        recorder.stop()
                    }
                }
                runCatching { recorder.release() }
                Log.i(TAG, "ContinuousListener closed and released all audio effects.")
            }
        }
    }

    private fun runCaptureLoop(
        recorder: AudioRecord,
        onUtterance: (CapturedUtterance) -> Unit,
        onBargeIn: () -> Unit,
        onError: (String) -> Unit
    ) {
        val frameBuf = ShortArray(FRAME_SAMPLES)
        val preRoll = ShortRingBuffer(PRE_ROLL_SAMPLES)
        val rmsWindow = DoubleRingBuffer(NOISE_FLOOR_WINDOW_FRAMES)

        var inSpeech = false
        var hysteresisSpeechActive = false
        var speechConsecutiveFrames = 0
        var silenceConsecutiveFrames = 0
        var bargeInFrames = 0
        var totalSpeechFrames = 0
        var hysteresisActiveFrames = 0
        var reachedSilenceCutoff = false

        var activeRmsSum = 0.0
        var activeRmsCount = 0
        var peakRms = 0.0
        var lastEmitTelemetryMs = 0L

        // Playback-leak baseline state (reset at each TTS start)
        var lastSeenTtsStartMs = -1L
        var leakBaselineSum = 0.0
        var leakBaselineCount = 0
        var leakBaselineRms = 0.0

        val speechPcm = ByteArrayOutputStream()
        val trailingSilenceBuffer = ByteArrayOutputStream()
        var trailingSilenceFrames = 0

        while (running.get()) {
            val readCount = recorder.read(frameBuf, 0, frameBuf.size)
            if (readCount < 0) {
                Log.e(TAG, "AudioRecord.read error=$readCount")
                onError("AudioRecord.read error=$readCount")
                break
            }
            if (readCount == 0) continue

            val rms = computeRms(frameBuf, readCount)
            val now = System.currentTimeMillis()
            val ttsActive = isTtsSpeaking.get()
            val inCooldown = !ttsActive && now < postTtsCooldownUntilMs

            // Update running noise floor ONLY when not speaking and not playing TTS
            if (!inSpeech && !ttsActive && !inCooldown) {
                rmsWindow.add(rms)
            }
            val floor = rmsWindow.percentile(NOISE_FLOOR_PERCENTILE).coerceAtLeast(1.0)
            val startGate = max(MIN_SPEECH_GATE_RMS, floor * START_FLOOR_MULTIPLIER)
            val speechFrameThreshold = max(SPEECH_FRAME_MIN_RMS, floor * SPEECH_FRAME_FLOOR_MULTIPLIER)
            val endThreshold = max(floor * END_FLOOR_MULTIPLIER, END_MIN_RMS)

            if (ttsActive) {
                if (inSpeech) {
                    inSpeech = false
                    hysteresisSpeechActive = false
                    speechPcm.reset()
                    trailingSilenceBuffer.reset()
                }
                speechConsecutiveFrames = 0
                silenceConsecutiveFrames = 0
                preRoll.clear()

                val curTtsStart = ttsStartTimeMs
                if (curTtsStart != lastSeenTtsStartMs) {
                    lastSeenTtsStartMs = curTtsStart
                    leakBaselineSum = 0.0
                    leakBaselineCount = 0
                    leakBaselineRms = 0.0
                    bargeInFrames = 0
                }
                val elapsed = (now - curTtsStart).coerceAtLeast(0L)
                if (elapsed <= BARGE_IN_LEAK_WINDOW_MS) {
                    leakBaselineSum += rms
                    leakBaselineCount++
                    leakBaselineRms = leakBaselineSum / leakBaselineCount
                    bargeInFrames = 0
                } else if (bargeInEnabled.get() && elapsed >= BARGE_IN_GUARD_MS) {
                    val bargeGate = max(startGate * BARGE_IN_GATE_MULTIPLIER, leakBaselineRms * BARGE_IN_LEAK_MULTIPLIER)
                    if (rms > bargeGate) {
                        bargeInFrames++
                        if (bargeInFrames >= BARGE_IN_CONSECUTIVE_FRAMES &&
                            bargeInFiredForCurrentTts.compareAndSet(false, true)
                        ) {
                            Log.i(
                                TAG,
                                "Barge-in detected rms=${rms.toInt()} gate=${bargeGate.toInt()} " +
                                    "leak=${leakBaselineRms.toInt()} elapsed=${elapsed}ms (${bargeInFrames * FRAME_MS}ms)"
                            )
                            onBargeIn()
                        }
                    } else {
                        bargeInFrames = 0
                    }
                } else {
                    bargeInFrames = 0
                }

                emitTelemetryIfDue(now, lastEmitTelemetryMs, VadState.TTS_HALF_DUPLEX, floor, startGate, rms)?.let {
                    lastEmitTelemetryMs = it
                }
                continue
            }

            bargeInFrames = 0

            if (inCooldown) {
                if (inSpeech) {
                    inSpeech = false
                    hysteresisSpeechActive = false
                    speechPcm.reset()
                    trailingSilenceBuffer.reset()
                }
                speechConsecutiveFrames = 0
                silenceConsecutiveFrames = 0
                preRoll.clear()
                emitTelemetryIfDue(now, lastEmitTelemetryMs, VadState.POST_TTS_COOLDOWN, floor, startGate, rms)?.let {
                    lastEmitTelemetryMs = it
                }
                continue
            }

            if (!inSpeech) {
                preRoll.write(frameBuf, readCount)
                if (rms >= startGate) {
                    speechConsecutiveFrames++
                    if (speechConsecutiveFrames >= START_CONSECUTIVE_FRAMES) {
                        inSpeech = true
                        hysteresisSpeechActive = true
                        speechConsecutiveFrames = 0
                        silenceConsecutiveFrames = 0
                        totalSpeechFrames = START_CONSECUTIVE_FRAMES
                        hysteresisActiveFrames = START_CONSECUTIVE_FRAMES
                        reachedSilenceCutoff = false
                        peakRms = rms
                        activeRmsSum = rms
                        activeRmsCount = 1
                        trailingSilenceFrames = 0
                        speechPcm.reset()
                        trailingSilenceBuffer.reset()

                        val preSnap = preRoll.drainTail(LEADING_PAD_SAMPLES)
                        writeShortsLittleEndian(speechPcm, preSnap, preSnap.size)
                        writeShortsLittleEndian(speechPcm, frameBuf, readCount)
                        Log.i(
                            TAG,
                            "VAD start rms=${rms.toInt()} floor=${floor.toInt()} gate=${startGate.toInt()} " +
                                "spThresh=${speechFrameThreshold.toInt()} endThresh=${endThreshold.toInt()} " +
                                "leadPad=${preSnap.size}samples"
                        )
                    }
                } else {
                    speechConsecutiveFrames = 0
                }
                emitTelemetryIfDue(
                    now,
                    lastEmitTelemetryMs,
                    if (inSpeech) VadState.SPEECH else VadState.LISTENING,
                    floor,
                    startGate,
                    rms
                )?.let { lastEmitTelemetryMs = it }
            } else {
                totalSpeechFrames++
                if (rms > peakRms) peakRms = rms

                // Hysteresis speech-frame tracking: enter at startGate, stay on until below speechFrameThreshold
                hysteresisSpeechActive = if (hysteresisSpeechActive) {
                    rms >= speechFrameThreshold
                } else {
                    rms >= startGate
                }
                if (hysteresisSpeechActive) {
                    hysteresisActiveFrames++
                    activeRmsSum += rms
                    activeRmsCount++
                }

                // End-of-speech silence detection against max(floor * 1.8, 80)
                if (rms >= endThreshold) {
                    if (trailingSilenceBuffer.size() > 0) {
                        speechPcm.write(trailingSilenceBuffer.toByteArray())
                        trailingSilenceBuffer.reset()
                        trailingSilenceFrames = 0
                    }
                    writeShortsLittleEndian(speechPcm, frameBuf, readCount)
                    silenceConsecutiveFrames = 0
                } else {
                    silenceConsecutiveFrames++
                    if (trailingSilenceFrames < TRAILING_PAD_FRAMES) {
                        writeShortsLittleEndian(trailingSilenceBuffer, frameBuf, readCount)
                        trailingSilenceFrames++
                    }
                }

                val reachedMax = totalSpeechFrames >= MAX_UTTERANCE_FRAMES
                val reachedSilence = silenceConsecutiveFrames >= END_SILENCE_FRAMES

                emitTelemetryIfDue(now, lastEmitTelemetryMs, VadState.SPEECH, floor, startGate, rms)?.let {
                    lastEmitTelemetryMs = it
                }

                if (reachedSilence || reachedMax) {
                    reachedSilenceCutoff = reachedSilence
                    if (trailingSilenceBuffer.size() > 0) {
                        speechPcm.write(trailingSilenceBuffer.toByteArray())
                        trailingSilenceBuffer.reset()
                    }
                    val rawPcmBytes = speechPcm.toByteArray()
                    val durationMs = (rawPcmBytes.size.toLong() * 1000L) / (SAMPLE_RATE_HZ * BYTES_PER_SAMPLE)
                    val meanRms = if (activeRmsCount > 0) activeRmsSum / activeRmsCount else 0.0
                    val speechFrameRatio = if (totalSpeechFrames > 0) {
                        hysteresisActiveFrames.toDouble() / totalSpeechFrames.toDouble()
                    } else 0.0

                    // Reset capture state immediately before emitting
                    inSpeech = false
                    hysteresisSpeechActive = false
                    speechConsecutiveFrames = 0
                    silenceConsecutiveFrames = 0
                    totalSpeechFrames = 0
                    hysteresisActiveFrames = 0
                    trailingSilenceFrames = 0
                    speechPcm.reset()
                    preRoll.clear()

                    val utterance = when {
                        !reachedSilenceCutoff -> CapturedUtterance.Rejected(
                            reason = "noise (never reached silence at ${MAX_UTTERANCE_MS}ms)",
                            durationMs = durationMs,
                            peakRms = peakRms,
                            meanRms = meanRms,
                            noiseFloor = floor,
                            speechGate = startGate,
                            speechFrameRatio = speechFrameRatio
                        )
                        durationMs < MIN_UTTERANCE_MS -> CapturedUtterance.Rejected(
                            reason = "too short (${durationMs}ms < ${MIN_UTTERANCE_MS}ms)",
                            durationMs = durationMs,
                            peakRms = peakRms,
                            meanRms = meanRms,
                            noiseFloor = floor,
                            speechGate = startGate,
                            speechFrameRatio = speechFrameRatio
                        )
                        speechFrameRatio < MIN_SPEECH_FRAME_RATIO -> CapturedUtterance.Rejected(
                            reason = "low speech ratio (${(speechFrameRatio * 100).toInt()}% < ${(MIN_SPEECH_FRAME_RATIO * 100).toInt()}%)",
                            durationMs = durationMs,
                            peakRms = peakRms,
                            meanRms = meanRms,
                            noiseFloor = floor,
                            speechGate = startGate,
                            speechFrameRatio = speechFrameRatio
                        )
                        peakRms < floor * REJECT_PEAK_FLOOR_MULTIPLIER -> CapturedUtterance.Rejected(
                            reason = "too quiet (peak=${peakRms.toInt()} < floor*4=${(floor * REJECT_PEAK_FLOOR_MULTIPLIER).toInt()})",
                            durationMs = durationMs,
                            peakRms = peakRms,
                            meanRms = meanRms,
                            noiseFloor = floor,
                            speechGate = startGate,
                            speechFrameRatio = speechFrameRatio
                        )
                        else -> {
                            val normalized = normalizeSoftwareGain(rawPcmBytes)
                            CapturedUtterance.Ready(
                                pcmBytes = normalized.pcmBytes,
                                durationMs = durationMs,
                                peakRms = peakRms,
                                meanRms = meanRms,
                                noiseFloor = floor,
                                speechGate = startGate,
                                speechFrameRatio = speechFrameRatio,
                                gainApplied = normalized.gainApplied
                            )
                        }
                    }

                    when (utterance) {
                        is CapturedUtterance.Ready -> Log.i(
                            TAG,
                            "VAD end READY dur=${durationMs}ms speech=${(speechFrameRatio * 100).toInt()}% " +
                                "peak=${peakRms.toInt()} mean=${meanRms.toInt()} floor=${floor.toInt()} " +
                                "gate=${startGate.toInt()} spThresh=${speechFrameThreshold.toInt()} " +
                                "gain=${"%.2f".format(Locale.US, utterance.gainApplied)}x"
                        )
                        is CapturedUtterance.Rejected -> Log.i(
                            TAG,
                            "VAD end REJECTED (${utterance.reason}) dur=${durationMs}ms " +
                                "speech=${(speechFrameRatio * 100).toInt()}% peak=${peakRms.toInt()} " +
                                "floor=${floor.toInt()} gate=${startGate.toInt()} spThresh=${speechFrameThreshold.toInt()}"
                        )
                    }
                    onUtterance(utterance)
                }
            }
        }
    }

    private fun emitTelemetryIfDue(
        nowMs: Long,
        lastMs: Long,
        state: VadState,
        floor: Double,
        gate: Double,
        rms: Double
    ): Long? {
        if (nowMs - lastMs >= TELEMETRY_INTERVAL_MS || _telemetry.value.state != state) {
            _telemetry.value = VadTelemetry(
                state = state,
                noiseFloor = floor,
                speechGate = gate,
                currentRms = rms
            )
            return nowMs
        }
        return null
    }

    private fun attachNoiseSuppressor(audioSessionId: Int): NoiseSuppressor? {
        return runCatching {
            NoiseSuppressor.create(audioSessionId)?.apply { enabled = true }
        }.onFailure {
            Log.w(TAG, "NoiseSuppressor attach failed: ${it.message}")
        }.getOrNull()
    }

    private fun attachAutomaticGainControl(audioSessionId: Int): AutomaticGainControl? {
        return runCatching {
            AutomaticGainControl.create(audioSessionId)?.apply { enabled = true }
        }.onFailure {
            Log.w(TAG, "AutomaticGainControl attach failed: ${it.message}")
        }.getOrNull()
    }

    private fun attachEchoCanceler(audioSessionId: Int): AcousticEchoCanceler? {
        return runCatching {
            AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = true }
        }.onFailure {
            Log.w(TAG, "AcousticEchoCanceler attach failed: ${it.message}")
        }.getOrNull()
    }

    fun stop() {
        running.set(false)
        captureJob?.cancel()
        captureJob = null
    }

    fun release() {
        stop()
        scope.cancel()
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
        if (count <= 0) return
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        out.write(bytes)
    }

    data class GainResult(
        val pcmBytes: ByteArray,
        val gainApplied: Double
    )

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

        fun drainTail(maxSamples: Int): ShortArray {
            val take = minOf(count, maxSamples)
            val out = ShortArray(take)
            val start = (writeIdx - take + capacity) % capacity
            for (i in 0 until take) {
                out[i] = data[(start + i) % capacity]
            }
            writeIdx = 0
            count = 0
            return out
        }

        fun clear() {
            writeIdx = 0
            count = 0
        }
    }

    private class DoubleRingBuffer(private val capacity: Int) {
        private val data = DoubleArray(capacity)
        private var writeIdx = 0
        private var count = 0

        fun add(value: Double) {
            data[writeIdx] = value
            writeIdx = (writeIdx + 1) % capacity
            if (count < capacity) count++
        }

        fun percentile(p: Double): Double {
            if (count == 0) return 0.0
            val copy = data.copyOf(count)
            copy.sort()
            val idx = ((count - 1) * p.coerceIn(0.0, 1.0)).toInt()
            return copy[idx]
        }
    }

    companion object {
        private const val TAG = "JarvisService"
        const val SAMPLE_RATE_HZ = 16_000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
        const val BYTES_PER_SAMPLE = 2

        const val FRAME_MS = 20
        const val FRAME_SAMPLES = SAMPLE_RATE_HZ * FRAME_MS / 1000 // 320 samples (20 ms)
        private const val PRE_ROLL_MS = 500
        private const val PRE_ROLL_SAMPLES = SAMPLE_RATE_HZ * PRE_ROLL_MS / 1000
        private const val LEADING_PAD_MS = 200
        private const val LEADING_PAD_SAMPLES = SAMPLE_RATE_HZ * LEADING_PAD_MS / 1000
        private const val TRAILING_PAD_MS = 200
        private const val TRAILING_PAD_FRAMES = TRAILING_PAD_MS / FRAME_MS

        private const val NOISE_FLOOR_WINDOW_MS = 3_000
        private const val NOISE_FLOOR_WINDOW_FRAMES = NOISE_FLOOR_WINDOW_MS / FRAME_MS
        private const val NOISE_FLOOR_PERCENTILE = 0.20

        // Phase 1b quiet-mic VAD calibration
        const val MIN_SPEECH_GATE_RMS = 120.0
        private const val START_FLOOR_MULTIPLIER = 5.0
        private const val SPEECH_FRAME_MIN_RMS = 90.0
        private const val SPEECH_FRAME_FLOOR_MULTIPLIER = 3.5
        private const val END_FLOOR_MULTIPLIER = 1.8
        private const val END_MIN_RMS = 80.0
        private const val REJECT_PEAK_FLOOR_MULTIPLIER = 4.0
        private const val MIN_SPEECH_FRAME_RATIO = 0.20

        private const val START_CONSECUTIVE_FRAMES = 3 // 60 ms
        private const val END_SILENCE_MS = 900
        private const val END_SILENCE_FRAMES = END_SILENCE_MS / FRAME_MS // 45 frames
        private const val MAX_UTTERANCE_MS = 8_000
        private const val MAX_UTTERANCE_FRAMES = MAX_UTTERANCE_MS / FRAME_MS // 400 frames
        private const val MIN_UTTERANCE_MS = 350L

        const val POST_TTS_COOLDOWN_MS = 500L

        // Phase 1b leak-calibrated barge-in
        private const val BARGE_IN_LEAK_WINDOW_MS = 400L
        private const val BARGE_IN_GUARD_MS = 800L
        private const val BARGE_IN_MS = 600
        private const val BARGE_IN_CONSECUTIVE_FRAMES = BARGE_IN_MS / FRAME_MS // 30 frames
        private const val BARGE_IN_GATE_MULTIPLIER = 3.0
        private const val BARGE_IN_LEAK_MULTIPLIER = 2.5

        private const val SOFTWARE_GAIN_TARGET_PEAK = Short.MAX_VALUE * 0.30 // ~9830
        private const val SOFTWARE_GAIN_MAX = 12.0
        private const val TELEMETRY_INTERVAL_MS = 250L

        /**
         * Scales 16-bit little-endian mono PCM so its peak reaches ~0.3 of full scale,
         * capping gain at 12x and clamping to [-32767, 32767] so it never clips.
         */
        fun normalizeSoftwareGain(pcmBytes: ByteArray): GainResult {
            val sampleCount = pcmBytes.size / 2
            if (sampleCount <= 0) return GainResult(pcmBytes, 1.0)

            var maxAbs = 0
            for (i in 0 until sampleCount) {
                val lo = pcmBytes[i * 2].toInt() and 0xFF
                val hi = pcmBytes[i * 2 + 1].toInt()
                val sample = (hi shl 8) or lo
                val a = abs(sample)
                if (a > maxAbs) maxAbs = a
            }
            if (maxAbs <= 0) return GainResult(pcmBytes, 1.0)

            val rawGain = SOFTWARE_GAIN_TARGET_PEAK / maxAbs.toDouble()
            val gain = rawGain.coerceIn(1.0, SOFTWARE_GAIN_MAX)
            if (gain <= 1.01) return GainResult(pcmBytes, 1.0)

            val out = ByteArray(pcmBytes.size)
            for (i in 0 until sampleCount) {
                val lo = pcmBytes[i * 2].toInt() and 0xFF
                val hi = pcmBytes[i * 2 + 1].toInt()
                val sample = (hi shl 8) or lo
                val scaled = (sample * gain).roundToInt().coerceIn(-32767, 32767)
                out[i * 2] = (scaled and 0xFF).toByte()
                out[i * 2 + 1] = ((scaled ushr 8) and 0xFF).toByte()
            }
            return GainResult(out, gain)
        }
    }
}
