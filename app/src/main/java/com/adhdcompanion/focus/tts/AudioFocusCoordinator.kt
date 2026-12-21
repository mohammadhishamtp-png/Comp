package com.adhdcompanion.focus.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

/**
 * Single owner of transient playback AudioFocus across MediaPlayer, TextToSpeech,
 * and Sherpa-ONNX (`sonnx`).
 *
 * Guarantees:
 * - Requests `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` with `USAGE_ASSISTANT` + `CONTENT_TYPE_SPEECH`.
 * - Never mutes or alters STREAM_MUSIC volume, ringer mode, or DND.
 * - `AUDIOFOCUS_LOSS_TRANSIENT` pauses playback with a 4 s resume window (never stops speech).
 * - `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` ducks playback and unducks on `AUDIOFOCUS_GAIN`.
 * - Only permanent `AUDIOFOCUS_LOSS` may stop speech.
 * - Isolates focus ownership by `turnId` so stale callbacks cannot disturb a newer turn.
 */
class AudioFocusCoordinator(context: Context) {

    interface FocusCallbacks {
        fun onPermanentLoss()
        fun onPauseTransient()
        fun onDuck(ducked: Boolean)
        fun onResumeFromTransient()
    }

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeOwnerTurn = AtomicLong(-1L)
    private var activeRequest: AudioFocusRequest? = null
    private var pausedTransient = false
    private var ducked = false
    private var resumeWindowExpiredRunnable: Runnable? = null

    val speechAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    @Synchronized
    fun requestPlaybackFocus(
        turnId: Long,
        onFocusLost: () -> Unit
    ): Boolean {
        return requestPlaybackFocus(
            turnId = turnId,
            callbacks = object : FocusCallbacks {
                override fun onPermanentLoss() = onFocusLost()
                override fun onPauseTransient() {}
                override fun onDuck(ducked: Boolean) {}
                override fun onResumeFromTransient() {}
            }
        )
    }

    @Synchronized
    fun requestPlaybackFocus(
        turnId: Long,
        callbacks: FocusCallbacks
    ): Boolean {
        val am = audioManager ?: return true
        abandonLocked(expectedTurnId = null)
        pausedTransient = false
        ducked = false

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ change ->
                val owner = activeOwnerTurn.get()
                Log.i(TAG, "AudioFocus change=$change ownerTurn=$owner callbackTurn=$turnId")
                if (turnId != owner) return@setOnAudioFocusChangeListener

                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        cancelResumeWindow()
                        pausedTransient = false
                        ducked = false
                        Log.i(TAG, "Permanent AUDIOFOCUS_LOSS for turnId=$turnId")
                        callbacks.onPermanentLoss()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        if (!pausedTransient) {
                            pausedTransient = true
                            Log.i(TAG, "Transient focus loss — pausing turnId=$turnId (resume window=${RESUME_WINDOW_MS}ms)")
                            callbacks.onPauseTransient()
                            scheduleResumeWindowCheck(turnId, callbacks)
                        }
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        if (!ducked) {
                            ducked = true
                            Log.i(TAG, "Transient focus loss (can duck) — ducking turnId=$turnId")
                            callbacks.onDuck(true)
                        }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        cancelResumeWindow()
                        if (ducked) {
                            ducked = false
                            Log.i(TAG, "AudioFocus regained — unducking turnId=$turnId")
                            callbacks.onDuck(false)
                        }
                        if (pausedTransient) {
                            pausedTransient = false
                            Log.i(TAG, "AudioFocus regained — resuming turnId=$turnId")
                            callbacks.onResumeFromTransient()
                        }
                    }
                }
            }, mainHandler)
            .build()

        val result = runCatching { am.requestAudioFocus(request) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val granted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            activeRequest = request
            activeOwnerTurn.set(turnId)
        }
        Log.i(TAG, "requestPlaybackFocus turnId=$turnId granted=$granted")
        return granted
    }

    private fun scheduleResumeWindowCheck(turnId: Long, callbacks: FocusCallbacks) {
        cancelResumeWindow()
        val r = Runnable {
            resumeWindowExpiredRunnable = null
            if (turnId == activeOwnerTurn.get() && pausedTransient) {
                Log.w(TAG, "Transient focus pause exceeded ${RESUME_WINDOW_MS}ms window on turnId=$turnId — resuming softly")
                pausedTransient = false
                callbacks.onResumeFromTransient()
            }
        }
        resumeWindowExpiredRunnable = r
        mainHandler.postDelayed(r, RESUME_WINDOW_MS)
    }

    private fun cancelResumeWindow() {
        val r = resumeWindowExpiredRunnable ?: return
        resumeWindowExpiredRunnable = null
        mainHandler.removeCallbacks(r)
    }

    @Synchronized
    fun abandonFocusForTurn(turnId: Long) {
        abandonLocked(expectedTurnId = turnId)
    }

    @Synchronized
    fun abandonAll() {
        abandonLocked(expectedTurnId = null)
    }

    private fun abandonLocked(expectedTurnId: Long?) {
        val am = audioManager ?: return
        val currentOwner = activeOwnerTurn.get()
        if (expectedTurnId != null && currentOwner != expectedTurnId) {
            return
        }
        cancelResumeWindow()
        pausedTransient = false
        ducked = false
        val req = activeRequest ?: return
        activeRequest = null
        activeOwnerTurn.set(-1L)
        runCatching {
            val res = am.abandonAudioFocusRequest(req)
            Log.i(TAG, "abandonAudioFocus turnId=${expectedTurnId ?: currentOwner} result=$res")
        }
    }

    companion object {
        private const val TAG = "KairosTTS"
        const val RESUME_WINDOW_MS = 4_000L
    }
}
