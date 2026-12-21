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
import com.adhdcompanion.focus.data.ai.RateLimitedProvider
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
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
 * Phase 1b resilience & playback guarantees:
 * - Warms `sonnx`, Android TTS, and offline Vosk in the background on service start.
 * - Clips `< 700 ms` are NOT uploaded to cloud: run EN-mode Vosk + IntentFastPath locally
 *   (so "stop", "lock", "open <app>" still work); if Vosk is unavailable, upload clips `>= 450 ms`.
 * - Whisper Auto-mode rejects non-EN/ML transcripts after one `language=en` retry and says "Say that again."
 * - Syncs "Interrupt by voice" barge-in setting (default OFF) directly into [ContinuousListener].
 * - Caps spoken plain-text replies at 25 words (keeps full text in chat/history, speaks summary + "Details are on screen.").
 * - Passes explicit `reason` and `caller` on every `stopSpeaking()` call.
 * - Logs raw transcript, detected language, retry flag, software gain, and final routed action under `KairosDebug`.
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

    @Volatile
    private var lastUnavailableNoticeAtMs: Long = 0L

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
            container.speechManager.stopSpeaking(reason = "user_stop_agent", caller = "JarvisAgentBus.requestStop")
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
                container.speechManager.stopSpeaking(reason = "user_stop_action", caller = "ACTION_STOP_AGENT")
                speakThenCooldown("Stopped.", turnId = stopTurn, forceLocal = true)
                return START_STICKY
            }
            ACTION_STOP_SERVICE -> {
                stopSelfCleanly()
                return START_NOT_STICKY
            }
            ACTION_BARGE_IN -> {
                Log.i(TAG, "ACTION_BARGE_IN received")
                triggerBargeIn(reason = "manual_barge_in")
                return START_STICKY
            }
            ACTION_SET_BARGE_IN_ENABLED -> {
                val enabled = intent.getBooleanExtra(EXTRA_BARGE_IN_ENABLED, false)
                continuousListener?.setBargeInByVoiceEnabled(enabled)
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
        // Background warm-ups on service start so first reply never stalls or triggers init watchdog
        container.speechManager.warmUpAndroidTtsAsync()
        container.ttsManager.sherpaTtsEngine.warmUpAsync()
        container.voskSttEngine.ensureModelCopiedAsync()
        continuousListener?.setBargeInByVoiceEnabled(container.prefs.bargeInByVoiceEnabled)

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

        val container = (application as App).container
        val listener = existing ?: ContinuousListener(this).also {
            it.setBargeInByVoiceEnabled(container.prefs.bargeInByVoiceEnabled)
            continuousListener = it
        }
        if (telemetryJob == null) {
            telemetryJob = serviceScope.launch {
                listener.telemetry.collect { tel ->
                    container.rateLimitManager.refreshCooldowns()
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
                mainHandler.post { triggerBargeIn(reason = "voice_barge_in") }
            },
            onError = { err ->
                Log.e(TAG, "ContinuousListener error: $err")
                mainHandler.post {
                    JarvisAgentBus.updateState {
                        it.copy(
                            statusText = "Mic error: ${err.take(48)}",
                            sttBannerMessage = "Mic error: ${err.take(80)}",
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

    private fun triggerBargeIn(reason: String) {
        activeTurnId.incrementAndGet()
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        val container = (application as App).container
        container.speechManager.stopSpeaking(reason = reason, caller = "JarvisForegroundService.triggerBargeIn")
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
                        "speech=${(utterance.speechFrameRatio * 100).toInt()}% " +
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
                        rateLimitState = rlSummary,
                        gainApplied = utterance.gainApplied
                    )
                )
            }

            is CapturedUtterance.Ready -> {
                uploadJob?.cancel()
                val captureEpoch = activeTurnId.get()
                uploadJob = serviceScope.launch {
                    runSttChain(utterance, captureEpoch)
                }
            }
        }
    }

    /**
     * Phase 1b resilient STT chain:
     * - Clips `< 700 ms` are NOT uploaded to cloud: run through local Vosk + `IntentFastPath` (EN mode).
     *   If Vosk is unavailable, allow cloud upload for clips `>= 450 ms`.
     * - EN-only Vosk pre-check skips empty/`[unk]` noise before calling cloud APIs.
     * - Groq Whisper (`verbose_json`, `temperature=0`, Auto EN/ML lock + 1 EN retry)
     *   -> Gemini inline WAV -> offline Vosk.
     */
    private suspend fun runSttChain(utterance: CapturedUtterance.Ready, captureEpoch: Long) {
        val container = (application as App).container
        val langMode = container.prefs.sttLanguageMode
        val floor = utterance.noiseFloor.toInt()
        val gate = utterance.speechGate.toInt()
        val speechPct = (utterance.speechFrameRatio * 100).toInt()
        val gain = utterance.gainApplied
        val voskReady = container.voskSttEngine.isReady()
        val reasons = mutableListOf<String>()

        // Short-clip rule (< 700 ms): never upload to cloud when Vosk is ready; run fast-path locally
        if (utterance.durationMs < SHORT_CLIP_CLOUD_MIN_MS) {
            if (langMode == SecurePrefsManager.STT_LANG_EN && voskReady) {
                val shortText = container.voskSttEngine.transcribePcm(utterance.pcmBytes)
                if (!isServiceActive || captureEpoch != activeTurnId.get()) return
                if (!VoskSttEngine.isEmptyOrUnknown(shortText)) {
                    val cleaned = shortText!!.trim()
                    val low = cleaned.lowercase(Locale.ROOT)
                    val isStop = STOP_PHRASES.any { low == it || low.startsWith("$it ") }
                    val fastMatch = container.intentFastPath.matchResult(cleaned)
                    if (isStop || fastMatch !is FastPathResult.NotMatched) {
                        JarvisAgentBus.updateState { it.copy(lastSttEngine = "vosk_short", sttBannerMessage = null) }
                        handleRecognizedUtterance(
                            utterance = cleaned,
                            engineLabel = "vosk:short",
                            floor = floor,
                            gate = gate,
                            speechRatioPct = speechPct,
                            detectedLang = "en",
                            retriedEn = false,
                            gainApplied = gain
                        )
                        return
                    }
                    Log.i(TAG, "Short clip (${utterance.durationMs}ms) Vosk=\"$cleaned\" did not match fast-path — skipping cloud")
                } else {
                    Log.i(TAG, "Short clip (${utterance.durationMs}ms) Vosk empty/[unk] — skipping cloud")
                }
                JarvisAgentBus.recordDebugTurn(
                    DebugTurnEntry(
                        sttRaw = shortText.orEmpty(),
                        engine = "vosk_short",
                        routedAction = "skipped_short_clip(${utterance.durationMs}ms)",
                        reply = "<no upload>",
                        ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                        floor = floor,
                        gate = gate,
                        rateLimitState = container.rateLimitManager.debugSummary(),
                        detectedLang = "en",
                        gainApplied = gain
                    )
                )
                return
            } else if (utterance.durationMs < SHORT_CLIP_NO_VOSK_UPLOAD_MIN_MS) {
                Log.i(TAG, "Short clip (${utterance.durationMs}ms < ${SHORT_CLIP_NO_VOSK_UPLOAD_MIN_MS}ms) with Vosk unavailable — dropped")
                return
            }
            // Else Vosk unavailable and clip >= 450 ms: allow cloud upload
        }

        // Standard EN-only Vosk pre-check for clips >= 700 ms
        var voskPrecheckText: String? = null
        if (langMode == SecurePrefsManager.STT_LANG_EN && voskReady) {
            val preText = container.voskSttEngine.transcribePcm(utterance.pcmBytes)
            if (preText != null) {
                if (VoskSttEngine.isEmptyOrUnknown(preText)) {
                    val rl = container.rateLimitManager.debugSummary()
                    Log.i(TAG, "Vosk EN pre-check returned empty/[unk] — skipped cloud upload (dur=${utterance.durationMs}ms speech=$speechPct% gain=${"%.2f".format(Locale.US, gain)}x)")
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = preText,
                            engine = "vosk_precheck",
                            routedAction = "skipped_cloud",
                            reply = "<empty/unk>",
                            ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                            floor = floor,
                            gate = gate,
                            rateLimitState = rl,
                            detectedLang = "en",
                            gainApplied = gain
                        )
                    )
                    return
                }
                voskPrecheckText = preText
            }
        }

        // 1. Groq Whisper (verbose_json, temp=0, EN/ML language lock)
        if (container.prefs.hasGroqApiKey()) {
            if (!container.rateLimitManager.isCoolingDown(RateLimitedProvider.GROQ)) {
                val appLabels = if (container.prefs.whisperAppPromptEnabled && langMode == SecurePrefsManager.STT_LANG_EN) {
                    container.intentFastPath.topInstalledAppLabels(12)
                } else {
                    emptyList()
                }
                val result = container.groqWhisperTranscriber.transcribePcm(
                    pcmBytes = utterance.pcmBytes,
                    durationMs = utterance.durationMs,
                    peakRms = utterance.peakRms,
                    meanRms = utterance.meanRms,
                    noiseFloor = utterance.noiseFloor,
                    speechGate = utterance.speechGate,
                    gainApplied = gain,
                    installedAppLabels = appLabels
                )
                if (!isServiceActive || captureEpoch != activeTurnId.get()) return
                when (result) {
                    is WhisperResult.Transcript -> {
                        val langLabel = "w:${result.detectedLanguage}/${result.fallbackLocale}"
                        lastLanguageWasMalayalam = result.detectedLanguage == "ml" ||
                            BilingualTextSplitter.containsMalayalam(result.text)
                        JarvisAgentBus.updateState {
                            it.copy(lastSttEngine = "groq", sttBannerMessage = null)
                        }
                        handleRecognizedUtterance(
                            utterance = result.text,
                            engineLabel = "groq:$langLabel",
                            floor = floor,
                            gate = gate,
                            speechRatioPct = speechPct,
                            detectedLang = result.detectedLanguage,
                            retriedEn = result.retriedWithEn,
                            gainApplied = result.gainApplied
                        )
                        return
                    }
                    is WhisperResult.RejectedLanguage -> {
                        val rl = container.rateLimitManager.debugSummary()
                        Log.w(
                            ROUTING_LOG_TAG,
                            "TURN_DROPPED_LANG raw=\"${result.rawText.take(80)}\" detLang=${result.detectedLanguage} " +
                                "retryEn=${result.retriedWithEn} gain=${"%.2f".format(Locale.US, result.gainApplied)}x $rl"
                        )
                        JarvisAgentBus.recordDebugTurn(
                            DebugTurnEntry(
                                sttRaw = result.rawText,
                                engine = "groq",
                                routedAction = "lang_rejected(${result.detectedLanguage})",
                                reply = "Say that again.",
                                ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                floor = floor,
                                gate = gate,
                                rateLimitState = rl,
                                detectedLang = result.detectedLanguage,
                                retriedEn = result.retriedWithEn,
                                gainApplied = result.gainApplied
                            )
                        )
                        val dropTurn = activeTurnId.incrementAndGet()
                        speakThenCooldown("Say that again.", turnId = dropTurn, forceLocal = true)
                        return
                    }
                    is WhisperResult.FilteredHallucination -> {
                        val rl = container.rateLimitManager.debugSummary()
                        JarvisAgentBus.recordDebugTurn(
                            DebugTurnEntry(
                                sttRaw = result.rawText,
                                engine = "groq",
                                routedAction = "stt_filtered",
                                reply = "<ignored>",
                                ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                floor = floor,
                                gate = gate,
                                rateLimitState = rl,
                                gainApplied = gain
                            )
                        )
                        return
                    }
                    is WhisperResult.NoSpeech -> {
                        val rl = container.rateLimitManager.debugSummary()
                        JarvisAgentBus.recordDebugTurn(
                            DebugTurnEntry(
                                sttRaw = "",
                                engine = "groq",
                                routedAction = "stt_empty",
                                reply = "<empty>",
                                ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                                floor = floor,
                                gate = gate,
                                rateLimitState = rl,
                                gainApplied = gain
                            )
                        )
                        return
                    }
                    is WhisperResult.RateLimited -> {
                        reasons.add(result.decision.reason ?: "Groq rate limited")
                    }
                    is WhisperResult.Cancelled -> return
                    is WhisperResult.Error -> {
                        reasons.add("Groq: ${result.reason.take(40)}")
                    }
                }
            } else {
                val rem = container.rateLimitManager.remainingCooldownSeconds(RateLimitedProvider.GROQ)
                reasons.add("Groq cooling down (${rem}s)")
            }
        } else {
            reasons.add("Groq key missing")
        }

        // 2. Gemini inline audio transcription fallback
        if (container.prefs.hasApiKey()) {
            if (!container.rateLimitManager.isCoolingDown(RateLimitedProvider.GEMINI)) {
                val wavBytes = GroqWhisperTranscriber.buildWavBytes(utterance.pcmBytes)
                val gemResult = container.geminiRepository.transcribeAudioWav(wavBytes, langMode)
                if (!isServiceActive || captureEpoch != activeTurnId.get()) return
                gemResult.onSuccess { text ->
                    val cleaned = text.trim()
                    if (cleaned.isNotBlank()) {
                        val isMl = langMode == SecurePrefsManager.STT_LANG_ML ||
                            BilingualTextSplitter.containsMalayalam(cleaned)
                        lastLanguageWasMalayalam = isMl
                        JarvisAgentBus.updateState {
                            it.copy(lastSttEngine = "gemini", sttBannerMessage = null)
                        }
                        handleRecognizedUtterance(
                            utterance = cleaned,
                            engineLabel = "gemini:$langMode",
                            floor = floor,
                            gate = gate,
                            speechRatioPct = speechPct,
                            detectedLang = if (isMl) "ml" else "en",
                            retriedEn = false,
                            gainApplied = gain
                        )
                        return
                    } else {
                        reasons.add("Gemini returned empty transcript")
                    }
                }.onFailure { err ->
                    reasons.add("Gemini: ${err.message?.take(48) ?: "failed"}")
                }
            } else {
                val rem = container.rateLimitManager.remainingCooldownSeconds(RateLimitedProvider.GEMINI)
                reasons.add("Gemini cooling down (${rem}s)")
            }
        } else {
            reasons.add("Gemini key missing")
        }

        // 3. Offline Vosk fallback
        val voskText = voskPrecheckText ?: if (voskReady) {
            container.voskSttEngine.transcribePcm(utterance.pcmBytes)
        } else {
            reasons.add("Vosk missing")
            null
        }
        if (!isServiceActive || captureEpoch != activeTurnId.get()) return
        if (!VoskSttEngine.isEmptyOrUnknown(voskText)) {
            val finalVosk = voskText!!.trim()
            lastLanguageWasMalayalam = false
            JarvisAgentBus.updateState {
                it.copy(lastSttEngine = "vosk", sttBannerMessage = reasons.joinToString(" | ").ifBlank { null })
            }
            handleRecognizedUtterance(
                utterance = finalVosk,
                engineLabel = "vosk:offline",
                floor = floor,
                gate = gate,
                speechRatioPct = speechPct,
                detectedLang = "en",
                retriedEn = false,
                gainApplied = gain
            )
            return
        } else if (voskText != null) {
            reasons.add("Vosk heard nothing clear")
        }

        // 4. Every engine unavailable — never stay silent
        if (container.prefs.allowSpeechRecognizerFallback) {
            startOptInSpeechRecognizer()
            return
        }

        val banner = reasons.joinToString(" • ").ifBlank { "All voice engines unavailable." }
        val rlSummary = container.rateLimitManager.debugSummary()
        Log.w(TAG, "All STT engines unavailable: $banner | $rlSummary")
        JarvisAgentBus.updateState {
            it.copy(
                lastSttEngine = "none",
                sttBannerMessage = banner,
                statusText = banner,
                rateLimitSummary = rlSummary
            )
        }
        JarvisAgentBus.recordDebugTurn(
            DebugTurnEntry(
                sttRaw = "",
                engine = "none",
                routedAction = "stt_unavailable",
                reply = banner.take(60),
                ttsEngine = JarvisAgentBus.state.value.lastTtsEngine,
                floor = floor,
                gate = gate,
                rateLimitState = rlSummary,
                gainApplied = gain
            )
        )

        val now = System.currentTimeMillis()
        if (now - lastUnavailableNoticeAtMs >= UNAVAILABLE_NOTICE_COOLDOWN_MS) {
            lastUnavailableNoticeAtMs = now
            val groqRem = container.rateLimitManager.remainingCooldownSeconds(RateLimitedProvider.GROQ)
            val spokenNotice = when {
                groqRem > 0L && !container.prefs.hasApiKey() ->
                    "Voice service rate limited for ${formatMinutesOrSeconds(groqRem)}, and no backup engine is ready."
                groqRem > 0L ->
                    "All voice services are unavailable right now. Groq resets in ${formatMinutesOrSeconds(groqRem)}."
                else ->
                    "Voice recognition is unavailable right now. Check your API keys or offline Vosk model."
            }
            val noticeTurn = activeTurnId.incrementAndGet()
            speakThenCooldown(spokenNotice, turnId = noticeTurn, forceLocal = true)
        }
    }

    private fun formatMinutesOrSeconds(sec: Long): String {
        return if (sec >= 120L) "${(sec + 59L) / 60L} minutes" else "$sec seconds"
    }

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
                        gate = continuousListener?.telemetry?.value?.speechGate?.toInt() ?: 120,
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
                val isMl = langSpec.mode == "ml" || BilingualTextSplitter.containsMalayalam(text)
                lastLanguageWasMalayalam = isMl
                handleRecognizedUtterance(
                    utterance = text,
                    engineLabel = "sr_optin:${langSpec.fallbackLocale}",
                    floor = continuousListener?.telemetry?.value?.noiseFloor?.toInt() ?: 0,
                    gate = continuousListener?.telemetry?.value?.speechGate?.toInt() ?: 120,
                    speechRatioPct = 100,
                    detectedLang = if (isMl) "ml" else "en",
                    retriedEn = false,
                    gainApplied = 1.0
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
        gate: Int,
        speechRatioPct: Int,
        detectedLang: String,
        retriedEn: Boolean,
        gainApplied: Double
    ) {
        val turnId = activeTurnId.incrementAndGet()
        val container = (application as App).container
        val rlSummary = container.rateLimitManager.debugSummary()
        cancelTtsRearmWatchdog()
        cancelScheduledCue()
        container.speechManager.stopSpeaking(reason = "new_turn", caller = "JarvisForegroundService.handleRecognizedUtterance")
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
            speakThenCooldown(
                text = "Stopped.",
                turnId = turnId,
                forceLocal = true,
                debugContext = PendingDebugTurn(
                    utterance, engineLabel, "stop_agent", floor, gate, speechRatioPct,
                    detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                )
            )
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
                    speakThenCooldown(
                        text = memResult.spokenReply,
                        turnId = turnId,
                        forceLocal = true,
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, memResult.tag, floor, gate, speechRatioPct,
                            redactedReply = safeReply, detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                    return@launch
                }
                MemoryFastPath.MemoryFastPathResult.NotMatched -> Unit
            }

            // 1. Deterministic fast-path with ambiguity disambiguation
            when (val fastRes = container.intentFastPath.matchResult(utterance)) {
                is FastPathResult.Ambiguous -> {
                    if (turnId != activeTurnId.get()) return@launch
                    JarvisAgentBus.recordTurn(utterance, fastRes.spokenQuestion)
                    container.conversationBuffer.recordTurn(turnId, utterance, fastRes.spokenQuestion)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "ambiguous_app",
                            lastReply = fastRes.spokenQuestion,
                            statusText = fastRes.spokenQuestion
                        )
                    }
                    speakThenCooldown(
                        text = fastRes.spokenQuestion,
                        turnId = turnId,
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, "ambiguous_app", floor, gate, speechRatioPct,
                            detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                    return@launch
                }

                is FastPathResult.Matched -> {
                    val fastCommand = fastRes.command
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
                        speakThenCooldown(
                            text = "Stopped.",
                            turnId = turnId,
                            forceLocal = true,
                            debugContext = PendingDebugTurn(
                                utterance, engineLabel, "fast:stop", floor, gate, speechRatioPct,
                                detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                            )
                        )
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
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, actionLabel, floor, gate, speechRatioPct,
                            detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                    return@launch
                }

                FastPathResult.NotMatched -> Unit
            }

            // 1b. Skip LLM when IntentFastPath didn't match and transcript has fewer than 2 words
            val wordCount = countWords(utterance)
            if (wordCount < 2) {
                val reply = if (lastLanguageWasMalayalam || container.prefs.sttLanguageMode == "ml") {
                    "എനിക്ക് മനസ്സിലായില്ല."
                } else {
                    "Say that again."
                }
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
                    debugContext = PendingDebugTurn(
                        utterance, engineLabel, "short_ignored($wordCount w)", floor, gate, speechRatioPct,
                        detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                    )
                )
                return@launch
            }

            // 2. LLM routing via Groq ActionRouter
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
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, result.action.wireName, floor, gate, speechRatioPct,
                            detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                }

                is ActionRouteResult.PlainText -> {
                    val fullText = route.text
                    val spokenText = trimSpokenReplyIfLong(fullText)
                    JarvisAgentBus.recordTurn(utterance, fullText)
                    container.conversationBuffer.recordTurn(turnId, utterance, fullText)
                    JarvisAgentBus.updateState {
                        it.copy(
                            isRouting = false,
                            lastActionWireName = "speak_only",
                            lastReply = fullText,
                            statusText = spokenText
                        )
                    }
                    speakThenCooldown(
                        text = spokenText,
                        turnId = turnId,
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, "speak_only", floor, gate, speechRatioPct,
                            detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                }

                is ActionRouteResult.Unavailable -> {
                    val groqRem = container.rateLimitManager.remainingCooldownSeconds(RateLimitedProvider.GROQ)
                    val msg = if (groqRem > 0L) {
                        "Voice routing is cooling down for ${formatMinutesOrSeconds(groqRem)}. Try an offline command like open Chrome."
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
                        debugContext = PendingDebugTurn(
                            utterance, engineLabel, "unavailable:${route.reason.take(24)}", floor, gate, speechRatioPct,
                            detectedLang = detectedLang, retriedEn = retriedEn, gainApplied = gainApplied
                        )
                    )
                }
            }
        }
    }

    /**
     * If a plain-text reply exceeds 25 words, speaks a short summary (~20 words) plus
     * "Details are on screen." while keeping the full text visible in chat/lastReply.
     */
    private fun trimSpokenReplyIfLong(fullText: String): String {
        val trimmed = fullText.trim()
        val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size <= MAX_SPOKEN_WORDS) return trimmed
        val firstSentence = trimmed.split(Regex("(?<=[.!?])\\s+")).firstOrNull()?.trim().orEmpty()
        val firstWords = firstSentence.split(Regex("\\s+")).filter { it.isNotBlank() }
        val summary = if (firstWords.size in 4..MAX_SPOKEN_WORDS) {
            firstSentence
        } else {
            words.take(20).joinToString(" ").trimEnd(',', ';', ':', '-') + "."
        }
        return "$summary Details are on screen."
    }

    private data class PendingDebugTurn(
        val sttRaw: String,
        val engine: String,
        val routedAction: String,
        val floor: Int,
        val gate: Int,
        val speechRatioPct: Int,
        val redactedReply: String? = null,
        val detectedLang: String = "",
        val retriedEn: Boolean = false,
        val gainApplied: Double = 1.0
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
                    val loggedReply = debugContext.redactedReply ?: text
                    Log.i(
                        ROUTING_LOG_TAG,
                        "TURN stt=\"${debugContext.sttRaw.replace('\n', ' ').take(100)}\" " +
                            "sttEngine=${debugContext.engine} detLang=${debugContext.detectedLang.ifBlank { "?" }} " +
                            "retryEn=${debugContext.retriedEn} gain=${"%.2f".format(Locale.US, debugContext.gainApplied)}x " +
                            "action=${debugContext.routedAction} " +
                            "reply=\"${loggedReply.replace('\n', ' ').take(120)}\" " +
                            "tts=$usedTts floor=${debugContext.floor} gate=${debugContext.gate} " +
                            "speech=${debugContext.speechRatioPct}% $rl"
                    )
                    JarvisAgentBus.recordDebugTurn(
                        DebugTurnEntry(
                            sttRaw = debugContext.sttRaw,
                            engine = debugContext.engine,
                            routedAction = debugContext.routedAction,
                            reply = loggedReply,
                            ttsEngine = usedTts,
                            floor = debugContext.floor,
                            gate = debugContext.gate,
                            rateLimitState = rl,
                            detectedLang = debugContext.detectedLang,
                            retriedEn = debugContext.retriedEn,
                            gainApplied = debugContext.gainApplied
                        )
                    )
                }
                if (turnId == activeTurnId.get()) {
                    JarvisAgentBus.updateState {
                        it.copy(isSpeaking = false, rateLimitSummary = rl)
                    }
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

        continuousListener?.setTtsPlaying(true, POST_TTS_COOLDOWN_MS)
        JarvisAgentBus.updateState { it.copy(isSpeaking = true, lastTtsFinal = text) }

        cancelTtsRearmWatchdog()
        // Generous safety rearm only (never clips a 40-word reply or fires during normal synthesis/drain)
        val watchdogMs = (text.trim().length * 110L + 15_000L).coerceAtLeast(20_000L)
        val watchdog = Runnable {
            ttsRearmWatchdog = null
            if (turnId == activeTurnId.get()) {
                Log.w(TAG, "Service TTS safety rearm fired after ${watchdogMs}ms — releasing half-duplex")
                container.speechManager.stopSpeaking(reason = "service_safety_timeout", caller = "JarvisForegroundService.ttsRearmWatchdog")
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
        private const val ROUTING_LOG_TAG = "KairosDebug"
        private const val CHANNEL_ID = "kairos_jarvis_voice"
        private const val NOTIFICATION_ID = 4207
        const val ACTION_STOP_AGENT = "com.adhdcompanion.focus.ACTION_STOP_AGENT"
        const val ACTION_STOP_SERVICE = "com.adhdcompanion.focus.ACTION_STOP_SERVICE"
        const val ACTION_BARGE_IN = "com.adhdcompanion.focus.ACTION_BARGE_IN"
        const val ACTION_SET_BARGE_IN_ENABLED = "com.adhdcompanion.focus.ACTION_SET_BARGE_IN_ENABLED"
        const val EXTRA_BARGE_IN_ENABLED = "extra_barge_in_enabled"

        private const val POST_TTS_COOLDOWN_MS = ContinuousListener.POST_TTS_COOLDOWN_MS
        private const val SHORT_CLIP_CLOUD_MIN_MS = 700L
        private const val SHORT_CLIP_NO_VOSK_UPLOAD_MIN_MS = 450L
        private const val MAX_SPOKEN_WORDS = 25
        private const val UNAVAILABLE_NOTICE_COOLDOWN_MS = 20_000L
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

        fun setBargeInByVoiceEnabled(context: Context, enabled: Boolean) {
            if (!JarvisAgentBus.state.value.isServiceRunning) return
            val intent = Intent(context, JarvisForegroundService::class.java).apply {
                action = ACTION_SET_BARGE_IN_ENABLED
                putExtra(EXTRA_BARGE_IN_ENABLED, enabled)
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
