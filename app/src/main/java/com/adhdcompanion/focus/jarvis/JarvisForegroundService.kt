package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.App
import com.adhdcompanion.focus.MainActivity
import com.adhdcompanion.focus.R
import com.adhdcompanion.focus.data.ai.ActionRouteResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Zero-tick continuous foreground voice listener (`FOREGROUND_SERVICE_MICROPHONE`)
 * optimized for Hisham's 4GB RAM Redmi Pad SE 4G.
 *
 * Primary STT: Groq Whisper (`whisper-large-v3-turbo`, Auto EN+ML / ML / EN) via [GroqWhisperTranscriber]
 * with AudioRecord (16kHz mono PCM, RMS VAD, 1200ms silence cutoff) — zero start/stop chime.
 *
 * Fallback STT (offline / Whisper error): Android [SpeechRecognizer] (`en-IN` / `ml-IN`,
 * `LANGUAGE_MODEL_FREE_FORM`, `EXTRA_PREFER_OFFLINE = false`, confidence >= 0.45f except
 * critical stop/cancel/lock commands). Briefly mutes STREAM_NOTIFICATION & STREAM_SYSTEM
 * around `startListening()` and restores them promptly without ever muting STREAM_MUSIC.
 *
 * Includes 500ms post-TTS cooldown (started strictly after playback finishes), 650–1000ms
 * error backoff, barge-in, 6-turn rolling conversation context, and a global STOP AGENT kill-switch.
 */
class JarvisForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var recognizer: SpeechRecognizer? = null
    private var whisperJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeCommandJob: Job? = null
    private var isServiceActive = false
    private var isRestartScheduled = false

    private var audioManager: AudioManager? = null
    private var savedNotificationVolume: Int? = null
    private var savedSystemVolume: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        ensureNotificationChannel()
        acquireWakeLock()
        JarvisAgentBus.registerActiveAgentCanceller {
            activeCommandJob?.cancel()
            activeCommandJob = null
            cancelActiveListening()
            val container = (application as App).container
            container.speechManager.stopSpeaking()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_AGENT -> {
                Log.i(TAG, "ACTION_STOP_AGENT received")
                JarvisAgentBus.requestStop()
                val container = (application as App).container
                container.speechManager.stopSpeaking()
                container.speechManager.speakSmart("Stopped.", forceLocal = true) {
                    scheduleRearm(POST_TTS_COOLDOWN_MS)
                }
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_BARGE_IN -> {
                Log.i(TAG, "ACTION_BARGE_IN received")
                triggerBargeIn()
                return START_STICKY
            }
        }

        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "RECORD_AUDIO permission missing; stopping service.")
            JarvisAgentBus.updateState {
                it.copy(
                    isServiceRunning = false,
                    statusText = "Microphone permission needed."
                )
            }
            stopSelf()
            return START_NOT_STICKY
        }

        startAsMicrophoneForeground()
        val wasRunning = isServiceActive
        isServiceActive = true
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = true, statusText = "Listening continuously.")
        }
        if (!wasRunning) {
            // Initial wake greeting uses local TTS for zero-latency response
            speakThenRearm("Listening, Hisham.", forceLocal = true)
        } else {
            startListeningNow()
        }
        return START_STICKY
    }

    private fun startAsMicrophoneForeground() {
        val notification = buildNotification("Listening continuously…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun triggerBargeIn() {
        val container = (application as App).container
        container.speechManager.stopSpeaking()
        JarvisAgentBus.updateState { it.copy(isSpeaking = false, statusText = "Listening…") }
        startListeningNow(preferFallback = false)
    }

    private fun startListeningNow(preferFallback: Boolean = false) {
        if (!isServiceActive) return
        isRestartScheduled = false
        cancelActiveListening()

        val container = (application as App).container
        if (!preferFallback && container.groqWhisperTranscriber.isAvailable()) {
            startWhisperCapture()
        } else {
            startSpeechRecognizerFallback()
        }
    }

    private fun startWhisperCapture() {
        val container = (application as App).container
        whisperJob = serviceScope.launch {
            val result = container.groqWhisperTranscriber.listenAndTranscribe(
                onSpeechStarted = {
                    if (JarvisAgentBus.state.value.isSpeaking) {
                        Log.i(TAG, "Barge-in detected during Whisper capture; stopping TTS.")
                        container.speechManager.stopSpeaking()
                        JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                    }
                },
                onListeningStateChanged = { listening ->
                    JarvisAgentBus.updateState { it.copy(isListening = listening) }
                }
            )

            if (!isServiceActive) return@launch
            when (result) {
                is WhisperResult.Transcript -> {
                    Log.i(TAG, "Whisper transcript accepted: \"${result.text}\"")
                    handleRecognizedUtterance(result.text)
                }
                is WhisperResult.NoSpeech -> {
                    Log.d(TAG, "Whisper returned NoSpeech; re-arming.")
                    scheduleRearm(180L)
                }
                is WhisperResult.Cancelled -> {
                    Log.d(TAG, "Whisper capture cancelled.")
                }
                is WhisperResult.Error -> {
                    Log.w(TAG, "Whisper error: ${result.reason} -> falling back to SpeechRecognizer")
                    JarvisAgentBus.updateState {
                        it.copy(statusText = "STT fallback: ${result.reason.take(40)}")
                    }
                    if (result.reason.contains("AudioRecord", ignoreCase = true)) {
                        mainHandler.postDelayed({
                            if (isServiceActive) startSpeechRecognizerFallback()
                        }, GENERAL_BACKOFF_MS)
                    } else {
                        startSpeechRecognizerFallback()
                    }
                }
            }
        }
    }

    private fun startSpeechRecognizerFallback() {
        if (!isServiceActive || !SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.w(TAG, "SpeechRecognizer unavailable; backing off ${NO_MATCH_BACKOFF_MS}ms")
            scheduleRearm(NO_MATCH_BACKOFF_MS)
            return
        }
        destroyRecognizer()
        muteSystemBeepStreamsBriefly()

        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                restoreSystemBeepStreams()
                JarvisAgentBus.updateState { it.copy(isListening = true) }
            }

            override fun onBeginningOfSpeech() {
                val container = (application as App).container
                if (JarvisAgentBus.state.value.isSpeaking) {
                    container.speechManager.stopSpeaking()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }

            override fun onResults(results: Bundle?) {
                restoreSystemBeepStreams()
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                val text = candidates.firstOrNull()?.trim().orEmpty()
                val confidence = scores?.firstOrNull() ?: 1.0f

                Log.i(TAG, "SpeechRecognizer raw transcript=\"$text\" confidence=$confidence candidates=${candidates.size}")
                if (text.isBlank()) {
                    Log.w(TAG, "SpeechRecognizer returned empty transcript; re-arming.")
                    scheduleRearm(NO_MATCH_BACKOFF_MS)
                    return
                }

                val isCriticalCommand = CRITICAL_BYPASS_KEYWORDS.any { kw ->
                    text.lowercase(Locale.ROOT).contains(kw)
                }
                if (confidence < MIN_CONFIDENCE_SCORE && !isCriticalCommand) {
                    Log.w(TAG, "SpeechRecognizer dropped low-confidence transcript ($confidence < $MIN_CONFIDENCE_SCORE): \"$text\"")
                    scheduleRearm(NO_MATCH_BACKOFF_MS)
                    return
                }
                handleRecognizedUtterance(text)
            }

            override fun onError(error: Int) {
                restoreSystemBeepStreams()
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                Log.w(TAG, "SpeechRecognizer error code=$error")
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> scheduleRearm(NO_MATCH_BACKOFF_MS)
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleRearm(BUSY_BACKOFF_MS)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stopSelfCleanly()
                    else -> {
                        JarvisAgentBus.updateState { it.copy(statusText = "Voice input error ($error); retrying…") }
                        scheduleRearm(GENERAL_BACKOFF_MS)
                    }
                }
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (partial.isNotBlank() && JarvisAgentBus.state.value.isSpeaking) {
                    (application as App).container.speechManager.stopSpeaking()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val sttLocale = if (
            (application as App).container.prefs.sttLanguageMode ==
            com.adhdcompanion.focus.data.prefs.SecurePrefsManager.STT_LANG_ML
        ) {
            "ml-IN"
        } else {
            "en-IN"
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, sttLocale)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { rec.startListening(intent) }
            .onFailure {
                restoreSystemBeepStreams()
                scheduleRearm(BUSY_BACKOFF_MS)
            }
    }

    private fun muteSystemBeepStreamsBriefly() {
        val am = audioManager ?: return
        runCatching {
            if (savedNotificationVolume == null) {
                savedNotificationVolume = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION)
            }
            if (savedSystemVolume == null) {
                savedSystemVolume = am.getStreamVolume(AudioManager.STREAM_SYSTEM)
            }
            // Never mute STREAM_MUSIC so TTS remains audible.
            am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, 0, 0)
            am.setStreamVolume(AudioManager.STREAM_SYSTEM, 0, 0)
        }
    }

    private fun restoreSystemBeepStreams() {
        val am = audioManager ?: return
        runCatching {
            savedNotificationVolume?.let { vol ->
                am.setStreamVolume(AudioManager.STREAM_NOTIFICATION, vol, 0)
                savedNotificationVolume = null
            }
            savedSystemVolume?.let { vol ->
                am.setStreamVolume(AudioManager.STREAM_SYSTEM, vol, 0)
                savedSystemVolume = null
            }
        }
    }

    private fun handleRecognizedUtterance(utterance: String) {
        val low = utterance.lowercase(Locale.ROOT).trim()
        if (STOP_PHRASES.any { low == it || low.startsWith("$it ") }) {
            JarvisAgentBus.requestStop()
            speakThenRearm("Stopped.")
            return
        }

        val container = (application as App).container
        activeCommandJob?.cancel()
        activeCommandJob = serviceScope.launch {
            JarvisAgentBus.clearStop()
            JarvisAgentBus.updateState {
                it.copy(isRouting = true, statusText = "Thinking…")
            }

            val history = JarvisAgentBus.getFormattedHistory()
            when (val route = container.actionRouter.route(utterance, historySummary = history)) {
                is ActionRouteResult.Action -> {
                    val result = container.jarvisActionExecutor.execute(
                        command = route.command,
                        onSpeakUpdate = { updateText ->
                            container.speechManager.speakSmart(updateText, forceLocal = true)
                        }
                    )
                    JarvisAgentBus.recordTurn(utterance, result.spokenReply)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = result.action.wireName,
                            lastReply = result.spokenReply,
                            needsAccessibility = result.needsAccessibilitySettings,
                            statusText = result.spokenReply
                        )
                    }
                    speakThenRearm(result.spokenReply)
                }

                is ActionRouteResult.PlainText -> {
                    JarvisAgentBus.recordTurn(utterance, route.text)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = null,
                            lastReply = route.text,
                            statusText = route.text
                        )
                    }
                    speakThenRearm(route.text)
                }

                is ActionRouteResult.Unavailable -> {
                    val msg = "I'm having trouble connecting right now."
                    JarvisAgentBus.updateState {
                        it.copy(isRouting = false, statusText = msg)
                    }
                    speakThenRearm(msg, forceLocal = true)
                }
            }
        }
    }

    private fun speakThenRearm(text: String, forceLocal: Boolean = false) {
        val container = (application as App).container
        JarvisAgentBus.updateState { it.copy(isSpeaking = true) }
        container.speechManager.speakSmart(text, forceLocal = forceLocal) {
            JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
            // 500ms cooldown prevents self-listening after MediaPlayer or local TTS finishes.
            scheduleRearm(POST_TTS_COOLDOWN_MS)
        }
    }

    private fun scheduleRearm(delayMs: Long) {
        if (!isServiceActive || isRestartScheduled) return
        isRestartScheduled = true
        mainHandler.postDelayed({
            isRestartScheduled = false
            if (isServiceActive) startListeningNow()
        }, delayMs)
    }

    private fun cancelActiveListening() {
        whisperJob?.cancel()
        whisperJob = null
        (application as? App)?.container?.groqWhisperTranscriber?.cancel()
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        restoreSystemBeepStreams()
        recognizer?.let { rec ->
            runCatching { rec.stopListening() }
            runCatching { rec.destroy() }
        }
        recognizer = null
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kairos::JarvisVoiceWakeLock").apply {
            setReferenceCounted(false)
            acquire(10 * 60 * 1000L)
        }
    }

    private fun stopSelfCleanly() {
        isServiceActive = false
        JarvisAgentBus.requestStop()
        cancelActiveListening()
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = false, isListening = false, isSpeaking = false)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Kairos Voice Assistant",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Zero-tick continuous voice listener and STOP AGENT control for Hisham."
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAgentIntent = PendingIntent.getService(
            this, 1,
            Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_STOP_AGENT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopServiceIntent = PendingIntent.getService(
            this, 2,
            Intent(this, JarvisForegroundService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Kairos Voice Active")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "STOP AGENT", stopAgentIntent)
            .addAction(0, "Stop Mic", stopServiceIntent)
            .build()
    }

    override fun onDestroy() {
        isServiceActive = false
        mainHandler.removeCallbacksAndMessages(null)
        cancelActiveListening()
        restoreSystemBeepStreams()
        activeCommandJob?.cancel()
        serviceScope.cancel()
        JarvisAgentBus.registerActiveAgentCanceller(null)
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        JarvisAgentBus.updateState {
            it.copy(isServiceRunning = false, isListening = false, isSpeaking = false)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "JarvisFgService"
        private const val CHANNEL_ID = "kairos_jarvis_voice"
        private const val NOTIFICATION_ID = 4207
        const val ACTION_STOP_AGENT = "com.adhdcompanion.focus.ACTION_STOP_AGENT"
        const val ACTION_STOP_SERVICE = "com.adhdcompanion.focus.ACTION_STOP_SERVICE"
        const val ACTION_BARGE_IN = "com.adhdcompanion.focus.ACTION_BARGE_IN"

        private const val POST_TTS_COOLDOWN_MS = 500L
        private const val NO_MATCH_BACKOFF_MS = 700L
        private const val BUSY_BACKOFF_MS = 1_000L
        private const val GENERAL_BACKOFF_MS = 650L
        private const val MIN_CONFIDENCE_SCORE = 0.45f

        private val STOP_PHRASES = listOf("stop", "stop agent", "cancel", "abort", "halt")
        private val CRITICAL_BYPASS_KEYWORDS = listOf("stop", "cancel", "lock")

        fun start(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching { context.startService(intent) }
        }

        fun sendBargeIn(context: Context) {
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_BARGE_IN
            }
            runCatching { context.startService(intent) }
        }

        fun sendStopAgent(context: Context) {
            JarvisAgentBus.requestStop()
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_STOP_AGENT
            }
            runCatching { context.startService(intent) }
        }
    }
}
