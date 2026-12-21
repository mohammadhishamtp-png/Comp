package com.adhdcompanion.focus.tts

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Base64
import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.data.remote.GeminiRepository
import com.adhdcompanion.focus.jarvis.JarvisAgentBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified speech output facade coordinating [TtsManager] (bilingual `sonnx` / Custom HTTP /
 * Speechify), Gemini TTS, and scored local Android `TextToSpeech` (`en-IN` / `ml-IN`).
 *
 * Phase 1b guarantees:
 * - Initializes Android TTS in the background (`warmUpAndroidTtsAsync`); watchdog never fires during init.
 * - Replaces fixed watchdogs with length-based timeout (`len * 80ms + 3000ms`, no low cap).
 * - Traceable `stopSpeaking(reason, caller)` logs every stop under `KairosTTS`.
 * - Logs `"TTS done engine=... played=Xms expected=Yms"` or `"TTS CUT reason=... played=Xms expected=Yms"`.
 * - Transient audio focus pauses/ducks and resumes (4 s window); only permanent loss stops speech.
 * - Matches locale for non-Latin / non-Malayalam scripts when falling back from `sonnx`.
 */
class SpeechManager(
    private val context: Context,
    private val geminiRepository: GeminiRepository,
    private val prefs: SecurePrefsManager,
    private val ttsManager: TtsManager = TtsManager(context, prefs),
    private val audioFocusCoordinator: AudioFocusCoordinator = AudioFocusCoordinator(context),
    private val cueManager: CueManager = CueManager(prefs)
) {
    @Volatile
    private var androidTts: TextToSpeech? = null
    @Volatile
    private var androidTtsReady = false
    private val androidInitStarted = AtomicBoolean(false)

    private var pendingSegments: List<BilingualTextSplitter.ScriptSegment>? = null
    private var pendingNextIndex: Int = 0
    private var pendingOnDone: (() -> Unit)? = null
    private var pendingTurnId: Long = -1L
    private var pendingUtteranceId: String? = null
    private var pendingWatchdog: Runnable? = null
    private var pendingReleaseFocusOnEnd: Boolean = true
    private var androidReplyStartMs: Long = 0L
    private var androidExpectedMs: Long = 0L
    private var androidPausedByFocus: Boolean = false
    private var pausedResumeIndex: Int = -1

    private val fileSynthCallbacks = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private var mediaPlayer: MediaPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main)
    private val turnSeq = AtomicLong(1000L)
    private val latestRequestTurn = AtomicLong(-1L)
    private val speakingFlag = AtomicBoolean(false)

    init {
        warmUpAndroidTtsAsync()
    }

    /**
     * Initializes Android `TextToSpeech` off the main thread so service startup and UI never stall.
     * Safe to call repeatedly.
     */
    fun warmUpAndroidTtsAsync() {
        if (!androidInitStarted.compareAndSet(false, true)) return
        Thread({
            try {
                val instance = TextToSpeech(context.applicationContext) { status ->
                    mainHandler.post {
                        androidTtsReady = status == TextToSpeech.SUCCESS
                        Log.i(TAG, "Android TTS background init status=$status ready=$androidTtsReady")
                        if (androidTtsReady) {
                            runCatching { androidTts?.setAudioAttributes(audioFocusCoordinator.speechAudioAttributes) }
                            androidTts?.language = Locale.getDefault()
                            androidTts?.setSpeechRate(0.98f)
                            androidTts?.setOnUtteranceProgressListener(buildUtteranceListener())
                            cancelPendingWatchdog()
                            val queued = pendingSegments
                            val queuedDone = pendingOnDone
                            val queuedTurn = pendingTurnId
                            val queuedIdx = pendingNextIndex
                            val queuedRelease = pendingReleaseFocusOnEnd
                            if (!queued.isNullOrEmpty() && queuedTurn == latestRequestTurn.get()) {
                                pendingSegments = null
                                audioFocusCoordinator.requestPlaybackFocus(queuedTurn, buildAndroidFocusCallbacks(queuedTurn))
                                speakAndroidSegmentsSequentially(queued, queuedIdx, queuedTurn, queuedDone, queuedRelease)
                            }
                        } else {
                            cancelPendingWatchdog()
                            pendingSegments = null
                            val cb = pendingOnDone
                            pendingOnDone = null
                            pendingTurnId = -1L
                            speakingFlag.set(false)
                            audioFocusCoordinator.abandonAll()
                            cb?.invoke()
                        }
                    }
                }
                androidTts = instance
            } catch (t: Throwable) {
                Log.e(TAG, "Android TTS background init failed: ${t.message}", t)
                androidInitStarted.set(false)
            }
        }, "KairosAndroidTtsInit").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildUtteranceListener() = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) {
            if (utteranceId != null) {
                fileSynthCallbacks.remove(utteranceId)?.let { cb ->
                    mainHandler.post { cb(true) }
                    return
                }
            }
            if (utteranceId == pendingUtteranceId) {
                finishAndroidUtterance()
            }
        }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            if (utteranceId != null) {
                fileSynthCallbacks.remove(utteranceId)?.let { cb ->
                    mainHandler.post { cb(false) }
                    return
                }
            }
            if (utteranceId == pendingUtteranceId) {
                finishAndroidUtterance()
            }
        }
        override fun onError(utteranceId: String?, errorCode: Int) {
            Log.w(TAG, "Android TTS utterance error=$errorCode id=$utteranceId")
            if (utteranceId != null) {
                fileSynthCallbacks.remove(utteranceId)?.let { cb ->
                    mainHandler.post { cb(false) }
                    return
                }
            }
            if (utteranceId == pendingUtteranceId) {
                finishAndroidUtterance()
            }
        }
    }

    private fun buildAndroidFocusCallbacks(turnId: Long): AudioFocusCoordinator.FocusCallbacks {
        return object : AudioFocusCoordinator.FocusCallbacks {
            override fun onPermanentLoss() {
                if (turnId == latestRequestTurn.get()) {
                    stopSpeaking(reason = "permanent_audio_focus_loss", caller = "SpeechManager.androidTts")
                }
            }

            override fun onPauseTransient() {
                if (turnId != latestRequestTurn.get()) return
                androidPausedByFocus = true
                // Pause cleanly between chunks; remember current chunk index so we resume it on focus gain
                pausedResumeIndex = pendingNextIndex
                mediaPlayer?.let { mp ->
                    runCatching { if (mp.isPlaying) mp.pause() }
                }
                Log.i(TAG, "SpeechManager paused for transient focus loss turnId=$turnId resumeIdx=$pausedResumeIndex")
            }

            override fun onDuck(ducked: Boolean) {
                if (turnId != latestRequestTurn.get()) return
                mediaPlayer?.let { mp ->
                    val vol = if (ducked) DUCK_VOLUME else 1.0f
                    runCatching { mp.setVolume(vol, vol) }
                }
                Log.i(TAG, "SpeechManager ducked=$ducked turnId=$turnId")
            }

            override fun onResumeFromTransient() {
                if (turnId != latestRequestTurn.get()) return
                if (!androidPausedByFocus) return
                androidPausedByFocus = false
                mediaPlayer?.let { mp ->
                    runCatching { if (!mp.isPlaying) mp.start() }
                    return
                }
                val segs = pendingSegments
                val cb = pendingOnDone
                val idx = pausedResumeIndex.coerceAtLeast(0)
                val release = pendingReleaseFocusOnEnd
                pausedResumeIndex = -1
                if (!segs.isNullOrEmpty() && idx < segs.size && pendingUtteranceId == null) {
                    speakAndroidSegmentsSequentially(segs, idx, turnId, cb, release)
                }
            }
        }
    }

    fun isSpeaking(): Boolean = speakingFlag.get()

    private fun cancelPendingWatchdog() {
        val w = pendingWatchdog ?: return
        pendingWatchdog = null
        mainHandler.removeCallbacks(w)
    }

    private fun armPendingWatchdog(timeoutMs: Long, reason: String, onTimeout: () -> Unit) {
        cancelPendingWatchdog()
        val w = Runnable {
            pendingWatchdog = null
            Log.w(TAG, "Android TTS length watchdog fired after ${timeoutMs}ms ($reason)")
            onTimeout()
        }
        pendingWatchdog = w
        mainHandler.postDelayed(w, timeoutMs)
    }

    private fun finishAndroidUtterance() {
        cancelPendingWatchdog()
        val cb = pendingOnDone
        val finishedTurn = pendingTurnId
        pendingOnDone = null
        pendingUtteranceId = null
        pendingTurnId = -1L
        if (finishedTurn == latestRequestTurn.get()) {
            mainHandler.post { cb?.invoke() }
        } else {
            speakingFlag.set(false)
            audioFocusCoordinator.abandonAll()
        }
    }

    fun speak(text: String, onDone: (() -> Unit)? = null) {
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isBlank()) {
            onDone?.invoke()
            return
        }
        val turnId = turnSeq.incrementAndGet()
        latestRequestTurn.set(turnId)
        speakingFlag.set(true)

        if (ttsManager.shouldUseCloudTts(cleaned, forceLocal = false)) {
            ttsManager.speakCloudOrFallback(
                rawText = cleaned,
                forceLocal = false,
                turnId = turnId,
                onFallbackLocal = { fallbackText ->
                    if (turnId == latestRequestTurn.get()) {
                        speakBilingualAndroid(fallbackText, turnId, onDone)
                    } else {
                        speakingFlag.set(false)
                        audioFocusCoordinator.abandonAll()
                    }
                },
                onFallbackSegment = { seg, segDone ->
                    speakSingleAndroidSegment(seg, turnId, segDone)
                },
                onDone = {
                    if (turnId == latestRequestTurn.get()) {
                        speakingFlag.set(false)
                        cueManager.markTtsPlaybackEnded()
                        onDone?.invoke()
                    }
                }
            )
            return
        }

        val wantsGemini = prefs.voicePreference == SecurePrefsManager.VOICE_GEMINI_WITH_FALLBACK &&
            prefs.hasApiKey()

        if (!wantsGemini) {
            speakBilingualAndroid(cleaned, turnId, onDone)
            return
        }

        scope.launch {
            val audio = runCatching { geminiRepository.generateSpeechAudio(cleaned) }.getOrNull()
            if (turnId != latestRequestTurn.get()) return@launch
            if (audio?.data != null) {
                val played = playBase64Audio(audio.data, audio.mimeType ?: "audio/mpeg", turnId, onDone)
                if (!played && turnId == latestRequestTurn.get()) {
                    speakBilingualAndroid(cleaned, turnId, onDone)
                }
            } else {
                speakBilingualAndroid(cleaned, turnId, onDone)
            }
        }
    }

    fun speakSmart(
        text: String,
        forceLocal: Boolean = false,
        turnId: Long = turnSeq.incrementAndGet(),
        onDone: (() -> Unit)? = null
    ) {
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isBlank()) {
            onDone?.invoke()
            return
        }
        latestRequestTurn.set(turnId)
        speakingFlag.set(true)

        if (forceLocal || !ttsManager.shouldUseCloudTts(cleaned, forceLocal = false)) {
            speakBilingualAndroid(cleaned, turnId, onDone)
            return
        }
        ttsManager.speakCloudOrFallback(
            rawText = cleaned,
            forceLocal = false,
            turnId = turnId,
            onFallbackLocal = { fallbackText ->
                if (turnId == latestRequestTurn.get()) {
                    speakBilingualAndroid(fallbackText, turnId, onDone)
                } else {
                    speakingFlag.set(false)
                    audioFocusCoordinator.abandonAll()
                }
            },
            onFallbackSegment = { seg, segDone ->
                speakSingleAndroidSegment(seg, turnId, segDone)
            },
            onDone = {
                if (turnId == latestRequestTurn.get()) {
                    speakingFlag.set(false)
                    cueManager.markTtsPlaybackEnded()
                    onDone?.invoke()
                }
            }
        )
    }

    fun speakNativeOnly(text: String, onDone: (() -> Unit)? = null) {
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isBlank()) {
            onDone?.invoke()
            return
        }
        val turnId = turnSeq.incrementAndGet()
        latestRequestTurn.set(turnId)
        speakingFlag.set(true)
        speakBilingualAndroid(cleaned, turnId, onDone)
    }

    fun testAndroidVoice(sampleText: String, onResult: (Boolean, String) -> Unit) {
        val tts = androidTts
        if (tts == null || !androidTtsReady) {
            warmUpAndroidTtsAsync()
            onResult(false, "FAIL: Android TTS engine still initializing — try again in a second.")
            return
        }
        val turnId = turnSeq.incrementAndGet()
        latestRequestTurn.set(turnId)
        speakingFlag.set(true)
        val voiceName = applyBestVoiceForSegment(tts, sampleText, isMalayalam = false) ?: "default"
        val utteranceId = "kairos_test_${System.currentTimeMillis()}"
        pendingUtteranceId = utteranceId
        pendingTurnId = turnId
        androidReplyStartMs = System.currentTimeMillis()
        androidExpectedMs = estimateExpectedSpeechDurationMs(sampleText)
        pendingOnDone = {
            val played = (System.currentTimeMillis() - androidReplyStartMs).coerceAtLeast(0L)
            Log.i(TAG, "TTS done engine=android played=${played}ms expected=${androidExpectedMs}ms")
            audioFocusCoordinator.abandonAll()
            speakingFlag.set(false)
            cueManager.markTtsPlaybackEnded()
            onResult(true, "PASS ($voiceName)")
        }
        audioFocusCoordinator.requestPlaybackFocus(turnId, buildAndroidFocusCallbacks(turnId))
        armPendingWatchdog(estimateUtteranceTimeoutMs(sampleText), "testAndroidVoice") {
            if (pendingUtteranceId == utteranceId) {
                pendingUtteranceId = null
                pendingOnDone = null
                pendingTurnId = -1L
                speakingFlag.set(false)
                audioFocusCoordinator.abandonAll()
                onResult(false, "FAIL: Android TTS timed out")
            }
        }
        val status = tts.speak(sampleText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (status == TextToSpeech.ERROR) {
            cancelPendingWatchdog()
            audioFocusCoordinator.abandonAll()
            pendingUtteranceId = null
            pendingOnDone = null
            pendingTurnId = -1L
            speakingFlag.set(false)
            onResult(false, "FAIL: Android TTS returned ERROR")
        }
    }

    fun synthesizeToWavFile(text: String, outFile: File, onResult: (Boolean) -> Unit) {
        val cleaned = sanitizeForSpeech(text)
        val tts = androidTts
        if (tts == null || !androidTtsReady || cleaned.isBlank()) {
            mainHandler.post { onResult(false) }
            return
        }
        applyBestVoiceForSegment(tts, cleaned, BilingualTextSplitter.containsMalayalam(cleaned))
        outFile.parentFile?.mkdirs()
        val utteranceId = "kairos_synth_${System.currentTimeMillis()}"
        fileSynthCallbacks[utteranceId] = onResult
        val status = tts.synthesizeToFile(cleaned, null, outFile, utteranceId)
        if (status == TextToSpeech.ERROR) {
            fileSynthCallbacks.remove(utteranceId)
            mainHandler.post { onResult(false) }
        }
    }

    private fun speakSingleAndroidSegment(
        segment: BilingualTextSplitter.ScriptSegment,
        turnId: Long,
        onSegmentDone: () -> Unit
    ) {
        val tts = androidTts
        if (tts == null || !androidTtsReady || turnId != latestRequestTurn.get()) {
            onSegmentDone()
            return
        }
        val settled = AtomicBoolean(false)
        val completeOnce = {
            if (settled.compareAndSet(false, true)) {
                cancelPendingWatchdog()
                onSegmentDone()
            }
        }
        applyBestVoiceForSegment(tts, segment.text, segment.isMalayalam)
        val utteranceId = "kairos_seg_${turnId}_${System.currentTimeMillis()}"
        pendingUtteranceId = utteranceId
        pendingTurnId = turnId
        pendingOnDone = completeOnce
        val timeoutMs = estimateUtteranceTimeoutMs(segment.text)
        armPendingWatchdog(timeoutMs, "segmentFallback") {
            if (pendingUtteranceId == utteranceId) {
                pendingUtteranceId = null
                pendingOnDone = null
                pendingTurnId = -1L
            }
            completeOnce()
        }
        val result = tts.speak(segment.text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            pendingUtteranceId = null
            pendingOnDone = null
            pendingTurnId = -1L
            completeOnce()
        }
    }

    private fun speakBilingualAndroid(text: String, turnId: Long, onDone: (() -> Unit)?) {
        JarvisAgentBus.updateState { it.copy(lastTtsEngine = "android") }
        val segments = BilingualTextSplitter.splitSentenceChunks(text, maxWords = 18)
        if (segments.isEmpty()) {
            speakingFlag.set(false)
            audioFocusCoordinator.abandonAll()
            mainHandler.post { onDone?.invoke() }
            return
        }
        androidReplyStartMs = System.currentTimeMillis()
        androidExpectedMs = estimateExpectedSpeechDurationMs(text)
        androidPausedByFocus = false
        pausedResumeIndex = -1
        pendingSegments = segments
        pendingNextIndex = 0
        pendingOnDone = onDone
        pendingTurnId = turnId
        pendingReleaseFocusOnEnd = true

        if (!androidTtsReady || androidTts == null) {
            // Queue cleanly without arming any watchdog during background init
            Log.i(TAG, "Android TTS initializing — queued turnId=$turnId (${segments.size} segments) with NO init watchdog")
            warmUpAndroidTtsAsync()
            return
        }
        audioFocusCoordinator.requestPlaybackFocus(turnId, buildAndroidFocusCallbacks(turnId))
        speakAndroidSegmentsSequentially(segments, 0, turnId, onDone, releaseFocusOnEnd = true)
    }

    private fun speakAndroidSegmentsSequentially(
        segments: List<BilingualTextSplitter.ScriptSegment>,
        index: Int,
        turnId: Long,
        onDone: (() -> Unit)?,
        releaseFocusOnEnd: Boolean
    ) {
        if (turnId != latestRequestTurn.get()) {
            speakingFlag.set(false)
            if (releaseFocusOnEnd) audioFocusCoordinator.abandonAll()
            return
        }
        if (androidPausedByFocus) {
            pausedResumeIndex = index
            pendingNextIndex = index
            Log.i(TAG, "Android TTS paused before segment=$index/${segments.size} awaiting focus return")
            return
        }
        if (index >= segments.size) {
            cancelPendingWatchdog()
            val played = if (androidReplyStartMs > 0L) (System.currentTimeMillis() - androidReplyStartMs).coerceAtLeast(0L) else 0L
            Log.i(TAG, "TTS done engine=android played=${played}ms expected=${androidExpectedMs}ms segments=${segments.size}")
            pendingSegments = null
            pendingNextIndex = 0
            if (releaseFocusOnEnd) audioFocusCoordinator.abandonAll()
            speakingFlag.set(false)
            cueManager.markTtsPlaybackEnded()
            mainHandler.post { onDone?.invoke() }
            return
        }
        val tts = androidTts
        if (tts == null || !androidTtsReady) {
            cancelPendingWatchdog()
            if (releaseFocusOnEnd) audioFocusCoordinator.abandonAll()
            speakingFlag.set(false)
            mainHandler.post { onDone?.invoke() }
            return
        }

        val seg = segments[index]
        pendingSegments = segments
        pendingNextIndex = index
        pendingReleaseFocusOnEnd = releaseFocusOnEnd
        applyBestVoiceForSegment(tts, seg.text, seg.isMalayalam)
        val utteranceId = "kairos_tts_${turnId}_${index}_${System.currentTimeMillis()}"
        pendingUtteranceId = utteranceId
        pendingTurnId = turnId
        pendingOnDone = {
            if (androidPausedByFocus) {
                pausedResumeIndex = index + 1
                pendingNextIndex = index + 1
                Log.i(TAG, "Android TTS paused after segment=$index awaiting focus return")
            } else {
                speakAndroidSegmentsSequentially(segments, index + 1, turnId, onDone, releaseFocusOnEnd)
            }
        }
        armPendingWatchdog(estimateUtteranceTimeoutMs(seg.text), "androidSegment-$index") {
            if (pendingUtteranceId == utteranceId) {
                pendingUtteranceId = null
                pendingOnDone = null
                pendingTurnId = -1L
                speakAndroidSegmentsSequentially(segments, index + 1, turnId, onDone, releaseFocusOnEnd)
            }
        }
        val result = tts.speak(seg.text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            cancelPendingWatchdog()
            pendingUtteranceId = null
            pendingOnDone = null
            pendingTurnId = -1L
            speakAndroidSegmentsSequentially(segments, index + 1, turnId, onDone, releaseFocusOnEnd)
        }
    }

    /** Length-based Android TTS timeout: ~80 ms per char + 3 s (no low fixed cap). */
    private fun estimateUtteranceTimeoutMs(text: String): Long {
        val len = text.trim().length
        return (len * 80L + 3_000L).coerceAtLeast(3_500L)
    }

    private fun estimateExpectedSpeechDurationMs(text: String): Long {
        val len = text.trim().length
        return (len * 65L).coerceAtLeast(400L)
    }

    private fun applyBestVoiceForSegment(tts: TextToSpeech, text: String, isMalayalam: Boolean): String? {
        val scriptLocale = BilingualTextSplitter.detectFallbackLocaleForScript(text)
        val preferredLocale = when {
            isMalayalam -> Locale("ml", "IN")
            scriptLocale != null -> scriptLocale
            else -> Locale("en", "IN")
        }
        return runCatching {
            val bestVoice = selectBestVoice(tts, preferredLocale)
            if (bestVoice != null) {
                tts.voice = bestVoice
                tts.setSpeechRate(if (isMalayalam) 0.94f else 0.98f)
                tts.setPitch(1.0f)
                bestVoice.name
            } else {
                val res = tts.setLanguage(preferredLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = if (isMalayalam) Locale("ml") else Locale.getDefault()
                }
                tts.setSpeechRate(if (isMalayalam) 0.94f else 0.98f)
                tts.setPitch(1.0f)
                preferredLocale.toLanguageTag()
            }
        }.onFailure { err ->
            Log.w(TAG, "Voice selection fallback: ${err.message}")
        }.getOrNull()
    }

    private fun selectBestVoice(tts: TextToSpeech, target: Locale): Voice? {
        val voices = runCatching { tts.voices }.getOrNull()?.toList().orEmpty()
        if (voices.isEmpty()) return null

        val targetLang = target.language.lowercase(Locale.US)
        val targetCountry = target.country.lowercase(Locale.US)

        val candidates = voices.filter { v ->
            val vLang = v.locale?.language?.lowercase(Locale.US).orEmpty()
            vLang == targetLang || (targetLang == "en" && vLang == "en")
        }
        if (candidates.isEmpty()) return null

        return candidates.maxByOrNull { voice ->
            var score = 0
            val vCountry = voice.locale?.country?.lowercase(Locale.US).orEmpty()
            val vName = voice.name.lowercase(Locale.US)

            score += when {
                vCountry == targetCountry && targetCountry.isNotEmpty() -> 400
                targetLang == "en" && (vCountry == "us" || vCountry == "gb") -> 250
                else -> 120
            }
            score += when {
                voice.quality >= Voice.QUALITY_VERY_HIGH -> 350
                voice.quality >= Voice.QUALITY_HIGH -> 250
                voice.quality >= Voice.QUALITY_NORMAL -> 120
                else -> 0
            }
            if (!voice.isNetworkConnectionRequired) score += 60
            if (vName.contains("neural") || vName.contains("wavenet") || vName.contains("network") || vName.contains("x-")) {
                score += 80
            }
            if (vName.contains("espeak") || vName.contains("pico") || vName.contains("robot") || vName.contains("compact")) {
                score -= 500
            }
            score
        }
    }

    private fun playBase64Audio(
        base64Data: String,
        mimeType: String,
        turnId: Long,
        onDone: (() -> Unit)?
    ): Boolean {
        return try {
            val decoded = Base64.decode(base64Data, Base64.DEFAULT)
            val lowerMime = mimeType.lowercase(Locale.US)
            val isRawPcm = lowerMime.contains("l16") || lowerMime.contains("pcm")
            val bytes: ByteArray
            val extension: String
            if (isRawPcm) {
                val sampleRate = parseSampleRate(lowerMime)
                bytes = pcm16MonoToWav(decoded, sampleRate)
                extension = "wav"
            } else {
                bytes = decoded
                extension = if (lowerMime.contains("wav") || lowerMime.contains("wave")) "wav" else "mp3"
            }

            val tempFile = File.createTempFile("gemini_tts_", ".$extension", context.cacheDir)
            FileOutputStream(tempFile).use { it.write(bytes) }

            releaseLocalMediaPlayer()
            audioFocusCoordinator.requestPlaybackFocus(turnId, buildAndroidFocusCallbacks(turnId))
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(audioFocusCoordinator.speechAudioAttributes)
                setDataSource(tempFile.absolutePath)
                setOnCompletionListener { mp ->
                    val played = if (androidReplyStartMs > 0L) (System.currentTimeMillis() - androidReplyStartMs).coerceAtLeast(0L) else 0L
                    Log.i(TAG, "TTS done engine=gemini played=${played}ms expected=${androidExpectedMs}ms")
                    tempFile.delete()
                    runCatching { mp.reset() }
                    runCatching { mp.release() }
                    if (mediaPlayer === mp) mediaPlayer = null
                    audioFocusCoordinator.abandonAll()
                    if (turnId == latestRequestTurn.get()) {
                        speakingFlag.set(false)
                        cueManager.markTtsPlaybackEnded()
                        onDone?.invoke()
                    }
                }
                setOnErrorListener { mp, _, _ ->
                    tempFile.delete()
                    runCatching { mp.reset() }
                    runCatching { mp.release() }
                    if (mediaPlayer === mp) mediaPlayer = null
                    audioFocusCoordinator.abandonAll()
                    if (turnId == latestRequestTurn.get()) {
                        speakingFlag.set(false)
                        mainHandler.post { onDone?.invoke() }
                    }
                    true
                }
                prepare()
                androidReplyStartMs = System.currentTimeMillis()
                androidExpectedMs = runCatching { duration.toLong().coerceAtLeast(0L) }.getOrDefault(0L)
                start()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Gemini audio playback failed, falling back", e)
            audioFocusCoordinator.abandonAll()
            false
        }
    }

    private fun releaseLocalMediaPlayer() {
        val mp = mediaPlayer ?: return
        mediaPlayer = null
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.reset() }
        runCatching { mp.release() }
    }

    private fun parseSampleRate(mimeType: String): Int {
        val match = Regex("rate=(\\d+)").find(mimeType)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 24000
    }

    private fun pcm16MonoToWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataLen = pcm.size
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataLen)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataLen)
        }.array()
        return header + pcm
    }

    /**
     * Unified stop cancelling mid-sentence across ALL engines and bilingual segments,
     * with traceable reason and caller logging.
     */
    fun stopSpeaking(reason: String = "unspecified", caller: String = "unknown") {
        val wasSpeaking = speakingFlag.get()
        if (wasSpeaking && androidReplyStartMs > 0L) {
            val played = (System.currentTimeMillis() - androidReplyStartMs).coerceAtLeast(0L)
            Log.w(TAG, "TTS CUT reason=$reason caller=$caller engine=android played=${played}ms expected=${androidExpectedMs}ms")
        } else {
            Log.d(TAG, "SpeechManager.stopSpeaking reason=$reason caller=$caller (wasSpeaking=$wasSpeaking)")
        }
        latestRequestTurn.incrementAndGet()
        speakingFlag.set(false)
        androidPausedByFocus = false
        pausedResumeIndex = -1
        cancelPendingWatchdog()
        pendingSegments = null
        pendingOnDone = null
        pendingTurnId = -1L
        pendingUtteranceId = null
        mainHandler.removeCallbacksAndMessages(null)
        ttsManager.stopSpeaking(reason = reason, caller = caller)
        runCatching { androidTts?.stop() }
        releaseLocalMediaPlayer()
        audioFocusCoordinator.abandonAll()
    }

    fun stop(reason: String = "user_stop", caller: String = "SpeechManager.stop") =
        stopSpeaking(reason = reason, caller = caller)

    fun release() {
        stopSpeaking(reason = "service_release", caller = "SpeechManager.release")
        ttsManager.release()
        androidTts?.shutdown()
        androidTts = null
    }

    companion object {
        private const val TAG = "KairosTTS"
        private const val DUCK_VOLUME = 0.25f

        fun sanitizeForSpeech(raw: String): String = TtsManager.sanitizeForSpeech(raw)

        fun openTtsSettings(context: Context) {
            val intent = Intent("com.android.settings.TTS_SETTINGS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
