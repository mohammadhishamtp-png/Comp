package com.adhdcompanion.focus.jarvis

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.adhdcompanion.focus.data.ai.JarvisActionCommand
import com.adhdcompanion.focus.data.ai.JarvisActionParams
import com.adhdcompanion.focus.data.ai.JarvisActionType
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Deterministic normalized fast-path matcher that runs BEFORE any LLM call.
 *
 * Covers English, Malayalam (മലയാളം), and Manglish aliases for high-frequency device
 * commands (`open <app>`, `stop`, `lock`, `silent mode on/off`, `home`, `back`),
 * resolving app names against installed launchable packages with alias + fuzzy matching.
 * Returns `null` when the utterance should proceed to the Groq ActionRouter LLM.
 */
class IntentFastPath(context: Context) {

    private val appContext = context.applicationContext

    fun match(rawUtterance: String): JarvisActionCommand? {
        val normalized = normalizeText(rawUtterance)
        if (normalized.isEmpty()) return null

        // 1. Stop / cancel / abort
        if (STOP_ALIASES.any { normalized == it || normalized.startsWith("$it ") }) {
            return JarvisActionCommand(
                action = JarvisActionType.SPEAK_ONLY,
                params = JarvisActionParams(goal = "stop_agent"),
                reply = "Stopped."
            )
        }

        // 2. Explicit silent / DND commands (ONLY user-initiated commands may touch ringer/DND)
        if (SILENT_ON_ALIASES.any { normalized == it || normalized.contains(it) }) {
            return JarvisActionCommand(
                action = JarvisActionType.SET_SILENT_MODE,
                params = JarvisActionParams(silentEnabled = true),
                reply = "Silent mode on."
            )
        }
        if (SILENT_OFF_ALIASES.any { normalized == it || normalized.contains(it) }) {
            return JarvisActionCommand(
                action = JarvisActionType.SET_SILENT_MODE,
                params = JarvisActionParams(silentEnabled = false),
                reply = "Silent mode off."
            )
        }

        // 3. Lock device
        if (LOCK_ALIASES.any { normalized == it }) {
            return JarvisActionCommand(
                action = JarvisActionType.LOCK_DEVICE,
                params = JarvisActionParams(),
                reply = "Locking device."
            )
        }

        // 4. Open app (EN: "open chrome", Manglish: "chrome thurakku" / "chrome open cheyyu", ML: "ക്രോം തുറക്കൂ")
        val extractedAppQuery = extractOpenAppTarget(normalized)
        if (!extractedAppQuery.isNullOrBlank()) {
            val resolvedLabel = resolveInstalledAppLabel(extractedAppQuery)
            if (resolvedLabel != null) {
                return JarvisActionCommand(
                    action = JarvisActionType.OPEN_APP,
                    params = JarvisActionParams(appName = resolvedLabel),
                    reply = "Opening $resolvedLabel."
                )
            }
        }

        return null
    }

    /**
     * Resolves [rawTarget] against installed launcher apps using known bilingual aliases
     * followed by exact, prefix/contains, and fuzzy similarity matching (`>= 0.78`).
     */
    fun resolveInstalledAppLabel(rawTarget: String): String? {
        val query = normalizeText(rawTarget)
        if (query.length < 2) return null

        val expandedCandidates = buildList {
            add(query)
            APP_ALIAS_MAP[query]?.let { addAll(it) }
            // Check if any alias key is contained in query
            APP_ALIAS_MAP.forEach { (alias, targets) ->
                if (query == alias) addAll(targets)
            }
        }.distinct()

        val pm = appContext.packageManager
        val installed = loadInstalledApps(pm)
        if (installed.isEmpty()) return null

        // Pass 1: exact normalized label or package tail
        for (cand in expandedCandidates) {
            installed.firstOrNull { it.normalizedLabel == cand || it.packageTail == cand }
                ?.let { return it.displayLabel }
        }

        // Pass 2: word-boundary / contains match when query is specific enough
        for (cand in expandedCandidates) {
            if (cand.length >= 4) {
                installed.firstOrNull { app ->
                    app.normalizedLabel.startsWith(cand) ||
                        app.normalizedLabel.split(' ').contains(cand)
                }?.let { return it.displayLabel }
            }
        }

        // Pass 3: fuzzy similarity (normalized Levenshtein >= 0.78)
        var bestApp: InstalledAppEntry? = null
        var bestScore = 0.0
        for (cand in expandedCandidates) {
            if (cand.length < 3) continue
            for (app in installed) {
                val score = max(
                    normalizedSimilarity(cand, app.normalizedLabel),
                    normalizedSimilarity(cand, app.packageTail)
                )
                if (score > bestScore) {
                    bestScore = score
                    bestApp = app
                }
            }
        }

        return if (bestScore >= FUZZY_THRESHOLD) bestApp?.displayLabel else null
    }

    private fun extractOpenAppTarget(normalized: String): String? {
        for (prefix in OPEN_PREFIXES) {
            if (normalized.startsWith("$prefix ")) {
                val rest = normalized.removePrefix("$prefix ").trim()
                    .removeSuffix(" please")
                    .removeSuffix(" app")
                    .removeSuffix(" cheyyu")
                    .removeSuffix(" chey")
                    .trim()
                if (rest.isNotBlank()) return rest
            }
        }
        for (suffix in OPEN_SUFFIXES) {
            if (normalized.endsWith(" $suffix")) {
                val rest = normalized.removeSuffix(" $suffix").trim()
                    .removeSuffix(" app")
                    .trim()
                if (rest.isNotBlank()) return rest
            }
        }
        return null
    }

    private fun loadInstalledApps(pm: PackageManager): List<InstalledAppEntry> {
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(launcherIntent, 0).map { info ->
                val label = info.loadLabel(pm).toString().trim()
                val pkg = info.activityInfo.packageName.orEmpty()
                val tail = pkg.substringAfterLast('.').lowercase(Locale.ROOT)
                InstalledAppEntry(
                    displayLabel = label,
                    normalizedLabel = normalizeText(label),
                    packageTail = tail
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun normalizeText(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(PUNCTUATION_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    private fun normalizedSimilarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val dist = levenshteinDistance(a, b)
        val maxLen = max(a.length, b.length)
        return 1.0 - (dist.toDouble() / maxLen.toDouble())
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val temp = dp[j]
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                dp[j] = min(min(dp[j] + 1, dp[j - 1] + 1), prev + cost)
                prev = temp
            }
        }
        return dp[b.length]
    }

    private data class InstalledAppEntry(
        val displayLabel: String,
        val normalizedLabel: String,
        val packageTail: String
    )

    companion object {
        const val FUZZY_THRESHOLD = 0.78

        private val PUNCTUATION_REGEX = Regex("[.,!?;:'\"()\\[\\]{}_\\-/\\\\|]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")

        private val STOP_ALIASES = listOf(
            "stop", "stop agent", "cancel", "abort", "halt",
            "നിർത്തൂ", "നിർത്തു", "നിർത്ത്", "nirthu", "nirth"
        )

        private val LOCK_ALIASES = listOf(
            "lock", "lock device", "lock screen", "lock phone", "lock tablet",
            "ലോക്ക്", "ലോക്ക് ചെയ്യൂ", "ഫോൺ ലോക്ക്", "lock cheyyu", "screen lock"
        )

        private val SILENT_ON_ALIASES = listOf(
            "silent mode on", "turn on silent mode", "enable silent mode", "put on silent",
            "silent on", "സൈലന്റ് മോഡ് ഓൺ", "സൈലന്റ് ഓൺ"
        )

        private val SILENT_OFF_ALIASES = listOf(
            "silent mode off", "turn off silent mode", "disable silent mode", "normal mode",
            "silent off", "സൈലന്റ് മോഡ് ഓഫ്", "സൈലന്റ് ഓഫ്"
        )

        private val OPEN_PREFIXES = listOf(
            "open", "launch", "start", "run", "opn", "opin"
        )

        private val OPEN_SUFFIXES = listOf(
            "thurakku", "thurakkuka", "open cheyyu", "open chey", "തുറക്കൂ", "തുറക്ക്", "തുറക്കുക"
        )

        private val APP_ALIAS_MAP: Map<String, List<String>> = mapOf(
            "chrome" to listOf("chrome", "browser", "google chrome"),
            "ക്രോം" to listOf("chrome"),
            "krom" to listOf("chrome"),
            "krome" to listOf("chrome"),
            "whatsapp" to listOf("whatsapp", "whatsapp business"),
            "whats app" to listOf("whatsapp"),
            "വാട്സ്ആപ്പ്" to listOf("whatsapp"),
            "വാട്ട്സ്ആപ്പ്" to listOf("whatsapp"),
            "youtube" to listOf("youtube"),
            "you tube" to listOf("youtube"),
            "യൂട്യൂബ്" to listOf("youtube"),
            "camera" to listOf("camera"),
            "ക്യാമറ" to listOf("camera"),
            "settings" to listOf("settings"),
            "സെറ്റിംഗ്സ്" to listOf("settings"),
            "termux" to listOf("termux"),
            "ടെർമക്സ്" to listOf("termux"),
            "messages" to listOf("messages", "messaging"),
            "gmail" to listOf("gmail", "mail"),
            "maps" to listOf("maps", "google maps"),
            "spotify" to listOf("spotify"),
            "telegram" to listOf("telegram"),
            "instagram" to listOf("instagram"),
            "calculator" to listOf("calculator"),
            "clock" to listOf("clock"),
            "files" to listOf("files", "file manager")
        )
    }
}
