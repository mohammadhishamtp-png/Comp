package com.adhdcompanion.focus.data.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Stores the Gemini API key and small user settings locally, encrypted at
 * rest with a hardware-backed master key (with safe fallback if Keystore is
 * unavailable on an emulator or after restore).
 */
class SecurePrefsManager(context: Context) {

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        context.applicationContext.getSharedPreferences("secure_prefs_fallback", Context.MODE_PRIVATE)
    }

    var geminiApiKey: String?
        get() = prefs.getString(KEY_GEMINI_API_KEY, null)?.trim()?.ifBlank { null }
        set(value) {
            prefs.edit()
                .putString(KEY_GEMINI_API_KEY, value?.trim()?.ifBlank { null })
                .remove(KEY_RESOLVED_TEXT_MODEL)
                .apply()
        }

    var groqApiKey: String?
        get() = prefs.getString(KEY_GROQ_API_KEY, null)?.trim()?.ifBlank { null }
        set(value) {
            prefs.edit()
                .putString(KEY_GROQ_API_KEY, value?.trim()?.ifBlank { null })
                .apply()
        }

    var useFlashLiteFallbackModel: Boolean
        get() = prefs.getBoolean(KEY_USE_FALLBACK_MODEL, false)
        set(value) {
            prefs.edit()
                .putBoolean(KEY_USE_FALLBACK_MODEL, value)
                .remove(KEY_RESOLVED_TEXT_MODEL)
                .apply()
        }

    var resolvedTextModel: String?
        get() = prefs.getString(KEY_RESOLVED_TEXT_MODEL, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_RESOLVED_TEXT_MODEL, value).apply()

    var userDisplayName: String?
        get() = prefs.getString(KEY_USER_NAME, null)
        set(value) = prefs.edit().putString(KEY_USER_NAME, value).apply()

    /** 24h local time, e.g. "07:30", for the daily wake/transition briefing alarm. */
    var morningBriefingTime: String?
        get() = prefs.getString(KEY_MORNING_TIME, "07:30")
        set(value) = prefs.edit().putString(KEY_MORNING_TIME, value).apply()

    var morningAlarmEnabled: Boolean
        get() {
            if (!prefs.contains(KEY_MORNING_ALARM_ENABLED)) {
                return !prefs.getString(KEY_MORNING_TIME, null).isNullOrBlank()
            }
            return prefs.getBoolean(KEY_MORNING_ALARM_ENABLED, false)
        }
        set(value) = prefs.edit().putBoolean(KEY_MORNING_ALARM_ENABLED, value).apply()

    var voicePreference: String
        get() = prefs.getString(KEY_VOICE_PREF, VOICE_GEMINI_WITH_FALLBACK) ?: VOICE_GEMINI_WITH_FALLBACK
        set(value) = prefs.edit().putString(KEY_VOICE_PREF, value).apply()

    var hasCompletedStudyPlanWizard: Boolean
        get() = prefs.getBoolean(KEY_STUDY_PLAN_WIZARD_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_STUDY_PLAN_WIZARD_DONE, value).apply()

    var onboardingExamDream: String?
        get() = prefs.getString(KEY_ONBOARDING_EXAM_DREAM, null)
        set(value) = prefs.edit().putString(KEY_ONBOARDING_EXAM_DREAM, value).apply()

    var onboardingLifeDream: String?
        get() = prefs.getString(KEY_ONBOARDING_LIFE_DREAM, null)
        set(value) = prefs.edit().putString(KEY_ONBOARDING_LIFE_DREAM, value).apply()

    var onboardingStudyFrequency: String?
        get() = prefs.getString(KEY_ONBOARDING_STUDY_FREQ, null)
        set(value) = prefs.edit().putString(KEY_ONBOARDING_STUDY_FREQ, value).apply()

    var onboardingDailyHours: Int
        get() = prefs.getInt(KEY_ONBOARDING_DAILY_HOURS, 4).coerceIn(1, 16)
        set(value) = prefs.edit().putInt(KEY_ONBOARDING_DAILY_HOURS, value.coerceIn(1, 16)).apply()

    var onboardingScreenTimeHours: Int
        get() = prefs.getInt(KEY_ONBOARDING_SCREEN_HOURS, 6).coerceIn(1, 18)
        set(value) = prefs.edit().putInt(KEY_ONBOARDING_SCREEN_HOURS, value.coerceIn(1, 18)).apply()

    var studyCategoryId: String?
        get() = prefs.getString(KEY_STUDY_CATEGORY_ID, null)
        set(value) = prefs.edit().putString(KEY_STUDY_CATEGORY_ID, value).apply()

    var studyCategoryLabel: String?
        get() = prefs.getString(KEY_STUDY_CATEGORY_LABEL, null)
        set(value) = prefs.edit().putString(KEY_STUDY_CATEGORY_LABEL, value).apply()

    var studyCategoryUpdatedAtMillis: Long
        get() = prefs.getLong(KEY_STUDY_CATEGORY_UPDATED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_STUDY_CATEGORY_UPDATED_AT, value).apply()

    var selectedGoogleCalendarId: Long
        get() = prefs.getLong(KEY_SELECTED_CALENDAR_ID, -1L)
        set(value) = prefs.edit().putLong(KEY_SELECTED_CALENDAR_ID, value).apply()

    var selectedGoogleCalendarName: String?
        get() = prefs.getString(KEY_SELECTED_CALENDAR_NAME, null)
        set(value) = prefs.edit().putString(KEY_SELECTED_CALENDAR_NAME, value).apply()

    var autoSyncPlannerToCalendar: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SYNC_CALENDAR, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SYNC_CALENDAR, value).apply()

    var autoExecuteMode: Boolean
        get() = prefs.getBoolean(KEY_JARVIS_AUTO_EXECUTE, true)
        set(value) = prefs.edit().putBoolean(KEY_JARVIS_AUTO_EXECUTE, value).apply()

    var continuousVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_JARVIS_CONTINUOUS_VOICE, false)
        set(value) = prefs.edit().putBoolean(KEY_JARVIS_CONTINUOUS_VOICE, value).apply()

    /** Voice STT language mode: "en" (default), "auto" (English + Malayalam), or "ml" (Malayalam). */
    var sttLanguageMode: String
        get() = prefs.getString(KEY_STT_LANGUAGE_MODE, STT_LANG_EN) ?: STT_LANG_EN
        set(value) {
            val normalized = when (value) {
                STT_LANG_ML, STT_LANG_EN, STT_LANG_AUTO -> value
                else -> STT_LANG_EN
            }
            prefs.edit().putString(KEY_STT_LANGUAGE_MODE, normalized).apply()
        }

    /** Optional voice barge-in during TTS playback ("Interrupt by voice"). Default OFF. */
    var bargeInByVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_BARGE_IN_BY_VOICE_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_BARGE_IN_BY_VOICE_ENABLED, value).apply()

    var callSpeakerphoneEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_SPEAKERPHONE, true)
        set(value) = prefs.edit().putBoolean(KEY_CALL_SPEAKERPHONE, value).apply()

    /** Optional capture tick sound toggle (default OFF; never overlaps AudioRecord onset or TTS). */
    var captureTicksEnabled: Boolean
        get() = prefs.getBoolean(KEY_CAPTURE_TICKS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_CAPTURE_TICKS_ENABLED, value).apply()

    /** Compact debug line overlay: STT raw | lang | Routed action | Final TTS text (default OFF). */
    var debugReadoutEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEBUG_READOUT_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_DEBUG_READOUT_ENABLED, value).apply()

    /** Opt-in last-resort SpeechRecognizer fallback (default OFF because it plays system beeps). */
    var allowSpeechRecognizerFallback: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_SR_FALLBACK, false)
        set(value) = prefs.edit().putBoolean(KEY_ALLOW_SR_FALLBACK, value).apply()

    /** Optional Whisper prompt built from top 12 installed app labels (EN only, clean clip). Default ON. */
    var whisperAppPromptEnabled: Boolean
        get() = prefs.getBoolean(KEY_WHISPER_APP_PROMPT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_WHISPER_APP_PROMPT_ENABLED, value).apply()

    /** Selected TTS engine mode: auto | sonnx | android | custom_http | speechify. */
    var ttsEngineMode: String
        get() = prefs.getString(KEY_TTS_ENGINE_MODE, TTS_ENGINE_AUTO) ?: TTS_ENGINE_AUTO
        set(value) {
            val normalized = when (value) {
                TTS_ENGINE_AUTO, TTS_ENGINE_SONNX, TTS_ENGINE_ANDROID,
                TTS_ENGINE_CUSTOM_HTTP, TTS_ENGINE_SPEECHIFY -> value
                else -> TTS_ENGINE_AUTO
            }
            prefs.edit().putString(KEY_TTS_ENGINE_MODE, normalized).apply()
        }

    /** Applies ONLY to cloud HTTP tiers (Custom HTTP / Speechify), never to local PCM engines. Default OFF. */
    var preferNeuralCloudTts: Boolean
        get() = prefs.getBoolean(KEY_PREFER_NEURAL_CLOUD_TTS, false)
        set(value) = prefs.edit().putBoolean(KEY_PREFER_NEURAL_CLOUD_TTS, value).apply()

    /** Optional Speechify tier toggle (demoted, default OFF). */
    var speechifyEnabled: Boolean
        get() = prefs.getBoolean(KEY_SPEECHIFY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SPEECHIFY_ENABLED, value).apply()

    var speechifyEndpoint: String?
        get() = prefs.getString(KEY_SPEECHIFY_ENDPOINT, DEFAULT_SPEECHIFY_ENDPOINT)?.trim()?.ifBlank { DEFAULT_SPEECHIFY_ENDPOINT }
            ?: DEFAULT_SPEECHIFY_ENDPOINT
        set(value) = prefs.edit().putString(
            KEY_SPEECHIFY_ENDPOINT,
            value?.trim()?.ifBlank { DEFAULT_SPEECHIFY_ENDPOINT } ?: DEFAULT_SPEECHIFY_ENDPOINT
        ).apply()

    var speechifyApiKey: String?
        get() = prefs.getString(KEY_SPEECHIFY_API_KEY, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_SPEECHIFY_API_KEY, value?.trim()?.ifBlank { null }).apply()

    var speechifyVoiceId: String?
        get() = prefs.getString(KEY_SPEECHIFY_VOICE_ID, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_SPEECHIFY_VOICE_ID, value?.trim()?.ifBlank { null }).apply()

    /** Editable Speechify TTS model (default "simba-3.0"; replaces retired "simba-english"). */
    var speechifyModel: String
        get() = prefs.getString(KEY_SPEECHIFY_MODEL, DEFAULT_SPEECHIFY_MODEL)?.trim()
            ?.takeUnless { it.isBlank() || it.equals("simba-english", ignoreCase = true) }
            ?: DEFAULT_SPEECHIFY_MODEL
        set(value) = prefs.edit().putString(
            KEY_SPEECHIFY_MODEL,
            value.trim().ifBlank { DEFAULT_SPEECHIFY_MODEL }
        ).apply()

    /** Custom HTTP TTS endpoint — defaults to EMPTY. Never pre-filled with Speechify URL. */
    var cloudTtsEndpoint: String?
        get() = prefs.getString(KEY_CLOUD_TTS_ENDPOINT, null)?.trim()
            ?.takeUnless { it.isBlank() || it.contains("speechify.ai", ignoreCase = true) }
        set(value) {
            val cleaned = value?.trim()?.ifBlank { null }
            prefs.edit().putString(KEY_CLOUD_TTS_ENDPOINT, cleaned).apply()
        }

    /** Custom HTTP TTS API key — defaults to EMPTY. Never shared with Speechify. */
    var cloudTtsApiKey: String?
        get() = prefs.getString(KEY_CLOUD_TTS_API_KEY, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_CLOUD_TTS_API_KEY, value?.trim()?.ifBlank { null }).apply()

    var fallbackPinSalt: String?
        get() = prefs.getString(KEY_FALLBACK_PIN_SALT, null)?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_FALLBACK_PIN_SALT, value).apply()

    var fallbackPinHash: String?
        get() = prefs.getString(KEY_FALLBACK_PIN_HASH, null)?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_FALLBACK_PIN_HASH, value).apply()

    var pinFailedAttempts: Int
        get() = prefs.getInt(KEY_PIN_FAILED_ATTEMPTS, 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt(KEY_PIN_FAILED_ATTEMPTS, value.coerceAtLeast(0)).apply()

    var pinLockoutUntilMillis: Long
        get() = prefs.getLong(KEY_PIN_LOCKOUT_UNTIL, 0L).coerceAtLeast(0L)
        set(value) = prefs.edit().putLong(KEY_PIN_LOCKOUT_UNTIL, value.coerceAtLeast(0L)).apply()

    var enrolledFaceEmbedding: String?
        get() = prefs.getString(KEY_JARVIS_FACE_EMBEDDING, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_JARVIS_FACE_EMBEDDING, value?.trim()?.ifBlank { null }).apply()

    /** Enables persistent encrypted Kairos memory recall and commands (default ON). */
    var memoryEnabled: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MEMORY_ENABLED, value).apply()

    fun getRateLimitCooldownUntil(providerKey: String): Long =
        prefs.getLong("$KEY_RL_COOLDOWN_PREFIX$providerKey", 0L).coerceAtLeast(0L)

    fun setRateLimitCooldownUntil(providerKey: String, untilMs: Long) {
        prefs.edit().putLong("$KEY_RL_COOLDOWN_PREFIX$providerKey", untilMs.coerceAtLeast(0L)).apply()
    }

    fun getRateLimitConsecutive429(providerKey: String): Int =
        prefs.getInt("$KEY_RL_CONSECUTIVE_PREFIX$providerKey", 0).coerceAtLeast(0)

    fun setRateLimitConsecutive429(providerKey: String, count: Int) {
        prefs.edit().putInt("$KEY_RL_CONSECUTIVE_PREFIX$providerKey", count.coerceAtLeast(0)).apply()
    }

    fun hasApiKey(): Boolean = !geminiApiKey.isNullOrBlank()

    fun hasGroqApiKey(): Boolean = !groqApiKey.isNullOrBlank()

    /** Strictly isolated to Speechify toggle + dedicated Speechify API key + required Voice ID (never shares Custom HTTP key). */
    fun hasSpeechifyConfig(): Boolean =
        speechifyEnabled && !speechifyApiKey.isNullOrBlank() && !speechifyVoiceId.isNullOrBlank()

    fun effectiveSpeechifyApiKey(): String? = if (speechifyEnabled) speechifyApiKey else null

    /** Strictly isolated to non-empty Custom HTTP endpoint + dedicated Custom HTTP API key. */
    fun hasCustomHttpTtsConfig(): Boolean {
        val url = cloudTtsEndpoint.orEmpty()
        return url.isNotBlank() && !url.contains("speechify.ai", ignoreCase = true) && !cloudTtsApiKey.isNullOrBlank()
    }

    fun hasCloudTtsConfig(): Boolean = hasCustomHttpTtsConfig() || hasSpeechifyConfig()

    fun hasAnyCloudKey(): Boolean = hasGroqApiKey() || hasApiKey()

    companion object {
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GROQ_API_KEY = "groq_api_key"
        private const val KEY_USE_FALLBACK_MODEL = "use_fallback_model"
        private const val KEY_RESOLVED_TEXT_MODEL = "resolved_text_model"
        private const val KEY_USER_NAME = "user_display_name"
        private const val KEY_MORNING_TIME = "morning_briefing_time"
        private const val KEY_MORNING_ALARM_ENABLED = "morning_alarm_enabled"
        private const val KEY_VOICE_PREF = "voice_preference"
        private const val KEY_STUDY_PLAN_WIZARD_DONE = "study_plan_wizard_done"
        private const val KEY_ONBOARDING_EXAM_DREAM = "onboarding_exam_dream"
        private const val KEY_ONBOARDING_LIFE_DREAM = "onboarding_life_dream"
        private const val KEY_ONBOARDING_STUDY_FREQ = "onboarding_study_freq"
        private const val KEY_ONBOARDING_DAILY_HOURS = "onboarding_daily_hours"
        private const val KEY_ONBOARDING_SCREEN_HOURS = "onboarding_screen_hours"
        private const val KEY_STUDY_CATEGORY_ID = "study_category_id"
        private const val KEY_STUDY_CATEGORY_LABEL = "study_category_label"
        private const val KEY_STUDY_CATEGORY_UPDATED_AT = "study_category_updated_at"
        private const val KEY_SELECTED_CALENDAR_ID = "selected_google_calendar_id"
        private const val KEY_SELECTED_CALENDAR_NAME = "selected_google_calendar_name"
        private const val KEY_AUTO_SYNC_CALENDAR = "auto_sync_planner_to_calendar"
        private const val KEY_JARVIS_AUTO_EXECUTE = "jarvis_auto_execute_mode"
        private const val KEY_JARVIS_CONTINUOUS_VOICE = "jarvis_continuous_voice_enabled"
        private const val KEY_JARVIS_FACE_EMBEDDING = "jarvis_enrolled_face_embedding"
        private const val KEY_STT_LANGUAGE_MODE = "jarvis_stt_language_mode"
        private const val KEY_CALL_SPEAKERPHONE = "jarvis_call_speakerphone_enabled"
        private const val KEY_CAPTURE_TICKS_ENABLED = "jarvis_capture_ticks_enabled"
        private const val KEY_DEBUG_READOUT_ENABLED = "jarvis_debug_readout_enabled"
        private const val KEY_ALLOW_SR_FALLBACK = "jarvis_allow_sr_fallback"
        private const val KEY_WHISPER_APP_PROMPT_ENABLED = "jarvis_whisper_app_prompt_enabled"
        private const val KEY_BARGE_IN_BY_VOICE_ENABLED = "jarvis_barge_in_by_voice_enabled"
        private const val KEY_TTS_ENGINE_MODE = "jarvis_tts_engine_mode"
        private const val KEY_PREFER_NEURAL_CLOUD_TTS = "jarvis_prefer_neural_cloud_tts"
        private const val KEY_SPEECHIFY_ENABLED = "jarvis_speechify_enabled"
        private const val KEY_SPEECHIFY_ENDPOINT = "jarvis_speechify_endpoint"
        private const val KEY_SPEECHIFY_API_KEY = "jarvis_speechify_api_key"
        private const val KEY_SPEECHIFY_VOICE_ID = "jarvis_speechify_voice_id"
        private const val KEY_SPEECHIFY_MODEL = "jarvis_speechify_model"
        private const val KEY_RL_COOLDOWN_PREFIX = "kairos_rl_cooldown_"
        private const val KEY_RL_CONSECUTIVE_PREFIX = "kairos_rl_consec429_"
        private const val KEY_CLOUD_TTS_ENDPOINT = "jarvis_cloud_tts_endpoint"
        private const val KEY_CLOUD_TTS_API_KEY = "jarvis_cloud_tts_api_key"
        private const val KEY_FALLBACK_PIN_SALT = "jarvis_fallback_pin_salt"
        private const val KEY_FALLBACK_PIN_HASH = "jarvis_fallback_pin_hash"
        private const val KEY_PIN_FAILED_ATTEMPTS = "jarvis_pin_failed_attempts"
        private const val KEY_PIN_LOCKOUT_UNTIL = "jarvis_pin_lockout_until_ms"
        private const val KEY_MEMORY_ENABLED = "kairos_memory_enabled"

        const val VOICE_GEMINI_WITH_FALLBACK = "gemini_with_fallback"
        const val VOICE_ANDROID_ONLY = "android_only"

        const val STT_LANG_AUTO = "auto"
        const val STT_LANG_ML = "ml"
        const val STT_LANG_EN = "en"

        const val TTS_ENGINE_AUTO = "auto"
        const val TTS_ENGINE_SONNX = "sonnx"
        const val TTS_ENGINE_ANDROID = "android"
        const val TTS_ENGINE_CUSTOM_HTTP = "custom_http"
        const val TTS_ENGINE_SPEECHIFY = "speechify"

        /**
         * Single authoritative TTS priority order used by BOTH TtsManager routing
         * AND SettingsScreen helper text / chips so UI and runtime can never drift.
         */
        val DEFAULT_TTS_AUTO_ORDER: List<String> = listOf(
            TTS_ENGINE_SONNX,
            TTS_ENGINE_ANDROID,
            TTS_ENGINE_CUSTOM_HTTP,
            TTS_ENGINE_SPEECHIFY
        )

        const val DEFAULT_SPEECHIFY_ENDPOINT = "https://api.speechify.ai/v1/audio/speech"
        const val SPEECHIFY_STREAM_ENDPOINT = "https://api.speechify.ai/v1/audio/stream"
        const val DEFAULT_SPEECHIFY_MODEL = "simba-3.0"
    }
}
