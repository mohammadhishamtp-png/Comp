package com.adhdcompanion.focus.jarvis

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.adhdcompanion.focus.data.ai.JarvisActionCommand
import com.adhdcompanion.focus.data.ai.JarvisActionParams
import com.adhdcompanion.focus.data.ai.JarvisActionType
import java.util.Locale

data class JarvisExecutionResult(
    val success: Boolean,
    val spokenReply: String,
    val action: JarvisActionType,
    val needsAccessibilitySettings: Boolean = false
)

/**
 * Executes structured [JarvisActionCommand] actions returned by [com.adhdcompanion.focus.data.ai.ActionRouter].
 *
 * Safety invariants:
 * - `pay_upi` ONLY launches a standard `upi://pay` intent for manual user confirmation;
 *   it never auto-clicks or interacts with UPI PIN screens.
 * - `run_termux` accepts `~/storage/` paths only and rejects `/sdcard` references.
 */
class JarvisActionExecutor(context: Context) {

    private val appContext = context.applicationContext

    fun execute(command: JarvisActionCommand): JarvisExecutionResult {
        return when (command.action) {
            JarvisActionType.OPEN_APP -> handleOpenApp(command.params, command.reply)
            JarvisActionType.LOCK_DEVICE -> handleLockDevice(command.reply)
            JarvisActionType.PAY_UPI -> handlePayUpi(command.params, command.reply)
            JarvisActionType.RUN_TERMUX -> handleRunTermux(command.params, command.reply)
            JarvisActionType.SPEAK_ONLY -> JarvisExecutionResult(
                success = true,
                spokenReply = command.reply.ifBlank { "Done." },
                action = JarvisActionType.SPEAK_ONLY
            )
        }
    }

    private fun handleOpenApp(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val spokenName = params.appName.trim()
        if (spokenName.isBlank()) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Which app should I open?",
                action = JarvisActionType.OPEN_APP
            )
        }

        val pm = appContext.packageManager
        val matchedPackage = resolveLaunchablePackage(pm, spokenName)
            ?: return JarvisExecutionResult(
                success = false,
                spokenReply = "I couldn't find $spokenName.",
                action = JarvisActionType.OPEN_APP
            )

        val launchIntent = pm.getLaunchIntentForPackage(matchedPackage)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return JarvisExecutionResult(
            success = false,
            spokenReply = "$spokenName can't be launched.",
            action = JarvisActionType.OPEN_APP
        )

        return runCatching {
            appContext.startActivity(launchIntent)
            JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Opening $spokenName." },
                action = JarvisActionType.OPEN_APP
            )
        }.getOrElse {
            JarvisExecutionResult(
                success = false,
                spokenReply = "Couldn't open $spokenName.",
                action = JarvisActionType.OPEN_APP
            )
        }
    }

    private fun resolveLaunchablePackage(pm: PackageManager, query: String): String? {
        val normalizedQuery = query.lowercase(Locale.ROOT).trim()
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }

        var partialMatch: String? = null
        for (info in resolveInfos) {
            val pkg = info.activityInfo?.packageName ?: continue
            val label = info.loadLabel(pm).toString().lowercase(Locale.ROOT).trim()
            if (label == normalizedQuery || pkg.lowercase(Locale.ROOT) == normalizedQuery) {
                return pkg
            }
            if (partialMatch == null && (label.contains(normalizedQuery) || normalizedQuery.contains(label))) {
                partialMatch = pkg
            }
        }
        return partialMatch
    }

    private fun handleLockDevice(reply: String): JarvisExecutionResult {
        val service = JarvisAccessibilityService.instance
        if (service == null) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Enable Kairos Voice Control in Accessibility Settings.",
                action = JarvisActionType.LOCK_DEVICE,
                needsAccessibilitySettings = true
            )
        }
        val locked = service.lockScreen()
        return if (locked) {
            JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Locking screen." },
                action = JarvisActionType.LOCK_DEVICE
            )
        } else {
            JarvisExecutionResult(
                success = false,
                spokenReply = "Couldn't lock the screen.",
                action = JarvisActionType.LOCK_DEVICE
            )
        }
    }

    private fun handlePayUpi(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val upiId = params.upiId.trim()
        val amountRaw = params.amount.trim().replace(",", "").removePrefix("₹")
        val payeeName = params.name.trim()

        if (upiId.isBlank() && amountRaw.isBlank()) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Which UPI ID and amount should I use?",
                action = JarvisActionType.PAY_UPI
            )
        }
        if (upiId.isBlank() || !upiId.contains("@")) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "What UPI ID should I pay?",
                action = JarvisActionType.PAY_UPI
            )
        }
        val amountValue = amountRaw.toDoubleOrNull()
        if (amountRaw.isBlank() || amountValue == null || amountValue <= 0.0) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "What amount should I send?",
                action = JarvisActionType.PAY_UPI
            )
        }

        val uriBuilder = Uri.Builder()
            .scheme("upi")
            .authority("pay")
            .appendQueryParameter("pa", upiId)
            .appendQueryParameter("am", amountRaw)
            .appendQueryParameter("cu", "INR")
        if (payeeName.isNotBlank()) {
            uriBuilder.appendQueryParameter("pn", payeeName)
        }

        val intent = Intent(Intent.ACTION_VIEW, uriBuilder.build()).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        if (intent.resolveActivity(appContext.packageManager) == null) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "No UPI app found on this tablet.",
                action = JarvisActionType.PAY_UPI
            )
        }

        // Launch standard intent only — user always reviews & enters UPI PIN manually.
        return runCatching {
            appContext.startActivity(intent)
            JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Confirm payment in your UPI app." },
                action = JarvisActionType.PAY_UPI
            )
        }.getOrElse {
            JarvisExecutionResult(
                success = false,
                spokenReply = "Couldn't open your UPI app.",
                action = JarvisActionType.PAY_UPI
            )
        }
    }

    private fun handleRunTermux(params: JarvisActionParams, reply: String): JarvisExecutionResult {
        val rawScript = params.script.trim()
        if (rawScript.isBlank()) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Which Termux script should I run?",
                action = JarvisActionType.RUN_TERMUX
            )
        }

        val lower = rawScript.lowercase(Locale.ROOT)
        if (lower.contains("/sdcard") || lower.contains("/storage/emulated/")) {
            return JarvisExecutionResult(
                success = false,
                spokenReply = "Use a tilde storage path instead of sdcard.",
                action = JarvisActionType.RUN_TERMUX
            )
        }

        val normalizedCommand = if (rawScript.startsWith("~/")) {
            rawScript
        } else {
            "~/storage/$rawScript"
        }

        val intent = Intent(TERMUX_ACTION_RUN_COMMAND).apply {
            component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_SERVICE)
            putExtra(TERMUX_EXTRA_PATH, TERMUX_BASH_PATH)
            putExtra(TERMUX_EXTRA_ARGUMENTS, arrayOf("-lc", normalizedCommand))
            putExtra(TERMUX_EXTRA_WORKDIR, TERMUX_HOME_DIR)
            putExtra(TERMUX_EXTRA_BACKGROUND, false)
        }

        return runCatching {
            appContext.startService(intent)
            JarvisExecutionResult(
                success = true,
                spokenReply = reply.ifBlank { "Running Termux script." },
                action = JarvisActionType.RUN_TERMUX
            )
        }.getOrElse { err ->
            val msg = when (err) {
                is SecurityException -> "Allow Termux command permission first."
                else -> "Couldn't reach Termux."
            }
            JarvisExecutionResult(
                success = false,
                spokenReply = msg,
                action = JarvisActionType.RUN_TERMUX
            )
        }
    }

    companion object {
        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_RUN_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        private const val TERMUX_EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
        private const val TERMUX_EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        private const val TERMUX_EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        private const val TERMUX_EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        private const val TERMUX_BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
        private const val TERMUX_HOME_DIR = "/data/data/com.termux/files/home"
    }
}
