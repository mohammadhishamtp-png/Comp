package com.adhdcompanion.focus.tts

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin

/**
 * Single owner of optional capture/listen cue tones.
 *
 * Guarantees:
 * - Default OFF (`prefs.captureTicksEnabled == false`).
 * - Never plays while `AudioRecord` is starting or actively recording.
 * - Never plays while TTS is speaking or before the post-TTS cooldown completes.
 * - Uses a tiny soft AudioTrack pulse (no ToneGenerator / system notification stream / ringer changes).
 */
class CueManager(
    private val prefs: SecurePrefsManager
) {
    private val isPlaying = AtomicBoolean(false)

    @Volatile
    private var lastTtsEndedAtMillis: Long = 0L

    fun markTtsPlaybackEnded() {
        lastTtsEndedAtMillis = System.currentTimeMillis()
    }

    /**
     * Plays a subtle capture tick ONLY when explicitly enabled in Settings AND safe
     * (TTS stopped + cooldown elapsed + AudioRecord not starting/recording).
     */
    fun playCaptureTickIfAllowed(
        isAudioRecordStartingOrActive: Boolean,
        isTtsSpeaking: Boolean,
        cooldownMs: Long = DEFAULT_POST_TTS_COOLDOWN_MS
    ): Boolean {
        if (!prefs.captureTicksEnabled) return false
        if (isAudioRecordStartingOrActive) {
            Log.d(TAG, "Cue tick suppressed: AudioRecord starting/active.")
            return false
        }
        if (isTtsSpeaking) {
            Log.d(TAG, "Cue tick suppressed: TTS still speaking.")
            return false
        }
        val elapsedSinceTts = System.currentTimeMillis() - lastTtsEndedAtMillis
        if (lastTtsEndedAtMillis > 0L && elapsedSinceTts < cooldownMs) {
            Log.d(TAG, "Cue tick suppressed: within post-TTS cooldown (${elapsedSinceTts}ms < ${cooldownMs}ms).")
            return false
        }
        if (!isPlaying.compareAndSet(false, true)) return false

        return try {
            playSoftPulse()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Cue tick failed: ${t.message}")
            false
        } finally {
            isPlaying.set(false)
        }
    }

    private fun playSoftPulse() {
        val sampleRate = 16_000
        val durationMs = 14
        val sampleCount = sampleRate * durationMs / 1000
        val pcm = ShortArray(sampleCount) { i ->
            val env = sin(PI * i / sampleCount).toFloat()
            val sample = sin(2.0 * PI * 740.0 * i / sampleRate).toFloat() * env * 0.12f
            (sample * Short.MAX_VALUE).toInt().toShort()
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcm.size * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(durationMs + 10L)
        } finally {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                track.release()
            }
        }
    }

    companion object {
        private const val TAG = "CueManager"
        const val DEFAULT_POST_TTS_COOLDOWN_MS = 500L
    }
}
