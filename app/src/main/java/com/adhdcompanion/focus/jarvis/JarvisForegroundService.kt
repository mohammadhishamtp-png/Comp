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
import com.adhdcompanion.focus.tts.BilingualTextSplitter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Always-on foreground voice listener (`FOREGROUND_SERVICE_MICROPHONE`) powered by a single
 * persistent [ContinuousListener] (`AudioRecord` opened once for the service lifetime).
 *
 * Phase 1 invariants:
 * - Zero automatic `SpeechRecognizer` usage (only allowed if user explicitly enables
 *   `allowSpeechRecognizerFallback` in Settings; default OFF to eliminate system beeps).
 * - Never modifies `STREAM_MUSIC`, notification volume, or ringer mode.
 * - Half-duplex frame discard during TTS + 500 ms post-TTS cooldown; 300 ms barge-in cancels TTS
 *   with `turnId` isolation.
 * - Shares [com.adhdcompanion.focus.data.ai.RateLimitManager] with Groq Whisper & ActionRouter;
 *   on HTTP 429 speaks the rate-limit notice ONCE and never enters a retry/re-arm loop.
 * - Keeps [MemoryFastPath], [IntentFastPath], `<2`-word LLM guard, and `STOP AGENT` kill-switch.
 */
class JarvisForegroundService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var continuousListener: ContinuousListener? = null
    private var telemetryJob: Job? = null
    private var uploadJob: Job? = null
    private var activeCommandJob: Job? = null
    private var recognizer: SpeechRecognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var cueRunnable: Runnable? = null
    private var ttsRearmWatchdog: Runnable? = null
    private var isServiceActive = false
    private val activeTurnId = AtomicLong(0L)

    @Volatile
    private var lastLanguageWasMalayalam: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        acquireWakeLock()
        JarvisAgentBus.registerActiveAgentCanceller {
            activeTurnId.incrementAndGet()
            activeCommandJob?.cancel()
            activeCommandJob = null
            uploadJob?.cancel()
            uploadJob = null
            cancelTtsRearmWatchdog()
            cancelScheduledCue()
            destroyRecognizer()
            val container = (application as App).container
            container.speechManager.stopSpeaking()
            continuousListener?.setTtsPlaying(false, POST_TTS_COOLDOWN_MS)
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
                speakThenCooldown("Stopped.", turnId = stopTurn, forceLocal = true)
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
        ensureContinuousListenerStarted()

        val container = (application as App).container
        JarvisAgentBus.updateState {
            it.copy(
                isServiceRunning = true,
                statusText = "Listening continuously.",
                rateLimitSummary = container.rateLimitManager.debugSummary()
            )
        }

        if (!wasRunning) {
            val wakeTurn = activeTurnId.incrementAndGet()
            speakThenCooldown("Listening, Hisham.", turnId = wakeTurn, forceLocal = true)
        }
        return START_STICKY
    }

    private fun ensureContinuousListenerStarted() {
        val existing = continuousListener
        if (existing != null && existing.isRunning()) return

        val listener = existing ?: ContinuousListener(this).also { continuousListener = it }
        if (telemetryJob == null) {
            val container = (application as App).container
            telemetryJob = serviceScope.launch {
                listener.telemetry.collect { tel ->
                    JarvisAgentBus.updateState {
                        it.copy(
                            vadState = tel.state.name,
                            vadFloor = tel.noiseFloor.toInt(),
                            vadGate = tel.speechGate.toInt(),
                            isListening = tel.state == VadState.LISTENING || tel.state == VadState.SPEECH,
                            rateLimitSummary = container.rateLimitManager.debugSummary()
                        )
                    }
                }
            }
        }

        listener.start(
            onUtterance = { utterance ->
                mainHandler.post { handleCapturedUtterance(utterance) }
            },
            onBargeIn = {
                mainHandler.post { triggerBargeIn() }
            },
            onError = { err ->
                Log.e(TAG, "ContinuousListener error: $err")
                mainHandler.post {
                    val container = (application as App).container
                    JarvisAgentBus.updateState {
                        it.copy(
                            statusText = "Mic error: ${err.take(48)}",
                            rateLimitSummary = container.rateLimitManager.debugSummary()
                        )
                    }
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = "",
                            engine = "mic",
                            routedAction = "mic_error",
                            reply = err.take(60),
                            ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                            floor = listener.telemetry.value.noiseFloor.toInt(),
                            gate = listener.telemetry.value.speechGate.toInt(),
                            rateLimitState = container.rateLimitManager.debugSummary()
                        )
                    )
                }
            }
        )
    }

    private fun triggerBargeIn() {
        activeTurnId.incrementAndGet()
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        val container = (application as App).container
        container.speechManager.stopSpeaking()
        continuousListener?.setTtsPlaying(false, 120L)
        JarvisAgentBus.updateState { it.copy(isSpeaking = false, statusText = "Listening…") }
    }

    private fun handleCapturedUtterance(utterance: CapturedUtterance) {
        if (!isServiceActive) return
        val container = (application as App).container
        val rlSummary = container.rateLimitManager.debugSummary()

        when (utterance) {
            is CapturedUtterance.Rejected -> {
                Log.d(
                    TAG,
                    "Utterance rejected locally (${utterance.reason}) dur=${utterance.durationMs}ms " +
                        "peak=${utterance.peakRms.toInt()} floor=${utterance.noiseFloor.toInt()} gate=${utterance.speechGate.toInt()}"
                )
                JarvisAgentBus.updateState { it.copy(rateLimitSummary = rlSummary) }
                JarvisAgentBus.recordDebugTurn(
                    DebugTurnEntry(
                        sttRaw = "",
                        engine = "vad",
                        routedAction = "rejected:${utterance.reason.take(28)}",
                        reply = "<skipped upload>",
                        ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                        floor = utterance.noiseFloor.toInt(),
                        gate = utterance.speechGate.toInt(),
                        rateLimitState = rlSummary
                    )
                )
            }

            is CapturedUtterance.Ready -> {
                if (!container.prefs.hasGroqApiKey()) {
                    Log.w(TAG, "No Groq API key set; skipping upload.")
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = "",
                            engine = "whisper",
                            routedAction = "no_groq_key",
                            reply = "Set Groq key in Settings",
                            ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                            floor = utterance.noiseFloor.toInt(),
                            gate = utterance.speechGate.toInt(),
                            rateLimitState = rlSummary
                        )
                    )
                    if (container.prefs.allowSpeechRecognizerFallback) {
                        startOptInSpeechRecognizer()
                    }
                    return
                }

                // Skip redundant upload if another capture upload is still running for same turn
                uploadJob?.cancel()
                val captureEpoch = activeTurnId.get()
                uploadJob = serviceScope.launch {
                    val result = container.groqWhisperTranscriber.transcribePcm(
                        pcmBytes = utterance.pcmBytes,
                        durationMs = utterance.durationMs,
                        peakRms = utterance.peakRms,
                        meanRms = utterance.meanRms,
                        noiseFloor = utterance.noiseFloor,
                        speechGate = utterance.speechGate
                    )
                    val updatedRl = container.rateLimitManager.debugSummary()
                    JarvisAgentBus.updateState { it.copy(rateLimitSummary = updatedRl) }

                    if (!isServiceActive || captureEpoch != activeTurnId.get()) {
                        Log.d(TAG, "Dropped stale Whisper result (epoch=$captureEpoch active=${activeTurnId.get()})")
                        return@launch
                    }

                    when (result) {
                        is WhisperResult.Transcript -> {
                            val langLabel = "w:${result.whisperLangHint ?: "auto"}/${result.fallbackLocale}"
                            lastLanguageWasMalayalam = result.whisperLangHint == "ml" ||
                                BilingualTextSplitter.containsMalayalam(result.text)
                            handleRecognizedUtterance(
                                utterance = result.text,
                                engineLabel = "whisper:$langLabel",
                                floor = utterance.noiseFloor.toInt(),
                                gate = utterance.speechGate.toInt()
                            )
                        }

                        is WhisperResult.FilteredHallucination -> {
                            JarvisAgentBus.recordDebugTurn(
                                DebugTurnEntry(
                                    sttRaw = result.rawText,
                                    engine = "whisper",
                                    routedAction = "stt_filtered",
                                    reply = "<ignored>",
                                    ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                    floor = utterance.noiseFloor.toInt(),
                                    gate = utterance.speechGate.toInt(),
                                    rateLimitState = updatedRl
                                )
                            )
                        }

                        is WhisperResult.NoSpeech -> {
                            JarvisAgentBus.recordDebugTurn(
                                DebugTurnEntry(
                                    sttRaw = "",
                                    engine = "whisper",
                                    routedAction = "stt_empty",
                                    reply = "<empty>",
                                    ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                    floor = utterance.noiseFloor.toInt(),
                                    gate = utterance.speechGate.toInt(),
                                    rateLimitState = updatedRl
                                )
                            )
                        }

                        is WhisperResult.RateLimited -> {
                            val reason = result.decision.reason ?: "rate limited"
                            Log.w(TAG, "Whisper rate limited ($reason); no fallback loop.")
                            JarvisAgentBus.updateState { it.copy(statusText = reason) }
                            JarvisAgentBus.recordDebugTurn(
                                DebugTurnEntry(
                                    sttRaw = "",
                                    engine = "whisper",
                                    routedAction = "http_429",
                                    reply = result.decision.noticeText ?: reason,
                                    ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                    floor = utterance.noiseFloor.toInt(),
                                    gate = utterance.speechGate.toInt(),
                                    rateLimitState = updatedRl
                                )
                            )
                            val notice = result.decision.noticeText
                            if (result.decision.shouldAnnounceNotice && !notice.isNullOrBlank()) {
                                val noticeTurn = activeTurnId.incrementAndGet()
                                speakThenCooldown(notice, turnId = noticeTurn, forceLocal = true)
                            }
                        }

                        is WhisperResult.Cancelled -> {
                            Log.d(TAG, "Whisper upload cancelled.")
                        }

                        is WhisperResult.Error -> {
                            Log.w(TAG, "Whisper error: ${result.reason}")
                            JarvisAgentBus.updateState {
                                it.copy(
                                    lastActionWireName = "stt_error",
                                    statusText = "STT error: ${result.reason.take(40)}"
                                )
                            }
                            JarvisAgentBus.recordDebugTurn(
                                DebugTurnEntry(
                                    sttRaw = "",
                                    engine = "whisper",
                                    routedAction = "stt_error",
                                    reply = result.reason.take(60),
                                    ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                    floor = utterance.noiseFloor.toInt(),
                                    gate = utterance.speechGate.toInt(),
                                    rateLimitState = updatedRl
                                )
                            )
                            if (container.prefs.allowSpeechRecognizerFallback) {
                                startOptInSpeechRecognizer()
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Explicit user opt-in last resort ONLY (`prefs.allowSpeechRecognizerFallback == true`).
     * Never called automatically by the always-on loop.
     */
    private fun startOptInSpeechRecognizer() {
        val container = (application as App).container
        if (!container.prefs.allowSpeechRecognizerFallback) return
        if (!isServiceActive || !SpeechRecognizer.isRecognitionAvailable(this)) return
        destroyRecognizer()

        val langSpec = AiModelConfig.resolveSttLanguage(container.prefs.sttLanguageMode)
        val listenEpoch = activeTurnId.get()
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                JarvisAgentBus.updateState { it.copy(isListening = true) }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                JarvisAgentBus.updateState { it.copy(isListening = false) }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onError(error: Int) {
                destroyRecognizer()
                val rl = container.rateLimitManager.debugSummary()
                JarvisAgentBus.recordDebugTurn(
                    DebugTurnEntry(
                        sttRaw = "",
                        engine = "sr_optin",
                        routedAction = "sr_error_$error",
                        reply = "<none>",
                        ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                        floor = continuousListener?.telemetry?.value?.noiseFloor?.toInt() ?: 0,
                        gate = continuousListener?.telemetry?.value?.speechGate?.toInt() ?: 350,
                        rateLimitState = rl
                    )
                )
            }
            override fun onResults(results: Bundle?) {
                destroyRecognizer()
                if (!isServiceActive || listenEpoch != activeTurnId.get()) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isBlank()) return
                lastLanguageWasMalayalam = langSpec.mode == "ml" ||
                    BilingualTextSplitter.containsMalayalam(text)
                handleRecognizedUtterance(
                    utterance = text,
                    engineLabel = "sr_optin:${langSpec.fallbackLocale}",
                    floor = continuousListener?.telemetry?.value?.noiseFloor?.toInt() ?: 0,
                    gate = continuousListener?.telemetry?.value?.speechGate?.toInt() ?: 350
                )
            }
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langSpec.fallbackLocale)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        runCatching { rec.startListening(intent) }
    }

    private fun handleRecognizedUtterance(
        utterance: String,
        engineLabel: String,
        floor: Int,
        gate: Int
    ) {
        val turnId = activeTurnId.incrementAndGet()
        val container = (application as App).container
        val rlSummary = container.rateLimitManager.debugSummary()
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        container.speechManager.stopSpeaking()
        activeCommandJob?.cancel()

        val low = utterance.lowercase(Locale.ROOT).trim()
        if (STOP_PHRASES.any { low == it || low.startsWith("$it ") }) {
            JarvisAgentBus.requestStop()
            JarvisAgentBus.updateState {
                it.copy(
                    turnId = turnId,
                    lastSttRaw = utterance,
                    lastSttLangLabel = engineLabel,
                    lastActionWireName = "stop_agent",
                    rateLimitSummary = rlSummary
                )
            }
            JarvisAgentBus.recordDebugTurn(
                DebugTurnEntry(
                    sttRaw = utterance,
                    engine = engineLabel,
                    routedAction = "stop_agent",
                    reply = "Stopped.",
                    ttsEngine = "android",
                    floor = floor,
                    gate = gate,
                    rateLimitState = rlSummary
                )
            )
            speakThenCooldown("Stopped.", turnId = turnId, forceLocal = true)
            return
        }

        activeCommandJob = serviceScope.launch {
            JarvisAgentBus.clearStop()
            JarvisAgentBus.updateState {
                it.copy(
                    turnId = turnId,
                    isRouting = true,
                    lastSttRaw = utterance,
                    lastSttLangLabel = engineLabel,
                    statusText = "Thinking…",
                    rateLimitSummary = rlSummary
                )
            }

            // 0. Deterministic EN / Malayalam / Manglish memory fast-path BEFORE actions & LLM
            when (val memResult = container.memoryFastPath.tryHandle(utterance)) {
                is MemoryFastPath.MemoryFastPathResult.Handled -> {
                    if (turnId != activeTurnId.get()) return@launch
                    val safeReply = if (memResult.tag == "memory:list") "listed" else memResult.spokenReply
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = memResult.tag,
                            lastReply = memResult.spokenReply,
                            statusText = if (memResult.tag == "memory:list") "Memory recalled." else memResult.spokenReply
                        )
                    }
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = utterance,
                            engine = engineLabel,
                            routedAction = memResult.tag,
                            reply = safeReply,
                            ttsEngine = "android",
                            floor = floor,
                            gate = gate,
                            rateLimitState = container.rateLimitManager.debugSummary()
                        )
                    )
                    speakThenCooldown(memResult.spokenReply, turnId = turnId, forceLocal = true)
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
                            statusText = "Stopped."
                        )
                    }
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = utterance,
                            engine = engineLabel,
                            routedAction = "fast:stop",
                            reply = "Stopped.",
                            ttsEngine = "android",
                            floor = floor,
                            gate = gate,
                            rateLimitState = container.rateLimitManager.debugSummary()
                        )
                    )
                    speakThenCooldown("Stopped.", turnId = turnId, forceLocal = true)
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
                        statusText = result.spokenReply
                    )
                }
                speakThenCooldown(
                    text = result.spokenReply,
                    turnId = turnId,
                    debugContext = PendingDebugTurn(utterance, engineLabel, actionLabel, floor, gate)
                )
                return@launch
            }

            // 1b. Skip LLM when IntentFastPath didn't match and transcript has fewer than 2 words
            val wordCount = countWords(utterance)
            if (wordCount < 2) {
                val reply = if (lastLanguageWasMalayalam || container.prefs.sttLanguageMode == "ml") {
                    "എനിക്ക് മനസ്സിലായില്ല."
                } else {
                    "I did not catch that."
                }
                Log.i(TAG, "Skipped LLM: wordCount=$wordCount < 2 (utterance=\"$utterance\", ml=$lastLanguageWasMalayalam)")
                JarvisAgentBus.updateState {
                    it.copy(
                        isRouting = false,
                        lastActionWireName = "short_ignored",
                        lastReply = reply,
                        statusText = reply
                    )
                }
                speakThenCooldown(
                    text = reply,
                    turnId = turnId,
                    forceLocal = true,
                    debugContext = PendingDebugTurn(utterance, engineLabel, "short_ignored($wordCount w)", floor, gate)
                )
                return@launch
            }

            // 2. LLM routing via Groq ActionRouter (shared RateLimitManager protects against 429 loops)
            val history = container.conversationBuffer.formatForPrompt()
                .ifBlank { JarvisAgentBus.getFormattedHistory() }
            val memoryBlock = container.memoryRetriever.retrieveBlock(utterance).block
            val route = container.actionRouter.route(
                userMessage = utterance,
                historySummary = history,
                memoryBlock = memoryBlock
            )
            if (turnId != activeTurnId.get()) return@launch

            val updatedRl = container.rateLimitManager.debugSummary()
            JarvisAgentBus.updateState { it.copy(rateLimitSummary = updatedRl) }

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
                            statusText = result.spokenReply
                        )
                    }
                    speakThenCooldown(
                        text = result.spokenReply,
                        turnId = turnId,
                        debugContext = PendingDebugTurn(utterance, engineLabel, result.action.wireName, floor, gate)
                    )
                }

                is ActionRouteResult.PlainText -> {
                    JarvisAgentBus.recordTurn(utterance, route.text)
                    container.conversationBuffer.recordTurn(turnId, utterance, route.text)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "speak_only",
                            lastReply = route.text,
                            statusText = route.text
                        )
                    }
                    speakThenCooldown(
                        text = route.text,
                        turnId = turnId,
                        debugContext = PendingDebugTurn(utterance, engineLabel, "speak_only", floor, gate)
                    )
                }

                is ActionRouteResult.Unavailable -> {
                    val msg = if (route.reason.contains("429") || route.reason.contains("cooldown")) {
                        "Voice service rate limited right now. Try an offline command like open Chrome."
                    } else {
                        "I'm having trouble connecting right now."
                    }
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "unavailable",
                            statusText = msg
                        )
                    }
                    speakThenCooldown(
                        text = msg,
                        turnId = turnId,
                        forceLocal = true,
                        debugContext = PendingDebugTurn(utterance, engineLabel, "unavailable:${route.reason.take(24)}", floor, gate)
                    )
                }
            }
        }
    }

    private data class PendingDebugTurn(
        val sttRaw: String,
        val engine: String,
        val routedAction: String,
        val floor: Int,
        val gate: Int
    )

    private fun countWords(raw: String): Int {
        return raw.trim()
            .replace(Regex("[.,!?;:'\"()\\[\\]{}_\\-…]+"), " ")
            .split(Regex("\\s+"))
            .count { it.isNotBlank() }
    }

    private fun cancelTtsRearmWatchdog() {
        val w = ttsRearmWatchdog ?: return
        ttsRearmWatchdog = null
        mainHandler.removeCallbacks(w)
    }

    private fun cancelScheduledCue() {
        val r = cueRunnable ?: return
        cueRunnable = null
        mainHandler.removeCallbacks(r)
    }

    private fun speakThenCooldown(
        text: String,
        turnId: Long,
        forceLocal: Boolean = false,
        debugContext: PendingDebugTurn? = null
    ) {
        if (turnId != activeTurnId.get()) return
        val container = (application as App).container
        val settled = AtomicBoolean(false)

        val finishTurn = {
            if (settled.compareAndSet(false, true)) {
                cancelTtsRearmWatchdog()
                continuousListener?.setTtsPlaying(false, POST_TTS_COOLDOWN_MS)
                val usedTts = JarvisAgentBus.state.value.lastTtsEngine
                val rl = container.rateLimitManager.debugSummary()
                if (debugContext != null) {
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = debugContext.sttRaw,
                            engine = debugContext.engine,
                            routedAction = debugContext.routedAction,
                            reply = text,
                            ttsEngine = usedTts,
                            floor = debugContext.floor,
                            gate = debugContext.gate,
                            rateLimitState = rl
                        )
                    )
                }
                if (turnId == activeTurnId.get()) {
                    JarvisAgentBus.updateState {
                        it.copy(isSpeaking = false, rateLimitSummary = rl)
                    }
                    // Single optional soft cue ONLY after post-TTS cooldown completes, never during capture
                    cancelScheduledCue()
                    val postCue = Runnable {
                        cueRunnable = null
                        if (!isServiceActive) return@Runnable
                        val inCaptureOrCooldown = continuousListener?.isInCaptureOrCooldown() ?: false
                        container.cueManager.playCaptureTickIfAllowed(
                            isAudioRecordStartingOrActive = inCaptureOrCooldown,
                            isTtsSpeaking = container.speechManager.isSpeaking() || JarvisAgentBus.state.value.isSpeaking,
                            cooldownMs = POST_TTS_COOLDOWN_MS
                        )
                    }
                    cueRunnable = postCue
                    mainHandler.postDelayed(postCue, POST_TTS_COOLDOWN_MS + 40L)
                }
            }
        }

        // Half-duplex while TTS plays; ContinuousListener stays open and discards frames (with 300ms barge-in)
        continuousListener?.setTtsPlaying(true, POST_TTS_COOLDOWN_MS)
        JarvisAgentBus.updateState { it.copy(isSpeaking = true, lastTtsFinal = text) }

        cancelTtsRearmWatchdog()
        val watchdogMs = (text.trim().length * 100L + 6_000L).coerceIn(7_000L, 28_000L)
        val watchdog = Runnable {
            ttsRearmWatchdog = null
            if (turnId == activeTurnId.get()) {
                Log.w(TAG, "TTS watchdog fired after ${watchdogMs}ms — releasing half-duplex")
                container.speechManager.stopSpeaking()
                finishTurn()
            }
        }
        ttsRearmWatchdog = watchdog
        mainHandler.postDelayed(watchdog, watchdogMs)

        container.speechManager.speakSmart(text, forceLocal = forceLocal, turnId = turnId) {
            finishTurn()
        }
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
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        JarvisAgentBus.requestStop()
        uploadJob?.cancel()
        uploadJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        continuousListener?.release()
        continuousListener = null
        destroyRecognizer()
        JarvisAgentBus.updateState {
            it.copy(
                isServiceRunning = false,
                isListening = false,
                isSpeaking = false,
                vadState = VadState.STOPPED.name
            )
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
                description = "Always-on adaptive voice listener and STOP AGENT control for Hisham."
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
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        mainHandler.removeCallbacksAndMessages(null)
        uploadJob?.cancel()
        activeCommandJob?.cancel()
        telemetryJob?.cancel()
        continuousListener?.release()
        continuousListener = null
        destroyRecognizer()
        serviceScope.cancel()
        JarvisAgentBus.registerActiveAgentCanceller(null)
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        JarvisAgentBus.updateState {
            it.copy(
                isServiceRunning = false,
                isListening = false,
                isSpeaking = false,
                vadState = VadState.STOPPED.name
            )
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "JarvisService"
        private const val CHANNEL_ID = "kairos_jarvis_voice"
        private const val NOTIFICATION_ID = 4207
        const val ACTION_STOP_AGENT = "com.adhdcompanion.focus.ACTION_STOP_AGENT"
        const val ACTION_STOP_SERVICE = "com.adhdcompanion.focus.ACTION_STOP_SERVICE"
        const val ACTION_BARGE_IN = "com.adhdcompanion.focus.ACTION_BARGE_IN"

        private const val POST_TTS_COOLDOWN_MS = ContinuousListener.POST_TTS_COOLDOWN_MS
        private val STOP_PHRASES = listOf("stop", "stop agent", "cancel", "abort", "halt")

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
