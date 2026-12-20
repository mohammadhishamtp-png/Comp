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
        get() = prefs.getBoolean(KEY_JARVIS_AUTO_EXECUTE, false)
        set(value) = prefs.edit().putBoolean(KEY_JARVIS_AUTO_EXECUTE, value).apply()

    var continuousVoiceEnabled: Boolean
        get() = prefs.getBoolean(KEY_JARVIS_CONTINUOUS_VOICE, false)
        set(value) = prefs.edit().putBoolean(KEY_JARVIS_CONTINUOUS_VOICE, value).apply()

    var enrolledFaceEmbedding: String?
        get() = prefs.getString(KEY_JARVIS_FACE_EMBEDDING, null)?.trim()?.ifBlank { null }
        set(value) = prefs.edit().putString(KEY_JARVIS_FACE_EMBEDDING, value?.trim()?.ifBlank { null }).apply()

    fun hasApiKey(): Boolean = !geminiApiKey.isNullOrBlank()

    fun hasGroqApiKey(): Boolean = !groqApiKey.isNullOrBlank()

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

        const val VOICE_GEMINI_WITH_FALLBACK = "gemini_with_fallback"
        const val VOICE_ANDROID_ONLY = "android_only"
    }
}
