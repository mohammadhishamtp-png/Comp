package com.adhdcompanion.focus.memory

/**
 * Rejects secrets before anything is stored in Kairos memory (PINs, passwords,
 * OTPs, API keys, tokens, or face embeddings).
 */
object MemorySecretGuard {
    sealed interface ValidationResult {
        data object Allowed : ValidationResult
        data class Rejected(val reason: String) : ValidationResult
    }

    private val KEYWORD_PATTERNS = listOf(
        Regex("\\b(pin|passcode|password|pwd|otp|one[- ]time password|cvv|secret key|private key)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(api[- ]?key|bearer token|access token|auth token|refresh token|client secret)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(face embedding|face data|biometric|facial vector|faceprint)\\b", RegexOption.IGNORE_CASE),
        Regex("(പിൻ|പാസ്‌വേഡ്|പാസ്വേഡ്|ഒടിപി|എപിഐ കീ)", RegexOption.IGNORE_CASE)
    )

    private val SECRET_VALUE_PATTERNS = listOf(
        Regex("\\bAIza[0-9A-Za-z_\\-]{20,}\\b"),
        Regex("\\bsk-[0-9A-Za-z_\\-]{16,}\\b"),
        Regex("\\bgsk_[0-9A-Za-z_\\-]{16,}\\b"),
        Regex("\\bghp_[0-9A-Za-z]{20,}\\b"),
        Regex("\\bxox[baprs]-[0-9A-Za-z\\-]{12,}\\b"),
        Regex("\\bBearer\\s+[A-Za-z0-9._\\-]{20,}\\b", RegexOption.IGNORE_CASE),
        Regex("\\beyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\b")
    )

    private val STANDALONE_CODE_PATTERN = Regex("(^|\\s)\\d{4,8}(\\s|$)")

    fun validate(key: String, value: String): ValidationResult {
        val combined = "$key $value"
        if (KEYWORD_PATTERNS.any { it.containsMatchIn(combined) }) {
            return ValidationResult.Rejected(
                "I cannot store PINs, passwords, OTPs, API keys, or face data in memory."
            )
        }
        if (SECRET_VALUE_PATTERNS.any { it.containsMatchIn(combined) }) {
            return ValidationResult.Rejected(
                "That looks like an API key or access token. I cannot store it in memory."
            )
        }
        val lower = combined.lowercase()
        if ((lower.contains("code") || lower.contains("verify") || lower.contains("login")) &&
            STANDALONE_CODE_PATTERN.containsMatchIn(combined)
        ) {
            return ValidationResult.Rejected(
                "That looks like a verification code or PIN. I cannot store it in memory."
            )
        }
        return ValidationResult.Allowed
    }
}
