package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.tts.SpeechManager
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

data class CallAgentResult(
    val success: Boolean,
    val message: String,
    val uplinkRestrictionNoted: Boolean = false
)

/**
 * Autonomous outbound calling manager with optional scripted TTS message delivery.
 *
 * Uses `TelephonyCallback` on API 31+ and falls back to `PhoneStateListener` on API 26–30.
 *
 * Important Android firmware limitation:
 * Standard third-party APKs are NOT allowed to inject app TTS audio directly into the
 * cellular voice uplink stream (`VOICE_CALL`). When `CALL_STATE_OFFHOOK` fires and a
 * `spoken_message` is provided, Kairos enables speakerphone (if toggled ON) and plays the
 * TTS message aloud as a best-effort fallback, then surfaces a status log/toast offering
 * WhatsApp/VoIP voice-note fallback for guaranteed crisp delivery.
 */
class CallAgentManager(
    context: Context,
    private val prefs: SecurePrefsManager,
    private val securityGateManager: SecurityGateManager,
    private val speechManager: SpeechManager
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val telephonyManager = appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private var activeTelephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneStateListener: PhoneStateListener? = null
    private var pendingScriptedMessage: String? = null
    private var hasPlayedScriptForCurrentCall = false

    fun placeCall(
        contactOrNumber: String,
        spokenMessage: String = "",
        onStatusUpdate: (String) -> Unit = {}
    ): CallAgentResult {
        if (securityGateManager.isGateSuppressed()) {
            securityGateManager.triggerAccessRestrictedLock("Attempted call while security gate locked")
            return CallAgentResult(false, "Access restricted, Hisham.")
        }

        val rawTarget = contactOrNumber.trim()
        if (rawTarget.isBlank()) {
            return CallAgentResult(false, "Who should I call?")
        }

        val resolvedNumber = resolveContactOrNumber(rawTarget)
            ?: return CallAgentResult(false, "Couldn't find a phone number for $rawTarget.")

        val hasCallPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasCallPerm) {
            // Fall back to dialer if CALL_PHONE runtime permission hasn't been granted yet
            val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(resolvedNumber)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                appContext.startActivity(dialIntent)
                CallAgentResult(false, "Phone call permission needed. Opened dialer for $rawTarget.")
            }.getOrElse {
                CallAgentResult(false, "Phone call permission missing.")
            }
        }

        val cleanedScript = spokenMessage.trim()
        pendingScriptedMessage = cleanedScript.ifBlank { null }
        hasPlayedScriptForCurrentCall = false

        if (cleanedScript.isNotBlank()) {
            registerCallStateMonitor(onStatusUpdate)
        }

        val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(resolvedNumber)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return runCatching {
            appContext.startActivity(callIntent)
            if (cleanedScript.isNotBlank()) {
                CallAgentResult(
                    success = true,
                    message = "Calling $rawTarget. Note: carrier firmware may block TTS on cellular uplink.",
                    uplinkRestrictionNoted = true
                )
            } else {
                CallAgentResult(success = true, message = "Calling $rawTarget.")
            }
        }.getOrElse { err ->
            unregisterCallStateMonitor()
            pendingScriptedMessage = null
            Log.e(TAG, "Failed to place call", err)
            CallAgentResult(false, "Couldn't place the call to $rawTarget.")
        }
    }

    /**
     * Synthesizes [message] into a WAV voice note and shares it via WhatsApp as a reliable
     * fallback when cellular uplink TTS routing is restricted by device firmware.
     */
    suspend fun sendWhatsAppVoiceNoteFallback(contactOrNumber: String, message: String): CallAgentResult {
        val cleaned = message.trim()
        if (cleaned.isBlank()) {
            return CallAgentResult(false, "No message provided for the voice note.")
        }

        val voiceDir = File(appContext.cacheDir, "voice_notes").apply { mkdirs() }
        val wavFile = File(voiceDir, "kairos_call_fallback_${System.currentTimeMillis()}.wav")

        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            speechManager.synthesizeToWavFile(cleaned, wavFile) { result ->
                if (cont.isActive) cont.resume(result)
            }
        }
        if (!ok || !wavFile.exists()) {
            return CallAgentResult(false, "Couldn't create the WhatsApp voice note.")
        }

        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            wavFile
        )
        val phone = resolveContactOrNumber(contactOrNumber)?.filter { it.isDigit() }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            setPackage("com.whatsapp")
            putExtra(Intent.EXTRA_STREAM, uri)
            if (!phone.isNullOrBlank()) {
                putExtra("jid", "$phone@s.whatsapp.net")
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(shareIntent)
            CallAgentResult(true, "Opened WhatsApp voice note fallback.")
        }.getOrElse {
            CallAgentResult(false, "WhatsApp isn't available for the voice-note fallback.")
        }
    }

    private fun registerCallStateMonitor(onStatusUpdate: (String) -> Unit) {
        unregisterCallStateMonitor()
        val tm = telephonyManager ?: return
        val hasPhoneStatePerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneStatePerm) {
            Log.w(TAG, "READ_PHONE_STATE missing; cannot observe CALL_STATE_OFFHOOK for scripted TTS.")
            showToast("Grant Phone State permission to trigger speakerphone TTS during calls.")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleCallState(state, onStatusUpdate)
                }
            }
            activeTelephonyCallback = callback
            runCatching { tm.registerTelephonyCallback(appContext.mainExecutor, callback) }
                .onFailure { Log.w(TAG, "TelephonyCallback registration failed: ${it.message}") }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    handleCallState(state, onStatusUpdate)
                }
            }
            legacyPhoneStateListener = listener
            @Suppress("DEPRECATION")
            runCatching { tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE) }
                .onFailure { Log.w(TAG, "PhoneStateListener registration failed: ${it.message}") }
        }
    }

    private fun handleCallState(state: Int, onStatusUpdate: (String) -> Unit) {
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                val script = pendingScriptedMessage
                if (!script.isNullOrBlank() && !hasPlayedScriptForCurrentCall) {
                    hasPlayedScriptForCurrentCall = true
                    if (prefs.callSpeakerphoneEnabled) {
                        enableSpeakerphone(true)
                    }
                    // Give the call audio path a moment to connect before speaking
                    mainHandler.postDelayed({
                        val note = "Playing message via speakerphone. Android firmware may block TTS on cellular uplink — use WhatsApp voice note if unheard."
                        Log.i(TAG, note)
                        showToast(note)
                        onStatusUpdate(note)
                        speechManager.speakNativeOnly(script)
                    }, 1_800L)
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (hasPlayedScriptForCurrentCall) {
                    enableSpeakerphone(false)
                    pendingScriptedMessage = null
                    hasPlayedScriptForCurrentCall = false
                    unregisterCallStateMonitor()
                }
            }
        }
    }

    private fun enableSpeakerphone(enable: Boolean) {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (enable) {
                    val speaker = am.availableCommunicationDevices.firstOrNull {
                        it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) am.setCommunicationDevice(speaker)
                } else {
                    am.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = enable
            }
        }.onFailure { err ->
            Log.w(TAG, "Speakerphone toggle failed: ${err.message}")
        }
    }

    fun unregisterCallStateMonitor() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = activeTelephonyCallback as? TelephonyCallback
            if (cb != null) {
                runCatching { tm.unregisterTelephonyCallback(cb) }
                activeTelephonyCallback = null
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = legacyPhoneStateListener
            if (listener != null) {
                @Suppress("DEPRECATION")
                runCatching { tm.listen(listener, PhoneStateListener.LISTEN_NONE) }
                legacyPhoneStateListener = null
            }
        }
    }

    fun resolveContactOrNumber(nameOrAlias: String): String? {
        val query = nameOrAlias.trim()
        if (query.isEmpty()) return null
        val digitsOnly = query.filter { it.isDigit() || it == '+' }
        if (digitsOnly.filter { it.isDigit() }.length >= 7) {
            return digitsOnly
        }

        val hasContactsPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasContactsPerm) return null

        val aliases = expandAliases(query)
        for (candidate in aliases) {
            val match = queryContactPhone(candidate)
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    private fun expandAliases(input: String): List<String> {
        val low = input.lowercase(Locale.ROOT).trim()
        return when (low) {
            "mom", "mum", "mother", "amma", "umma" -> listOf(input, "umma", "amma", "mom", "mother")
            "dad", "father", "appa", "uppa", "abba" -> listOf(input, "uppa", "appa", "dad", "father")
            "bro", "brother", "ikka" -> listOf(input, "ikka", "brother", "bro")
            "sis", "sister", "itha" -> listOf(input, "itha", "sister", "sis")
            else -> listOf(input)
        }.distinct()
    }

    private fun queryContactPhone(query: String): String? {
        return runCatching {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$query%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(1) else null
            }
        }.getOrNull()
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val TAG = "CallAgentManager"
    }
}
