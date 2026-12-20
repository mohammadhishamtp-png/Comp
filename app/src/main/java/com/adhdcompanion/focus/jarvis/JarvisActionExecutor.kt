package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.adhdcompanion.focus.data.ai.JarvisActionCommand
import com.adhdcompanion.focus.data.ai.JarvisActionParams
import com.adhdcompanion.focus.data.ai.JarvisActionType
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.tts.SpeechManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

data class JarvisExecutionResult(
    val success: Boolean,
    val spokenReply: String,
    val action: JarvisActionType,
    val needsAccessibilitySettings: Boolean = false
)

/**
 * Executes all 14 structured [JarvisActionCommand] actions autonomously.
 *
 * Safety invariants:
 * - `pay_upi` ONLY launches a standard `upi://pay` intent for manual user confirmation;
 *   it never auto-clicks or bypasses UPI PIN screens.
 * - `run_termux` accepts `~/storage/` paths only and rejects `/sdcard` or `/storage/emulated/`.
 * - When `faceCheckOverride` is [FaceAuthResult.Mismatch] or security gate is suppressed,
 *   [SecurityGateManager.triggerAccessRestrictedLock] locks down the session immediately.
 */
class JarvisActionExecutor(
    context: Context,
    private val prefs: SecurePrefsManager,
    private val webDownloadAgent: WebDownloadAgent,
    private val screenAgentLoop: ScreenAgentLoop,
    private val speechManager: SpeechManager,
    private val securityGateManager: SecurityGateManager,
    private val callAgentManager: CallAgentManager
) {
    private val appContext = context.applicationContext

    suspend fun execute(
        command: JarvisActionCommand,
        faceCheckOverride: FaceAuthResult? = null,
        onSpeakUpdate: (String) -> Unit = {}
    ): JarvisExecutionResult {
        if (faceCheckOverride is FaceAuthResult.Mismatch || securityGateManager.isGateSuppressed()) {
            securityGateManager.triggerAccessRestrictedLock("Unauthorized face or locked gate")
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Access restricted, Hisham.",
                action = command.action
            )
        }

        return when (command.action) {
            JarvisActionType.OPEN_APP -> handleOpenApp(command.params, command.reply)
            JarvisActionType.LOCK_DEVICE -> handleLockDevice(command.reply)
            JarvisActionType.SET_SILENT_MODE -> handleSetSilentMode(command.params, command.reply)
            JarvisActionType.PAY_UPI -> handlePayUpi(command.params, command.reply)
            JarvisActionType.RUN_TERMUX -> handleRunTermux(command.params, command.reply)
            JarvisActionType.OPEN_URL -> handleOpenUrl(command.params, command.reply)
            JarvisActionType.BROWSE_AND_DOWNLOAD -> handleBrowseAndDownload(command.params, onSpeakUpdate)
            JarvisActionType.AUTO_TASK, JarvisActionType.SCREEN_AGENT -> handleScreenAgent(command.action, command.params, onSpeakUpdate)
            JarvisActionType.FIND_FILE -> handleFindFile(command.params)
            JarvisActionType.PLACE_CALL -> handlePlaceCall(command.params, command.reply, onSpeakUpdate)
            JarvisActionType.SEND_VOICE_NOTE -> handleSendVoiceNote(command.params, command.reply, onSpeakUpdate)
            JarvisActionType.SEND_WHATSAPP -> handleSendWhatsApp(command.params, command.reply, onSpeakUpdate)
            JarvisActionType.SEND_SMS -> handleSendSms(command.params, command.reply, onSpeakUpdate)
            JarvisActionType.SPEAK_ONLY -> JarvisExecutionResult(
                success = true,
                spokenReply = command.reply.ifBlank { "Done." },
                action = JarvisActionType.SPEAK_ONLY
            )
        }
    }

    /**
     * ONLY place in the entire app allowed to call `setRingerMode` / `setInterruptionFilter`.
     * Triggered strictly by an explicit user command ("silent mode on/off"), never touches STREAM_MUSIC.
     */
    private fun handleSetSilentMode(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val enable = params.silentEnabled ?: true
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (am == null || nm == null) {
            return JarvisExecutionResult(false, "Audio controls unavailable.", JarvisActionType.SET_SILENT_MODE)
        }
        if (!nm.isNotificationPolicyAccessGranted) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Grant Do Not Disturb access in Settings to change silent mode.",
                action = JarvisActionType.SET_SILENT_MODE
            )
        }
        return runCatching {
            if (enable) {
                am.setRingerMode(AudioManager.RINGER_MODE_SILENT)
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            } else {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                am.setRingerMode(AudioManager.RINGER_MODE_NORMAL)
            }
            val msg = reply.ifBlank { if (enable) "Silent mode on." else "Silent mode off." }
            JarvisExecutionResult(true, msg, JarvisActionType.SET_SILENT_MODE)
        }.getOrElse {
            JarvisExecutionResult(false, "Couldn't change silent mode.", JarvisActionType.SET_SILENT_MODE)
        }
    }

    private fun handlePlaceCall(
        params: JarvisActionParams,
        reply: String,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val target = params.contactOrNumber.ifBlank { params.contact }.trim()
        val script = params.spokenMessage.ifBlank { params.message }.trim()
        val res = callAgentManager.placeCall(
            contactOrNumber = target,
            spokenMessage = script,
            onStatusUpdate = onSpeakUpdate
        )
        return JarvisExecutionResult(
            success = res.success,
            spokenReply = if (res.success && script.isBlank()) reply.ifBlank { res.message } else res.message,
            action = JarvisActionType.PLACE_CALL
        )
    }

    private fun handleOpenApp(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val spokenName = params.appName.trim()
        if (spokenName.isBlank()) {
            return JarvisExecutionResult(false, "Which app should I open?", JarvisActionType.OPEN_APP)
        }
        val pm = appContext.packageManager
        val matchedPackage = resolveLaunchablePackage(pm, spokenName)
            ?: return JarvisExecutionResult(false, "I couldn't find $spokenName.", JarvisActionType.OPEN_APP)

        val launchIntent = pm.getLaunchIntentForPackage(matchedPackage)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return JarvisExecutionResult(false, "$spokenName can't be launched.", JarvisActionType.OPEN_APP)

        return runCatching {
            appContext.startActivity(launchIntent)
            JarvisExecutionResult(true, reply.ifBlank { "Opening $spokenName." }, JarvisActionType.OPEN_APP)
        }.getOrElse {
            JarvisExecutionResult(false, "Couldn't open $spokenName.", JarvisActionType.OPEN_APP)
        }
    }

    private fun handleLockDevice(reply: String): JarvisExecutionResult {
        val service = JarvisAccessibilityService.instance
        if (service != null && service.lockScreen()) {
            return JarvisExecutionResult(true, reply.ifBlank { "Locking now." }, JarvisActionType.LOCK_DEVICE)
        }
        val lockedViaAdmin = securityGateManager.isDeviceAdminActive() &&
            securityGateManager.triggerAccessRestrictedLock("Manual lock_device command")
        if (lockedViaAdmin) {
            return JarvisExecutionResult(true, reply.ifBlank { "Locking now." }, JarvisActionType.LOCK_DEVICE)
        }
        return JarvisExecutionResult(
            success = false,
            spokenReply = "Enable Kairos Voice Control in Accessibility first.",
            action = JarvisActionType.LOCK_DEVICE,
            needsAccessibilitySettings = true
        )
    }

    private fun handlePayUpi(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val upiId = params.upiId.trim()
        val amount = params.amount.trim()
        val payee = params.name.trim().ifBlank { "Payee" }

        if (upiId.isBlank() || amount.isBlank()) {
            val missing = if (upiId.isBlank()) "the UPI ID" else "the amount"
            return JarvisExecutionResult(false, "What is $missing?", JarvisActionType.PAY_UPI)
        }

        val uri = Uri.Builder()
            .scheme("upi")
            .authority("pay")
            .appendQueryParameter("pa", upiId)
            .appendQueryParameter("pn", payee)
            .appendQueryParameter("am", amount)
            .appendQueryParameter("cu", "INR")
            .build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return runCatching {
            appContext.startActivity(intent)
            JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Confirm the UPI PIN manually." },
                action = JarvisActionType.PAY_UPI
            )
        }.getOrElse {
            JarvisExecutionResult(false, "No UPI app found to handle this payment.", JarvisActionType.PAY_UPI)
        }
    }

    private fun handleRunTermux(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val script = params.script.trim()
        if (script.isBlank()) {
            return JarvisExecutionResult(false, "Which Termux script should I run?", JarvisActionType.RUN_TERMUX)
        }
        val lower = script.lowercase(Locale.ROOT)
        if (lower.contains("/sdcard") || lower.contains("/storage/emulated")) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Please use tilde storage paths instead of sdcard.",
                action = JarvisActionType.RUN_TERMUX
            )
        }

        val intent = Intent(TERMUX_ACTION_RUN).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_SERVICE)
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", script))
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
        }

        return runCatching {
            appContext.startService(intent)
            JarvisExecutionResult(true, reply.ifBlank { "Running that in Termux." }, JarvisActionType.RUN_TERMUX)
        }.getOrElse {
            JarvisExecutionResult(false, "Couldn't reach Termux. Check allow-external-apps.", JarvisActionType.RUN_TERMUX)
        }
    }

    private fun handleOpenUrl(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val safeUrl = webDownloadAgent.normalizeUrl(params.url)
            ?: return JarvisExecutionResult(false, "I need a valid web link.", JarvisActionType.OPEN_URL)
        return runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            JarvisExecutionResult(true, reply.ifBlank { "Opening that link." }, JarvisActionType.OPEN_URL)
        }.getOrElse {
            JarvisExecutionResult(false, "Couldn't open that link.", JarvisActionType.OPEN_URL)
        }
    }

    private suspend fun handleBrowseAndDownload(
        params: JarvisActionParams,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val res = webDownloadAgent.browseAndDownload(
            rawUrl = params.url,
            query = params.query.ifBlank { params.filename },
            useTermux = params.useTermux,
            onSpeakUpdate = onSpeakUpdate
        )
        return JarvisExecutionResult(res.success, res.message, JarvisActionType.BROWSE_AND_DOWNLOAD)
    }

    private suspend fun handleScreenAgent(
        action: JarvisActionType,
        params: JarvisActionParams,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val goal = params.goal.ifBlank { params.query.ifBlank { params.message } }.trim()
        if (goal.isBlank()) {
            return JarvisExecutionResult(false, "Tell me what you want me to do on screen.", action)
        }
        val res = screenAgentLoop.runGoal(goal = goal, onSpeakUpdate = onSpeakUpdate)
        val needsA11y = !res.success && JarvisAccessibilityService.instance == null
        return JarvisExecutionResult(res.success, res.spokenSummary, action, needsA11y)
    }

    private suspend fun handleFindFile(params: JarvisActionParams): JarvisExecutionResult {
        val query = params.filename.ifBlank { params.query }.trim()
        val res = webDownloadAgent.findLocalFile(query)
        return JarvisExecutionResult(res.success, res.message, JarvisActionType.FIND_FILE)
    }

    private suspend fun handleSendVoiceNote(
        params: JarvisActionParams,
        reply: String,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val msg = params.message.trim()
        if (msg.isBlank()) {
            return JarvisExecutionResult(false, "What should I say in the voice note?", JarvisActionType.SEND_VOICE_NOTE)
        }

        val voiceDir = File(appContext.cacheDir, "voice_notes").apply { mkdirs() }
        val wavFile = File(voiceDir, "kairos_note_${System.currentTimeMillis()}.wav")

        val synthesized = suspendCancellableCoroutine<Boolean> { cont ->
            speechManager.synthesizeToWavFile(msg, wavFile) { ok ->
                if (cont.isActive) cont.resume(ok)
            }
        }
        if (!synthesized || !wavFile.exists()) {
            return JarvisExecutionResult(false, "Couldn't synthesize the voice note.", JarvisActionType.SEND_VOICE_NOTE)
        }

        val contentUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            wavFile
        )
        val phone = lookupContactPhone(params.contact)?.filter { it.isDigit() }
        val whatsappPkg = resolveWhatsAppPackage()
            ?: return JarvisExecutionResult(false, "WhatsApp isn't available right now.", JarvisActionType.SEND_VOICE_NOTE)

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            setPackage(whatsappPkg)
            putExtra(Intent.EXTRA_STREAM, contentUri)
            if (!phone.isNullOrBlank()) {
                putExtra("jid", "$phone@s.whatsapp.net")
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        if (JarvisAgentBus.isStopRequested()) {
            return JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_VOICE_NOTE)
        }
        val launched = runCatching {
            appContext.startActivity(shareIntent)
            true
        }.getOrDefault(false)

        if (!launched) {
            return JarvisExecutionResult(false, "WhatsApp isn't available right now.", JarvisActionType.SEND_VOICE_NOTE)
        }

        if (!prefs.autoExecuteMode) {
            return JarvisExecutionResult(
                success = true,
                spokenReply = "Voice note ready in WhatsApp.",
                action = JarvisActionType.SEND_VOICE_NOTE
            )
        }

        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Enable Kairos Accessibility so I can tap Send automatically.",
                action = JarvisActionType.SEND_VOICE_NOTE,
                needsAccessibilitySettings = true
            )
        }

        var clickedSend = false
        for (attempt in 0 until 6) {
            if (JarvisAgentBus.isStopRequested()) {
                return JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_VOICE_NOTE)
            }
            delay(if (attempt == 0) 900L else 550L)
            if (service.clickSendButton()) {
                clickedSend = true
                break
            }
        }

        if (clickedSend) {
            return JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Voice note sent on WhatsApp." },
                action = JarvisActionType.SEND_VOICE_NOTE
            )
        }

        // Vision/UI-tree fallback via ScreenAgentLoop when direct send ID didn't match
        if (!prefs.geminiApiKey.isNullOrBlank() && !JarvisAgentBus.isStopRequested()) {
            val agentRes = screenAgentLoop.runGoal(
                goal = "Finish sending the attached audio voice note in WhatsApp by tapping the Send button and confirm it is sent.",
                maxSteps = 5,
                onSpeakUpdate = onSpeakUpdate
            )
            if (agentRes.success) {
                return JarvisExecutionResult(true, reply.ifBlank { "Voice note sent on WhatsApp." }, JarvisActionType.SEND_VOICE_NOTE)
            }
        }

        return JarvisExecutionResult(
            success = false,
            spokenReply = "WhatsApp opened, but I couldn't confirm the voice note sent.",
            action = JarvisActionType.SEND_VOICE_NOTE
        )
    }

    private suspend fun handleSendWhatsApp(
        params: JarvisActionParams,
        reply: String,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val msg = params.message.trim()
        val contact = params.contact.trim()
        if (msg.isBlank()) {
            return JarvisExecutionResult(false, "What should I send on WhatsApp?", JarvisActionType.SEND_WHATSAPP)
        }
        val whatsappPkg = resolveWhatsAppPackage()
            ?: return JarvisExecutionResult(false, "WhatsApp isn't installed.", JarvisActionType.SEND_WHATSAPP)

        val phone = lookupContactPhone(contact)?.filter { it.isDigit() }
        // Use whatsapp://send deep link ONLY as entry step (never wa.me manual-send stop).
        val entryIntent = if (!phone.isNullOrBlank()) {
            Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://send?phone=$phone")).apply {
                setPackage(whatsappPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                setPackage(whatsappPkg)
                putExtra(Intent.EXTRA_TEXT, msg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        if (JarvisAgentBus.isStopRequested()) {
            return JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_WHATSAPP)
        }
        val launched = runCatching {
            appContext.startActivity(entryIntent)
            true
        }.getOrDefault(false)
        if (!launched) {
            return JarvisExecutionResult(false, "Couldn't open WhatsApp.", JarvisActionType.SEND_WHATSAPP)
        }

        if (!prefs.autoExecuteMode) {
            return JarvisExecutionResult(true, "Opened WhatsApp draft.", JarvisActionType.SEND_WHATSAPP)
        }

        val service = JarvisAccessibilityService.instance
            ?: return JarvisExecutionResult(
                success = false,
                spokenReply = "Enable Kairos Accessibility to send WhatsApp messages automatically.",
                action = JarvisActionType.SEND_WHATSAPP,
                needsAccessibilitySettings = true
            )

        val sent = performAutoSendWithVerification(
            service = service,
            message = msg,
            appLabel = "WhatsApp",
            fallbackGoal = if (!phone.isNullOrBlank()) {
                "Send the exact message \"$msg\" in the open WhatsApp chat by injecting/typing it if missing, tapping Send, and verifying it was sent."
            } else {
                "Select contact \"$contact\" in WhatsApp if prompted, ensure message \"$msg\" is in the box, tap Send, and confirm it was sent."
            },
            needsInjectWhenMissing = !phone.isNullOrBlank(),
            onSpeakUpdate = onSpeakUpdate
        )

        return when (sent) {
            AutoSendOutcome.SENT -> JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "WhatsApp message sent." },
                action = JarvisActionType.SEND_WHATSAPP
            )
            AutoSendOutcome.STOPPED -> JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_WHATSAPP)
            AutoSendOutcome.FAILED -> JarvisExecutionResult(
                success = false,
                spokenReply = "Couldn't confirm the WhatsApp message was sent.",
                action = JarvisActionType.SEND_WHATSAPP
            )
        }
    }

    private suspend fun handleSendSms(
        params: JarvisActionParams,
        reply: String,
        onSpeakUpdate: (String) -> Unit
    ): JarvisExecutionResult {
        val msg = params.message.trim()
        val contact = params.contact.trim()
        if (msg.isBlank() || contact.isBlank()) {
            return JarvisExecutionResult(false, "Tell me who to text and the message.", JarvisActionType.SEND_SMS)
        }
        val phone = lookupContactPhone(contact) ?: contact.filter { it.isDigit() || it == '+' }
        val hasSmsPerm = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED

        if (JarvisAgentBus.isStopRequested()) {
            return JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_SMS)
        }
        if (hasSmsPerm && phone.length >= 6) {
            val sent = runCatching {
                val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    appContext.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                smsManager?.sendTextMessage(phone, null, msg, null, null)
                true
            }.getOrDefault(false)
            if (sent) {
                return JarvisExecutionResult(true, reply.ifBlank { "Text sent." }, JarvisActionType.SEND_SMS)
            }
        }

        if (JarvisAgentBus.isStopRequested()) {
            return JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_SMS)
        }
        // Entry step only — inject/paste Malayalam or English text and click Send automatically
        val entryIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(phone)}")).apply {
            putExtra("sms_body", msg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching {
            appContext.startActivity(entryIntent)
            true
        }.getOrDefault(false)
        if (!launched) {
            return JarvisExecutionResult(false, "Couldn't open Messages.", JarvisActionType.SEND_SMS)
        }

        if (!prefs.autoExecuteMode) {
            return JarvisExecutionResult(true, "Opened Messages draft.", JarvisActionType.SEND_SMS)
        }

        val service = JarvisAccessibilityService.instance
            ?: return JarvisExecutionResult(
                success = false,
                spokenReply = "Enable Kairos Accessibility or SMS permission to send automatically.",
                action = JarvisActionType.SEND_SMS,
                needsAccessibilitySettings = true
            )

        val outcome = performAutoSendWithVerification(
            service = service,
            message = msg,
            appLabel = "Messages",
            fallbackGoal = "Send the SMS message \"$msg\" in the open Messages app by tapping the Send button and confirming it was sent.",
            needsInjectWhenMissing = true,
            onSpeakUpdate = onSpeakUpdate
        )

        return when (outcome) {
            AutoSendOutcome.SENT -> JarvisExecutionResult(true, reply.ifBlank { "Text sent." }, JarvisActionType.SEND_SMS)
            AutoSendOutcome.STOPPED -> JarvisExecutionResult(false, "Stopped.", JarvisActionType.SEND_SMS)
            AutoSendOutcome.FAILED -> JarvisExecutionResult(
                success = false,
                spokenReply = "Couldn't confirm the text was sent.",
                action = JarvisActionType.SEND_SMS
            )
        }
    }

    private enum class AutoSendOutcome { SENT, STOPPED, FAILED }

    private suspend fun performAutoSendWithVerification(
        service: JarvisAccessibilityService,
        message: String,
        appLabel: String,
        fallbackGoal: String,
        needsInjectWhenMissing: Boolean,
        onSpeakUpdate: (String) -> Unit
    ): AutoSendOutcome {
        // Wait up to ~4.5s for composer to load
        var composerReady = false
        for (i in 0 until 9) {
            if (JarvisAgentBus.isStopRequested()) return AutoSendOutcome.STOPPED
            delay(500L)
            if (service.hasComposerVisible()) {
                composerReady = true
                break
            }
        }

        if (composerReady) {
            if (needsInjectWhenMissing && service.isComposerEmptyOrSent(message)) {
                service.injectTextIntoComposer(message)
                delay(350L)
            }

            for (attempt in 0 until 3) {
                if (JarvisAgentBus.isStopRequested()) return AutoSendOutcome.STOPPED
                if (service.clickSendButton()) {
                    delay(750L)
                    if (service.isComposerEmptyOrSent(message)) {
                        return AutoSendOutcome.SENT
                    }
                }
                delay(400L)
            }
        }

        // Vision / UI-tree fallback using ScreenAgentLoop
        if (!prefs.geminiApiKey.isNullOrBlank() && !JarvisAgentBus.isStopRequested()) {
            val agentRes = screenAgentLoop.runGoal(
                goal = fallbackGoal,
                maxSteps = 5,
                onSpeakUpdate = onSpeakUpdate
            )
            if (agentRes.success && (service.isComposerEmptyOrSent(message) || !service.hasComposerVisible())) {
                return AutoSendOutcome.SENT
            }
            if (JarvisAgentBus.isStopRequested()) return AutoSendOutcome.STOPPED
        }

        onSpeakUpdate("Opened $appLabel, but Send wasn't confirmed.")
        return AutoSendOutcome.FAILED
    }

    private fun resolveWhatsAppPackage(): String? {
        val pm = appContext.packageManager
        val candidates = listOf("com.whatsapp", "com.whatsapp.w4b")
        return candidates.firstOrNull { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }
    }

    private fun lookupContactPhone(nameOrAlias: String): String? {
        val query = nameOrAlias.trim()
        if (query.isEmpty()) return null
        if (query.any { it.isDigit() } && query.filter { it.isDigit() }.length >= 7) {
            return query
        }
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext, Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return null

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

    private fun resolveLaunchablePackage(pm: PackageManager, spokenName: String): String? {
        val target = spokenName.lowercase(Locale.ROOT).trim()
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, 0)
        val exact = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase(Locale.ROOT).trim() == target
        }
        if (exact != null) return exact.activityInfo.packageName

        val partial = apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase(Locale.ROOT)
            label.contains(target) || target.contains(label)
        }
        return partial?.activityInfo?.packageName
    }

    companion object {
        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_RUN_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_ACTION_RUN = "com.termux.RUN_COMMAND"

        val SENSITIVE_ACTIONS: Set<JarvisActionType> = setOf(
            JarvisActionType.PAY_UPI,
            JarvisActionType.PLACE_CALL,
            JarvisActionType.SEND_WHATSAPP,
            JarvisActionType.SEND_VOICE_NOTE,
            JarvisActionType.SEND_SMS,
            JarvisActionType.LOCK_DEVICE
        )
    }
}
