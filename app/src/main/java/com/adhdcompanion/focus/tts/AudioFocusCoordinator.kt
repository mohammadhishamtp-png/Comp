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
 * and Sherpa-ONNX (sonnx).
 *
 * Guarantees:
 * - Never mutes or alters STREAM_MUSIC volume, ringer mode, or DND.
 * - Isolates focus ownership by `turnId` so stale callbacks from an older turn
 *   cannot prematurely abandon focus belonging to a newer turn.
 * - Never contends with AudioRecord (recording never requests playback focus).
 */
class AudioFocusCoordinator(context: Context) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeOwnerTurn = AtomicLong(-1L)
    private var activeRequest: AudioFocusRequest? = null

    val speechAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    @Synchronized
    fun requestPlaybackFocus(turnId: Long, onFocusLost: () -> Unit): Boolean {
        val am = audioManager ?: return true
        // Release any previous request before acquiring for the new turn
        abandonLocked(expectedTurnId = null)

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(speechAudioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ change ->
                Log.i(TAG, "AudioFocus change=$change ownerTurn=${activeOwnerTurn.get()} callbackTurn=$turnId")
                if (turnId == activeOwnerTurn.get() &&
                    (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                ) {
                    onFocusLost()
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
        val req = activeRequest ?: return
        activeRequest = null
        activeOwnerTurn.set(-1L)
        runCatching {
            val res = am.abandonAudioFocusRequest(req)
            Log.i(TAG, "abandonAudioFocus turnId=${expectedTurnId ?: currentOwner} result=$res")
        }
    }

    companion object {
        private const val TAG = "AudioFocusCoordinator"
    }
}
