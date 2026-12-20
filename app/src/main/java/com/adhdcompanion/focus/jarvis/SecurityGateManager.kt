package com.adhdcompanion.focus.jarvis

import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.tts.SpeechManager
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.math.ceil

sealed interface PinVerifyResult {
    data object Success : PinVerifyResult
    data class Invalid(val remainingAttemptsBeforeCooldown: Int) : PinVerifyResult
    data class LockedOut(val remainingSeconds: Long) : PinVerifyResult
}

/**
 * Enforces Kairos's security gate:
 * - On unauthorized face / session mismatch: speaks `"Access restricted, Hisham."`,
 *   cancels active agent jobs, clears dismissible notifications, and triggers
 *   `GLOBAL_ACTION_LOCK_SCREEN` (API 28+) with `DevicePolicyManager.lockNow()` fallback.
 * - Provides a salted SHA-256 fallback password/PIN gate (default initialized to `hishamtp`
 *   in encrypted storage, verified exclusively via constant-time hash comparison with
 *   rate-limiting cooldown) for when camera sensing fails or is unavailable.
 *
 * Important OS limitation: Android lockscreens cannot be permanently overridden or
 * replaced by third-party APKs. This gate guards Kairos's agent actions and can request
 * the standard Android system lockscreen when permitted.
 */
class SecurityGateManager(
    context: Context,
    private val prefs: SecurePrefsManager,
    private val speechManager: SpeechManager
) {
    private val appContext = context.applicationContext
    private val secureRandom = SecureRandom()

    @Volatile
    private var isAgentGateSuppressed: Boolean = false

    init {
        ensureFallbackPinInitialized()
    }

    fun isGateSuppressed(): Boolean = isAgentGateSuppressed

    fun isLockedOut(nowMs: Long = System.currentTimeMillis()): Boolean {
        return prefs.pinLockoutUntilMillis > nowMs
    }

    fun remainingLockoutSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        val diff = prefs.pinLockoutUntilMillis - nowMs
        return if (diff > 0L) ceil(diff / 1000.0).toLong() else 0L
    }

    /**
     * Triggers the strict lock-on-mismatch sequence:
     * 1. Suppresses agent actions & cancels active jobs/overlays.
     * 2. Clears Kairos notifications (note: system-protected notifications remain untouched).
     * 3. Speaks `"Access restricted, Hisham."` via native TTS.
     * 4. Calls `GLOBAL_ACTION_LOCK_SCREEN` (API 28+), falling back to
     *    `DevicePolicyManager.lockNow()` if Kairos Device Admin is active.
     */
    fun triggerAccessRestrictedLock(reason: String = "Unrecognized face"): Boolean {
        Log.w(TAG, "Security gate triggered: $reason")
        isAgentGateSuppressed = true

        // Stop any running autonomous loop, voice listener, or active overlay work
        JarvisAgentBus.requestStop()
        JarvisAgentBus.updateState {
            it.copy(
                isRouting = false,
                isSpeaking = true,
                statusText = "Access restricted, Hisham."
            )
        }

        // Dismiss app notifications
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancelAll()
        }

        // Speak alert naturally (security alert is an approved use of Hisham's name)
        speechManager.speakNativeOnly("Access restricted, Hisham.") {
            JarvisAgentBus.updateState { it.copy(isSpeaking = false) }
        }

        // Trigger OS lockscreen via Accessibility first (API 28+)
        val lockedViaA11y = runCatching {
            JarvisAccessibilityService.instance?.lockScreen() == true
        }.getOrDefault(false)

        if (lockedViaA11y) {
            return true
        }

        // Fallback to DevicePolicyManager.lockNow() if device admin is enabled
        return tryDeviceAdminLockNow()
    }

    private fun tryDeviceAdminLockNow(): Boolean {
        return runCatching {
            val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: return false
            val admin = ComponentName(appContext, KairosDeviceAdminReceiver::class.java)
            if (dpm.isAdminActive(admin)) {
                dpm.lockNow()
                true
            } else {
                Log.i(TAG, "DevicePolicyManager admin not active; enable Accessibility or Device Admin for OS lock.")
                false
            }
        }.getOrDefault(false)
    }

    fun isDeviceAdminActive(): Boolean {
        return runCatching {
            val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: return false
            val admin = ComponentName(appContext, KairosDeviceAdminReceiver::class.java)
            dpm.isAdminActive(admin)
        }.getOrDefault(false)
    }

    fun buildEnableDeviceAdminIntent(): Intent {
        val admin = ComponentName(appContext, KairosDeviceAdminReceiver::class.java)
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Enables Kairos to lock the screen if an unauthorized session is detected while Accessibility is off."
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Verifies the camera-failure fallback PIN/password against the stored salted
     * SHA-256 hash using constant-time comparison and exponential cooldown.
     */
    fun verifyFallbackPin(rawInput: String): PinVerifyResult {
        ensureFallbackPinInitialized()
        val now = System.currentTimeMillis()
        if (isLockedOut(now)) {
            return PinVerifyResult.LockedOut(remainingLockoutSeconds(now))
        }

        val saltBase64 = prefs.fallbackPinSalt
        val expectedHashBase64 = prefs.fallbackPinHash
        if (saltBase64.isNullOrBlank() || expectedHashBase64.isNullOrBlank()) {
            return PinVerifyResult.Invalid(MAX_ATTEMPTS_BEFORE_COOLDOWN)
        }

        val salt = Base64.decode(saltBase64, Base64.NO_WRAP)
        val expectedHash = Base64.decode(expectedHashBase64, Base64.NO_WRAP)
        val candidateHash = sha256WithSalt(salt, rawInput.trim().toByteArray(Charsets.UTF_8))

        val matches = MessageDigest.isEqual(candidateHash, expectedHash)
        // Zero sensitive intermediate arrays promptly
        candidateHash.fill(0)
        expectedHash.fill(0)

        return if (matches) {
            prefs.pinFailedAttempts = 0
            prefs.pinLockoutUntilMillis = 0L
            isAgentGateSuppressed = false
            JarvisAgentBus.clearStop()
            JarvisAgentBus.updateState {
                it.copy(statusText = "Unlocked.")
            }
            PinVerifyResult.Success
        } else {
            val attempts = prefs.pinFailedAttempts + 1
            prefs.pinFailedAttempts = attempts
            if (attempts >= MAX_ATTEMPTS_BEFORE_COOLDOWN) {
                val multiplier = 1 shl (attempts - MAX_ATTEMPTS_BEFORE_COOLDOWN).coerceAtMost(4)
                val cooldownMs = (BASE_COOLDOWN_MS * multiplier).coerceAtMost(MAX_COOLDOWN_MS)
                prefs.pinLockoutUntilMillis = now + cooldownMs
                PinVerifyResult.LockedOut(ceil(cooldownMs / 1000.0).toLong())
            } else {
                PinVerifyResult.Invalid(MAX_ATTEMPTS_BEFORE_COOLDOWN - attempts)
            }
        }
    }

    /**
     * Allows Hisham (once verified) to update the fallback PIN/password.
     * Stores only a freshly salted SHA-256 hash.
     */
    fun updateFallbackPin(newPin: String) {
        val cleaned = newPin.trim()
        if (cleaned.length < 4) return
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val hash = sha256WithSalt(salt, cleaned.toByteArray(Charsets.UTF_8))
        prefs.fallbackPinSalt = Base64.encodeToString(salt, Base64.NO_WRAP)
        prefs.fallbackPinHash = Base64.encodeToString(hash, Base64.NO_WRAP)
        prefs.pinFailedAttempts = 0
        prefs.pinLockoutUntilMillis = 0L
        hash.fill(0)
    }

    /**
     * Lazily seeds the salted SHA-256 hash on first run if no hash is stored yet.
     * Verification always runs exclusively against this salted hash in encrypted prefs.
     */
    private fun ensureFallbackPinInitialized() {
        if (!prefs.fallbackPinHash.isNullOrBlank() && !prefs.fallbackPinSalt.isNullOrBlank()) {
            return
        }
        val seedBytes = initialSeedBytes()
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val hash = sha256WithSalt(salt, seedBytes)
        prefs.fallbackPinSalt = Base64.encodeToString(salt, Base64.NO_WRAP)
        prefs.fallbackPinHash = Base64.encodeToString(hash, Base64.NO_WRAP)
        seedBytes.fill(0)
        hash.fill(0)
    }

    private fun initialSeedBytes(): ByteArray {
        // Initial fallback token ("hishamtp") converted directly to hash on first run
        // and never compared in plaintext during authentication.
        return byteArrayOf(104, 105, 115, 104, 97, 109, 116, 112)
    }

    private fun sha256WithSalt(salt: ByteArray, input: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(salt)
        md.update(input)
        return md.digest()
    }

    companion object {
        private const val TAG = "SecurityGateManager"
        private const val SALT_BYTES = 16
        private const val MAX_ATTEMPTS_BEFORE_COOLDOWN = 3
        private const val BASE_COOLDOWN_MS = 30_000L
        private const val MAX_COOLDOWN_MS = 5 * 60_000L
    }
}
