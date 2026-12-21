package com.adhdcompanion.focus.data.ai

/**
 * Single source of truth for AI model identifiers used across Kairos.
 * Keep exact IDs intact — do not auto-rewrite or drift across files.
 */
object AiModelConfig {
    /** Primary STT via Groq Whisper (`AudioRecord` 16kHz mono PCM). */
    const val WHISPER_STT_MODEL = "whisper-large-v3-turbo"

    /** Primary Groq text & tool-routing model. */
    const val GROQ_PRIMARY_MODEL = "openai/gpt-oss-120b"

    /** Backup Groq text & tool-routing model. */
    const val GROQ_BACKUP_MODEL = "openai/gpt-oss-20b"

    /** Gemini audio transcription fallback model when Groq Whisper is rate limited or unavailable. */
    const val GEMINI_AUDIO_STT_MODEL = "gemini-2.5-flash"

    /** Fast Gemini vision / screen-agent step model. */
    const val GEMINI_VISION_FAST_MODEL = "gemini-3.5-flash-lite"

    /** Complex Gemini planning / multi-step reasoning model. */
    const val GEMINI_PLANNING_MODEL = "gemini-helium"

    /** Offline on-device LiteRT-LM model imported into filesDir. */
    const val OFFLINE_LITERT_MODEL = "Qwen3-0.6B.litertlm"

    /** Single source of truth mapping STT language mode -> Whisper param + SpeechRecognizer locale. */
    fun resolveSttLanguage(mode: String): SttLanguageSpec {
        return when (mode) {
            "ml" -> SttLanguageSpec(
                mode = "ml",
                whisperLanguageParam = "ml",
                fallbackLocale = "ml-IN"
            )
            "en" -> SttLanguageSpec(
                mode = "en",
                whisperLanguageParam = "en",
                fallbackLocale = "en-IN"
            )
            else -> SttLanguageSpec(
                mode = "auto",
                whisperLanguageParam = null,
                fallbackLocale = "en-IN"
            )
        }
    }
}

data class SttLanguageSpec(
    val mode: String,
    val whisperLanguageParam: String?,
    val fallbackLocale: String
)
