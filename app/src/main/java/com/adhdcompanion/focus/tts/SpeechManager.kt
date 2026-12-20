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
 * Unified speech output facade coordinating [TtsManager] (`sonnx` / Custom HTTP / Speechify),
 * Gemini TTS, and scored local Android `TextToSpeech` (preferring non-espeak `en-IN` / `ml-IN`).
 *
 * Guarantees:
 * - Single [AudioFocusCoordinator] owns transient playback focus with `turnId` isolation.
 * - Drops stale callbacks from older turns so listening never re-arms early.
 * - Marks [CueManager.markTtsPlaybackEnded] only after playback genuinely completes.
 * - [stopSpeaking] cancels ALL engines (`sonnx` threads + `AudioTrack`, `MediaPlayer`,
 *   in-flight HTTP fetches, and Android `TextToSpeech`).
 */
class SpeechManager(
    private val context: Context,
    private val geminiRepository: GeminiRepository,
    private val prefs: SecurePrefsManager,
    private val ttsManager: TtsManager = TtsManager(context, prefs),
    private val audioFocusCoordinator: AudioFocusCoordinator = AudioFocusCoordinator(context),
    private val cueManager: CueManager = CueManager(prefs)
) {
    private var androidTts: TextToSpeech? = null
    private var androidTtsReady = false
    private var pendingText: String? = null
    private var pendingOnDone: (() -> Unit)? = null
    private var pendingTurnId: Long = -1L
    private var pendingUtteranceId: String? = null
    private val fileSynthCallbacks = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private var mediaPlayer: MediaPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main)
    private val turnSeq = AtomicLong(1000L)
    private val latestRequestTurn = AtomicLong(-1L)
    private val speakingFlag = AtomicBoolean(false)

    init {
        androidTts = TextToSpeech(context.applicationContext) { status ->
            androidTtsReady = status == TextToSpeech.SUCCESS
            if (androidTtsReady) {
                runCatching { androidTts?.setAudioAttributes(audioFocusCoordinator.speechAudioAttributes) }
                androidTts?.language = Locale.getDefault()
                androidTts?.setSpeechRate(0.98f)
                androidTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
                })
                val queuedText = pendingText
                val queuedDone = pendingOnDone
                val queuedTurn = pendingTurnId
                pendingText = null
                pendingOnDone = null
                pendingTurnId = -1L
                if (!queuedText.isNullOrBlank() && queuedTurn == latestRequestTurn.get()) {
                    speakWithAndroidTts(queuedText, queuedTurn, queuedDone)
                }
            } else {
                pendingText = null
                val cb = pendingOnDone
                pendingOnDone = null
                pendingTurnId = -1L
                speakingFlag.set(false)
                cb?.invoke()
            }
        }
    }

    fun isSpeaking(): Boolean = speakingFlag.get()

    private fun finishAndroidUtterance() {
        val cb = pendingOnDone
        val finishedTurn = pendingTurnId
        pendingOnDone = null
        pendingUtteranceId = null
        pendingTurnId = -1L
        audioFocusCoordinator.abandonFocusForTurn(finishedTurn)
        if (finishedTurn == latestRequestTurn.get()) {
            speakingFlag.set(false)
            cueManager.markTtsPlaybackEnded()
            mainHandler.post { cb?.invoke() }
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
                        speakWithAndroidTts(fallbackText, turnId, onDone)
                    }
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
            speakWithAndroidTts(cleaned, turnId, onDone)
            return
        }

        scope.launch {
            val audio = runCatching { geminiRepository.generateSpeechAudio(cleaned) }.getOrNull()
            if (turnId != latestRequestTurn.get()) return@launch
            if (audio?.data != null) {
                val played = playBase64Audio(audio.data, audio.mimeType ?: "audio/mpeg", turnId, onDone)
                if (!played && turnId == latestRequestTurn.get()) {
                    speakWithAndroidTts(cleaned, turnId, onDone)
                }
            } else {
                speakWithAndroidTts(cleaned, turnId, onDone)
            }
        }
    }

    /**
     * Smart bilingual speech entry point for Kairos voice replies with `turnId` isolation.
     */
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
            speakWithAndroidTts(cleaned, turnId, onDone)
            return
        }
        ttsManager.speakCloudOrFallback(
            rawText = cleaned,
            forceLocal = false,
            turnId = turnId,
            onFallbackLocal = { fallbackText ->
                if (turnId == latestRequestTurn.get()) {
                    speakWithAndroidTts(fallbackText, turnId, onDone)
                }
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
        speakWithAndroidTts(cleaned, turnId, onDone)
    }

    /**
     * Tests local Android TTS strictly for the Settings `"Test voice"` button.
     */
    fun testAndroidVoice(sampleText: String, onResult: (Boolean, String) -> Unit) {
        val tts = androidTts
        if (tts == null || !androidTtsReady) {
            onResult(false, "FAIL: Android TTS engine not ready")
            return
        }
        val turnId = turnSeq.incrementAndGet()
        latestRequestTurn.set(turnId)
        speakingFlag.set(true)
        val voiceName = applyBestVoiceForText(tts, sampleText) ?: "default"
        val utteranceId = "kairos_test_${System.currentTimeMillis()}"
        pendingUtteranceId = utteranceId
        pendingTurnId = turnId
        pendingOnDone = {
            onResult(true, "PASS ($voiceName)")
        }
        audioFocusCoordinator.requestPlaybackFocus(turnId) { stopSpeaking() }
        val status = tts.speak(sampleText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (status == TextToSpeech.ERROR) {
            audioFocusCoordinator.abandonFocusForTurn(turnId)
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
        applyBestVoiceForText(tts, cleaned)
        outFile.parentFile?.mkdirs()
        val utteranceId = "kairos_synth_${System.currentTimeMillis()}"
        fileSynthCallbacks[utteranceId] = onResult
        val status = tts.synthesizeToFile(cleaned, null, outFile, utteranceId)
        if (status == TextToSpeech.ERROR) {
            fileSynthCallbacks.remove(utteranceId)
            mainHandler.post { onResult(false) }
        }
    }

    private fun speakWithAndroidTts(text: String, turnId: Long, onDone: (() -> Unit)?) {
        val cleaned = sanitizeForSpeech(text)
        if (cleaned.isBlank()) {
            speakingFlag.set(false)
            onDone?.invoke()
            return
        }
        val tts = androidTts
        if (tts == null) {
            speakingFlag.set(false)
            onDone?.invoke()
            return
        }
        if (!androidTtsReady) {
            pendingText = cleaned
            pendingOnDone = onDone
            pendingTurnId = turnId
            return
        }
        applyBestVoiceForText(tts, cleaned)
        audioFocusCoordinator.requestPlaybackFocus(turnId) {
            if (turnId == latestRequestTurn.get()) {
                stopSpeaking()
            }
        }
        val utteranceId = "kairos_tts_${turnId}_${System.currentTimeMillis()}"
        pendingUtteranceId = utteranceId
        pendingOnDone = onDone
        pendingTurnId = turnId
        val result = tts.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        if (result == TextToSpeech.ERROR) {
            audioFocusCoordinator.abandonFocusForTurn(turnId)
            pendingUtteranceId = null
            pendingOnDone = null
            pendingTurnId = -1L
            if (turnId == latestRequestTurn.get()) {
                speakingFlag.set(false)
                onDone?.invoke()
            }
        }
    }

    private fun applyBestVoiceForText(tts: TextToSpeech, text: String): String? {
        val hasMalayalam = MALAYALAM_REGEX.containsMatchIn(text)
        val preferredLocale = when {
            hasMalayalam -> Locale("ml", "IN")
            prefs.sttLanguageMode == SecurePrefsManager.STT_LANG_ML &&
                text.none { it.isLetter() && it.code < 128 } -> Locale("ml", "IN")
            else -> Locale("en", "IN")
        }
        return runCatching {
            val bestVoice = selectBestVoice(tts, preferredLocale)
            if (bestVoice != null) {
                tts.voice = bestVoice
                tts.setSpeechRate(if (hasMalayalam) 0.94f else 0.98f)
                tts.setPitch(1.0f)
                bestVoice.name
            } else {
                val res = tts.setLanguage(preferredLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = if (hasMalayalam) Locale("ml") else Locale.getDefault()
                }
                tts.setSpeechRate(if (hasMalayalam) 0.94f else 0.98f)
                tts.setPitch(1.0f)
                preferredLocale.toLanguageTag()
            }
        }.onFailure { err ->
            Log.w("SpeechManager", "Voice selection fallback: ${err.message}")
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
            audioFocusCoordinator.requestPlaybackFocus(turnId) {
                if (turnId == latestRequestTurn.get()) {
                    releaseLocalMediaPlayer()
                }
            }
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(audioFocusCoordinator.speechAudioAttributes)
                setDataSource(tempFile.absolutePath)
                setOnCompletionListener { mp ->
                    tempFile.delete()
                    runCatching { mp.reset() }
                    runCatching { mp.release() }
                    if (mediaPlayer === mp) mediaPlayer = null
                    audioFocusCoordinator.abandonFocusForTurn(turnId)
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
                    audioFocusCoordinator.abandonFocusForTurn(turnId)
                    false
                }
                prepare()
                start()
            }
            true
        } catch (e: Exception) {
            Log.w("SpeechManager", "Gemini audio playback failed, falling back", e)
            audioFocusCoordinator.abandonFocusForTurn(turnId)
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
     * Unified barge-in / STOP AGENT stop: cancels ALL engines (`sonnx` threads + `AudioTrack`,
     * HTTP fetches, `MediaPlayer`, and Android `TextToSpeech`) and abandons AudioFocus.
     */
    fun stopSpeaking() {
        latestRequestTurn.incrementAndGet()
        speakingFlag.set(false)
        pendingText = null
        pendingOnDone = null
        pendingTurnId = -1L
        pendingUtteranceId = null
        mainHandler.removeCallbacksAndMessages(null)
        ttsManager.stopSpeaking()
        runCatching { androidTts?.stop() }
        releaseLocalMediaPlayer()
        audioFocusCoordinator.abandonAll()
    }

    fun stop() {
        stopSpeaking()
    }

    fun release() {
        stopSpeaking()
        ttsManager.release()
        androidTts?.shutdown()
        androidTts = null
    }

    companion object {
        private val MALAYALAM_REGEX = Regex("[\\u0D00-\\u0D7F]")

        fun sanitizeForSpeech(raw: String): String = TtsManager.sanitizeForSpeech(raw)

        fun openTtsSettings(context: Context) {
            val intent = Intent("com.android.settings.TTS_SETTINGS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
