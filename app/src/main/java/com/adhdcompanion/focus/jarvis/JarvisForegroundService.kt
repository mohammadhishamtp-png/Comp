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
import com.adhdcompanion.focus.data.ai.AiModelConfig
import com.adhdcompanion.focus.memory.MemoryFastPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-tick continuous foreground voice listener (`FOREGROUND_SERVICE_MICROPHONE`)
 * optimized for Hisham's 4GB RAM Redmi Pad SE 4G.
 *
 * Audio & safety invariants:
 * - Never calls `setRingerMode`, `setStreamVolume`, `setStreamMute`, or `setInterruptionFilter`.
 *   (Silent/DND changes are allowed ONLY in `JarvisActionExecutor.handleSetSilentMode` on explicit
 *   user command.)
 * - Uses [IntentFastPath] BEFORE calling the Groq `ActionRouter` LLM.
 * - Isolates every voice turn with [activeTurnId] so stale STT/LLM/TTS callbacks are dropped.
 * - Optional soft capture tick plays strictly through [com.adhdcompanion.focus.tts.CueManager]
 *   (default OFF, never while `AudioRecord` is starting/active or during TTS cooldown).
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
    private val activeTurnId = AtomicLong(0L)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        acquireWakeLock()
        JarvisAgentBus.registerActiveAgentCanceller {
            activeTurnId.incrementAndGet()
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
                val stopTurn = activeTurnId.incrementAndGet()
                JarvisAgentBus.requestStop()
                val container = (application as App).container
                container.speechManager.stopSpeaking()
                speakThenRearm("Stopped.", turnId = stopTurn, forceLocal = true)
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
            val wakeTurn = activeTurnId.incrementAndGet()
            speakThenRearm("Listening, Hisham.", turnId = wakeTurn, forceLocal = true)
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
        activeTurnId.incrementAndGet()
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
        // Optional cue tick strictly gated on default-OFF pref + post-TTS cooldown + mic idle
        container.cueManager.playCaptureTickIfAllowed(
            isAudioRecordStartingOrActive = container.groqWhisperTranscriber.isStartingOrRecording,
            isTtsSpeaking = container.speechManager.isSpeaking() || JarvisAgentBus.state.value.isSpeaking,
            cooldownMs = POST_TTS_COOLDOWN_MS
        )

        if (!preferFallback && container.groqWhisperTranscriber.isAvailable()) {
            startWhisperCapture()
        } else {
            startSpeechRecognizerFallback()
        }
    }

    private fun startWhisperCapture() {
        val container = (application as App).container
        val listenEpoch = activeTurnId.get()
        whisperJob = serviceScope.launch {
            val result = container.groqWhisperTranscriber.listenAndTranscribe(
                onSpeechStarted = {
                    if (container.speechManager.isSpeaking() || JarvisAgentBus.state.value.isSpeaking) {
                        Log.i(TAG, "Barge-in detected during Whisper capture; stopping TTS.")
                        container.speechManager.stopSpeaking()
                        JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                    }
                },
                onListeningStateChanged = { listening ->
                    JarvisAgentBus.updateState { it.copy(isListening = listening) }
                }
            )

            if (!isServiceActive || listenEpoch != activeTurnId.get()) return@launch
            when (result) {
                is WhisperResult.Transcript -> {
                    val langLabel = "w:${result.whisperLangHint ?: "auto"}/${result.fallbackLocale}"
                    Log.i(TAG, "Whisper transcript accepted: \"${result.text}\" ($langLabel)")
                    handleRecognizedUtterance(result.text, langLabel)
                }
                is WhisperResult.FilteredHallucination -> {
                    Log.i(TAG, "Whisper hallucination ignored: \"${result.rawText}\"")
                    scheduleRearm(260L)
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

        val container = (application as App).container
        val langSpec = AiModelConfig.resolveSttLanguage(container.prefs.sttLanguageMode)
        val listenEpoch = activeTurnId.get()

        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                JarvisAgentBus.updateState { it.copy(isListening = true) }
            }

            override fun onBeginningOfSpeech() {
                if (container.speechManager.isSpeaking() || JarvisAgentBus.state.value.isSpeaking) {
                    container.speechManager.stopSpeaking()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }

            override fun onResults(results: Bundle?) {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                if (!isServiceActive || listenEpoch != activeTurnId.get()) return

                val candidates = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                val text = candidates.firstOrNull()?.trim().orEmpty()
                val confidence = scores?.firstOrNull() ?: 1.0f

                Log.i(TAG, "SpeechRecognizer raw transcript=\"$text\" locale=${langSpec.fallbackLocale} confidence=$confidence")
                if (text.isBlank()) {
                    scheduleRearm(NO_MATCH_BACKOFF_MS)
                    return
                }

                val isCriticalCommand = CRITICAL_BYPASS_KEYWORDS.any { kw ->
                    text.lowercase(Locale.ROOT).contains(kw)
                }
                if (confidence < MIN_CONFIDENCE_SCORE && !isCriticalCommand) {
                    Log.w(TAG, "Dropped low-confidence transcript ($confidence < $MIN_CONFIDENCE_SCORE): \"$text\"")
                    scheduleRearm(NO_MATCH_BACKOFF_MS)
                    return
                }
                handleRecognizedUtterance(text, "sr:${langSpec.fallbackLocale}")
            }

            override fun onError(error: Int) {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
                if (!isServiceActive || listenEpoch != activeTurnId.get()) return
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
                    container.speechManager.stopSpeaking()
                    JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
                }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langSpec.fallbackLocale)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { rec.startListening(intent) }
            .onFailure { scheduleRearm(BUSY_BACKOFF_MS) }
    }

    private fun handleRecognizedUtterance(utterance: String, langLabel: String) {
        val turnId = activeTurnId.incrementAndGet()
        val container = (application as App).container
        container.speechManager.stopSpeaking()
        activeCommandJob?.cancel()

        val low = utterance.lowercase(Locale.ROOT).trim()
        if (STOP_PHRASES.any { low == it || low.startsWith("$it ") }) {
            JarvisAgentBus.requestStop()
            JarvisAgentBus.updateState {
                it.copy(
                    turnId = turnId,
                    lastSttRaw = utterance,
                    lastSttLangLabel = langLabel,
                    lastActionWireName = "stop_agent",
                    debugLine = buildDebugLine(utterance, langLabel, "stop_agent", "Stopped.")
                )
            }
            speakThenRearm("Stopped.", turnId = turnId, forceLocal = true)
            return
        }

        activeCommandJob = serviceScope.launch {
            JarvisAgentBus.clearStop()
            JarvisAgentBus.updateState {
                it.copy(
                    turnId = turnId,
                    isRouting = true,
                    lastSttRaw = utterance,
                    lastSttLangLabel = langLabel,
                    debugLine = buildDebugLine(utterance, langLabel, "routing…", ""),
                    statusText = "Thinking…"
                )
            }

            // 0. Deterministic EN / Malayalam / Manglish memory fast-path BEFORE actions & LLM
            when (val memResult = container.memoryFastPath.tryHandle(utterance)) {
                is MemoryFastPath.MemoryFastPathResult.Handled -> {
                    if (turnId != activeTurnId.get()) return@launch
                    val safeDebugReply = if (memResult.tag == "memory:list") "listed" else memResult.tag
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = memResult.tag,
                            lastReply = memResult.spokenReply,
                            debugLine = buildDebugLine(utterance, langLabel, memResult.tag, safeDebugReply),
                            statusText = if (memResult.tag == "memory:list") "Memory recalled." else memResult.spokenReply
                        )
                    }
                    speakThenRearm(
                        text = memResult.spokenReply,
                        turnId = turnId,
                        forceLocal = true,
                        redactDebugText = (memResult.tag == "memory:list")
                    )
                    return@launch
                }
                MemoryFastPath.MemoryFastPathResult.NotMatched -> Unit
            }

            // 1. Deterministic EN / Malayalam / Manglish fast-path BEFORE any LLM call
            val fastCommand = container.intentFastPath.match(utterance)
            if (fastCommand != null) {
                if (fastCommand.params.goal == "stop_agent") {
                    JarvisAgentBus.requestStop()
                    if (turnId != activeTurnId.get()) return@launch
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "fast:stop",
                            lastReply = "Stopped.",
                            debugLine = buildDebugLine(utterance, langLabel, "fast:stop", "Stopped."),
                            statusText = "Stopped."
                        )
                    }
                    speakThenRearm("Stopped.", turnId = turnId, forceLocal = true)
                    return@launch
                }

                val result = container.jarvisActionExecutor.execute(
                    command = fastCommand,
                    onSpeakUpdate = { updateText ->
                        if (turnId == activeTurnId.get()) {
                            container.speechManager.speakSmart(updateText, forceLocal = true, turnId = turnId)
                        }
                    }
                )
                if (turnId != activeTurnId.get()) return@launch
                val actionLabel = "fast:${result.action.wireName}"
                JarvisAgentBus.recordTurn(utterance, result.spokenReply)
                container.conversationBuffer.recordTurn(turnId, utterance, result.spokenReply)
                JarvisAgentBus.updateState {
                    it.copy(
                        isRouting = false,
                        lastActionWireName = actionLabel,
                        lastReply = result.spokenReply,
                        needsAccessibility = result.needsAccessibilitySettings,
                        debugLine = buildDebugLine(utterance, langLabel, actionLabel, result.spokenReply),
                        statusText = result.spokenReply
                    )
                }
                speakThenRearm(result.spokenReply, turnId = turnId)
                return@launch
            }

            // 2. LLM routing via Groq ActionRouter (with rolling buffer + passive memory block)
            val history = container.conversationBuffer.formatForPrompt()
                .ifBlank { JarvisAgentBus.getFormattedHistory() }
            val memoryBlock = container.memoryRetriever.retrieveBlock(utterance).block
            val route = container.actionRouter.route(
                userMessage = utterance,
                historySummary = history,
                memoryBlock = memoryBlock
            )
            if (turnId != activeTurnId.get()) return@launch

            when (route) {
                is ActionRouteResult.Action -> {
                    val result = container.jarvisActionExecutor.execute(
                        command = route.command,
                        onSpeakUpdate = { updateText ->
                            if (turnId == activeTurnId.get()) {
                                container.speechManager.speakSmart(updateText, forceLocal = true, turnId = turnId)
                            }
                        }
                    )
                    if (turnId != activeTurnId.get()) return@launch
                    JarvisAgentBus.recordTurn(utterance, result.spokenReply)
                    container.conversationBuffer.recordTurn(turnId, utterance, result.spokenReply)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = result.action.wireName,
                            lastReply = result.spokenReply,
                            needsAccessibility = result.needsAccessibilitySettings,
                            debugLine = buildDebugLine(utterance, langLabel, result.action.wireName, result.spokenReply),
                            statusText = result.spokenReply
                        )
                    }
                    speakThenRearm(result.spokenReply, turnId = turnId)
                }

                is ActionRouteResult.PlainText -> {
                    JarvisAgentBus.recordTurn(utterance, route.text)
                    container.conversationBuffer.recordTurn(turnId, utterance, route.text)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "speak_only",
                            lastReply = route.text,
                            debugLine = buildDebugLine(utterance, langLabel, "speak_only", route.text),
                            statusText = route.text
                        )
                    }
                    speakThenRearm(route.text, turnId = turnId)
                }

                is ActionRouteResult.Unavailable -> {
                    val msg = "I'm having trouble connecting right now."
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "unavailable",
                            debugLine = buildDebugLine(utterance, langLabel, "unavailable", msg),
                            statusText = msg
                        )
                    }
                    speakThenRearm(msg, turnId = turnId, forceLocal = true)
                }
            }
        }
    }

    private fun buildDebugLine(sttRaw: String, langLabel: String, action: String, ttsFinal: String): String {
        val rawShort = sttRaw.replace('\n', ' ').trim().take(48)
        val ttsShort = ttsFinal.replace('\n', ' ').trim().take(48)
        return "$rawShort [$langLabel] | $action | $ttsShort"
    }

    private fun speakThenRearm(
        text: String,
        turnId: Long,
        forceLocal: Boolean = false,
        redactDebugText: Boolean = false
    ) {
        if (turnId != activeTurnId.get()) return
        val container = (application as App).container
        val debugTts = if (redactDebugText) "listed" else text
        JarvisAgentBus.updateState {
            it.copy(
                isSpeaking = true,
                lastTtsFinal = debugTts,
                debugLine = buildDebugLine(
                    sttRaw = it.lastSttRaw.orEmpty(),
                    langLabel = it.lastSttLangLabel.orEmpty(),
                    action = it.lastActionWireName.orEmpty(),
                    ttsFinal = debugTts
                )
            )
        }
        container.speechManager.speakSmart(text, forceLocal = forceLocal, turnId = turnId) {
            if (turnId != activeTurnId.get()) return@speakSmart
            JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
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
        activeTurnId.incrementAndGet()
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
        activeTurnId.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        cancelActiveListening()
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
