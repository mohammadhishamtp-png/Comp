package com.adhdcompanion.focus.jarvis

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.adhdcompanion.focus.data.ai.JarvisActionCommand
import com.adhdcompanion.focus.data.ai.JarvisActionParams
import com.adhdcompanion.focus.data.ai.JarvisActionType
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

sealed interface FastPathResult {
    data class Matched(val command: JarvisActionCommand) : FastPathResult
    data class Ambiguous(
        val candidates: List<String>,
        val spokenQuestion: String
    ) : FastPathResult
    data object NotMatched : FastPathResult
}

sealed interface AppResolveResult {
    data class Resolved(val label: String, val score: Double) : AppResolveResult
    data class Ambiguous(val candidates: List<String>) : AppResolveResult
    data object NotFound : AppResolveResult
}

/**
 * Deterministic normalized fast-path matcher that runs BEFORE any LLM call.
 *
 * Phase 1 upgrade:
 * - Drops optional filler words (`the`, `app`, `player`, `application`, `please`) when matching.
 * - Scores installed apps using edit distance (Levenshtein), phonetic similarity (Soundex),
 *   and initialism/suffix/subsequence overlap (e.g., `"open the LC player"` -> `"VLC"`).
 * - If two distinct apps are close above threshold, asks `"VLC or LC Browser?"` instead of guessing.
 * - Provides [topInstalledAppLabels] (12 most-used installed apps) for the optional EN-only
 *   Whisper prompt.
 */
class IntentFastPath(context: Context) {

    private val appContext = context.applicationContext

    fun match(rawUtterance: String): JarvisActionCommand? {
        return when (val r = matchResult(rawUtterance)) {
            is FastPathResult.Matched -> r.command
            is FastPathResult.Ambiguous, FastPathResult.NotMatched -> null
        }
    }

    fun matchResult(rawUtterance: String): FastPathResult {
        val normalized = normalizeText(rawUtterance)
        if (normalized.isEmpty()) return FastPathResult.NotMatched

        // 1. Stop / cancel / abort
        if (STOP_ALIASES.any { normalized == it || normalized.startsWith("$it ") }) {
            return FastPathResult.Matched(
                JarvisActionCommand(
                    action = JarvisActionType.SPEAK_ONLY,
                    params = JarvisActionParams(goal = "stop_agent"),
                    reply = "Stopped."
                )
            )
        }

        // 2. Explicit silent / DND commands (ONLY user-initiated commands may touch ringer/DND)
        if (SILENT_ON_ALIASES.any { normalized == it || normalized.contains(it) }) {
            return FastPathResult.Matched(
                JarvisActionCommand(
                    action = JarvisActionType.SET_SILENT_MODE,
                    params = JarvisActionParams(silentEnabled = true),
                    reply = "Silent mode on."
                )
            )
        }
        if (SILENT_OFF_ALIASES.any { normalized == it || normalized.contains(it) }) {
            return FastPathResult.Matched(
                JarvisActionCommand(
                    action = JarvisActionType.SET_SILENT_MODE,
                    params = JarvisActionParams(silentEnabled = false),
                    reply = "Silent mode off."
                )
            )
        }

        // 3. Lock device
        if (LOCK_ALIASES.any { normalized == it }) {
            return FastPathResult.Matched(
                JarvisActionCommand(
                    action = JarvisActionType.LOCK_DEVICE,
                    params = JarvisActionParams(),
                    reply = "Locking device."
                )
            )
        }

        // 4. Open app (EN / Manglish / Malayalam) with ambiguity awareness
        val extractedAppQuery = extractOpenAppTarget(normalized)
        if (!extractedAppQuery.isNullOrBlank()) {
            when (val resolved = resolveApp(extractedAppQuery)) {
                is AppResolveResult.Resolved -> {
                    return FastPathResult.Matched(
                        JarvisActionCommand(
                            action = JarvisActionType.OPEN_APP,
                            params = JarvisActionParams(appName = resolved.label),
                            reply = "Opening ${resolved.label}."
                        )
                    )
                }
                is AppResolveResult.Ambiguous -> {
                    val c1 = resolved.candidates.getOrNull(0).orEmpty()
                    val c2 = resolved.candidates.getOrNull(1).orEmpty()
                    if (c1.isNotBlank() && c2.isNotBlank()) {
                        return FastPathResult.Ambiguous(
                            candidates = listOf(c1, c2),
                            spokenQuestion = "$c1 or $c2?"
                        )
                    }
                }
                AppResolveResult.NotFound -> Unit
            }
        }

        return FastPathResult.NotMatched
    }

    fun resolveInstalledAppLabel(rawTarget: String): String? {
        return when (val r = resolveApp(rawTarget)) {
            is AppResolveResult.Resolved -> r.label
            else -> null
        }
    }

    fun resolveApp(rawTarget: String): AppResolveResult {
        val rawNorm = normalizeText(rawTarget)
        val stripped = stripOptionalWords(rawNorm)
        val query = stripped.ifBlank { rawNorm }
        if (query.length < 2) return AppResolveResult.NotFound

        val expandedCandidates = buildList {
            add(query)
            if (rawNorm != query) add(rawNorm)
            APP_ALIAS_MAP[query]?.let { addAll(it) }
            APP_ALIAS_MAP[rawNorm]?.let { addAll(it) }
        }.distinct()

        val installed = loadInstalledApps(appContext.packageManager)
        if (installed.isEmpty()) return AppResolveResult.NotFound

        // Exact normalized match wins immediately unless two apps share the exact label
        for (cand in expandedCandidates) {
            val exactMatches = installed.filter {
                it.normalizedLabel == cand || it.strippedLabel == cand || it.packageTail == cand
            }.distinctBy { it.displayLabel.lowercase(Locale.ROOT) }
            if (exactMatches.size == 1) {
                return AppResolveResult.Resolved(exactMatches.first().displayLabel, 1.0)
            } else if (exactMatches.size > 1) {
                return AppResolveResult.Ambiguous(exactMatches.take(2).map { it.displayLabel })
            }
        }

        // Combined score: edit distance + phonetic similarity + initialism/suffix/token overlap
        val scored = installed.map { app ->
            val bestScore = expandedCandidates.maxOf { cand ->
                scoreCandidateAgainstApp(cand, app)
            }
            app to bestScore
        }
            .filter { (_, score) -> score >= RESOLVE_THRESHOLD }
            .groupBy { (app, _) -> app.displayLabel.lowercase(Locale.ROOT) }
            .map { (_, group) -> group.maxBy { it.second } }
            .sortedByDescending { it.second }

        if (scored.isEmpty()) return AppResolveResult.NotFound

        val top = scored[0]
        if (scored.size >= 2) {
            val runnerUp = scored[1]
            if (top.second < 0.98 && (top.second - runnerUp.second) <= AMBIGUITY_MARGIN) {
                return AppResolveResult.Ambiguous(
                    listOf(top.first.displayLabel, runnerUp.first.displayLabel)
                )
            }
        }
        return AppResolveResult.Resolved(top.first.displayLabel, top.second)
    }

    /**
     * Returns the up to [limit] most-used installed launcher app labels for the optional
     * EN-only Whisper vocabulary prompt. Never requests extra permissions.
     */
    fun topInstalledAppLabels(limit: Int = 12): List<String> {
        val pm = appContext.packageManager
        val installed = loadInstalledApps(pm)
        if (installed.isEmpty()) return emptyList()

        val usageScores: Map<String, Long> = runCatching {
            val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                ?: return@runCatching emptyMap()
            val end = System.currentTimeMillis()
            val start = end - 14L * 24L * 60L * 60L * 1000L
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
                .orEmpty()
                .groupBy { it.packageName }
                .mapValues { (_, list) -> list.sumOf { it.totalTimeInForeground } }
        }.getOrDefault(emptyMap())

        val preferredSet = PINNED_COMMON_APPS
        return installed
            .distinctBy { it.displayLabel.lowercase(Locale.ROOT) }
            .sortedWith(
                compareByDescending<InstalledAppEntry> { usageScores[it.packageName] ?: 0L }
                    .thenByDescending { if (preferredSet.contains(it.strippedLabel)) 1 else 0 }
                    .thenBy { it.displayLabel.lowercase(Locale.ROOT) }
            )
            .map { it.displayLabel }
            .filter { it.length in 2..22 && it.none { ch -> ch == ',' || ch == '\n' } }
            .take(limit)
    }

    internal fun scoreCandidateAgainstApp(cand: String, app: InstalledAppEntry): Double {
        val candNoSpace = cand.replace(" ", "")
        val labelNoSpace = app.strippedLabel.replace(" ", "")
        val fullLabel = app.normalizedLabel
        val stripped = app.strippedLabel
        val pkgTail = app.packageTail

        if (cand == fullLabel || cand == stripped || cand == pkgTail) return 1.0
        if (candNoSpace.isNotEmpty() && (candNoSpace == labelNoSpace)) return 0.99

        val editScore = maxOf(
            normalizedSimilarity(cand, stripped),
            normalizedSimilarity(cand, fullLabel),
            normalizedSimilarity(cand, pkgTail),
            normalizedSimilarity(candNoSpace, labelNoSpace)
        )

        val tokenMaxScore = app.strippedTokens.maxOfOrNull { tok ->
            when {
                tok == cand -> 0.94
                cand.length >= 4 && tok.startsWith(cand) -> 0.86
                cand.length >= 3 -> normalizedSimilarity(cand, tok) * 0.95
                else -> 0.0
            }
        } ?: 0.0

        val phoneticScore = maxOf(
            phoneticSimilarity(candNoSpace, labelNoSpace),
            app.strippedTokens.maxOfOrNull { phoneticSimilarity(candNoSpace, it) } ?: 0.0
        )

        // Initialism / acronym + suffix match for clipped ASR like "LC" -> "VLC" or "YT" -> "YouTube"
        val acronymBonus = when {
            candNoSpace.length >= 2 && app.initials == candNoSpace -> 0.93
            candNoSpace.length in 2..3 && labelNoSpace.length == candNoSpace.length + 1 &&
                labelNoSpace.endsWith(candNoSpace) -> 0.82
            candNoSpace.length in 2..3 && app.strippedTokens.any {
                it.length == candNoSpace.length + 1 && it.endsWith(candNoSpace)
            } -> 0.81
            candNoSpace.length in 2..3 && isOrderedSubsequence(candNoSpace, labelNoSpace) &&
                labelNoSpace.length <= candNoSpace.length + 2 -> 0.74
            else -> 0.0
        }

        val blended = maxOf(
            editScore,
            tokenMaxScore,
            acronymBonus,
            (editScore * 0.65) + (phoneticScore * 0.35)
        )
        return blended.coerceIn(0.0, 1.0)
    }

    private fun extractOpenAppTarget(normalized: String): String? {
        for (prefix in OPEN_PREFIXES) {
            if (normalized.startsWith("$prefix ")) {
                val rest = normalized.removePrefix("$prefix ").trim()
                    .removeSuffix(" please")
                    .removeSuffix(" cheyyu")
                    .removeSuffix(" chey")
                    .trim()
                if (rest.isNotBlank()) return rest
            }
        }
        for (suffix in OPEN_SUFFIXES) {
            if (normalized.endsWith(" $suffix")) {
                val rest = normalized.removeSuffix(" $suffix").trim()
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
                val norm = normalizeText(label)
                val stripped = stripOptionalWords(norm).ifBlank { norm }
                val tokens = stripped.split(' ').filter { it.isNotBlank() }
                val initials = tokens.mapNotNull { it.firstOrNull() }.joinToString("")
                InstalledAppEntry(
                    packageName = pkg,
                    displayLabel = label,
                    normalizedLabel = norm,
                    strippedLabel = stripped,
                    strippedTokens = tokens,
                    initials = initials,
                    packageTail = tail
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun stripOptionalWords(normalized: String): String {
        val tokens = normalized.split(' ').filter { it.isNotBlank() }
        val filtered = tokens.filterNot { OPTIONAL_FILLER_WORDS.contains(it) }
        return filtered.joinToString(" ").trim()
    }

    private fun normalizeText(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(PUNCTUATION_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
    }

    private fun isOrderedSubsequence(needle: String, haystack: String): Boolean {
        var i = 0
        for (ch in haystack) {
            if (i < needle.length && ch == needle[i]) i++
        }
        return i == needle.length
    }

    private fun phoneticSimilarity(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val sa = simpleSoundex(a)
        val sb = simpleSoundex(b)
        if (sa.isEmpty() || sb.isEmpty()) return 0.0
        return normalizedSimilarity(sa, sb)
    }

    /** Compact ASCII Soundex for light phonetic similarity without external libs. */
    private fun simpleSoundex(word: String): String {
        val clean = word.filter { it in 'a'..'z' }
        if (clean.isEmpty()) return ""
        val first = clean[0]
        val out = StringBuilder().append(first)
        var lastCode = soundexCode(first)
        for (i in 1 until clean.length) {
            val c = soundexCode(clean[i])
            if (c != '0' && c != lastCode) {
                out.append(c)
                if (out.length == 4) break
            }
            lastCode = c
        }
        while (out.length < 4) out.append('0')
        return out.toString()
    }

    private fun soundexCode(ch: Char): Char = when (ch) {
        'b', 'f', 'p', 'v' -> '1'
        'c', 'g', 'j', 'k', 'q', 's', 'x', 'z' -> '2'
        'd', 't' -> '3'
        'l' -> '4'
        'm', 'n' -> '5'
        'r' -> '6'
        else -> '0'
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

    internal data class InstalledAppEntry(
        val packageName: String,
        val displayLabel: String,
        val normalizedLabel: String,
        val strippedLabel: String,
        val strippedTokens: List<String>,
        val initials: String,
        val packageTail: String
    )

    companion object {
        const val RESOLVE_THRESHOLD = 0.72
        const val AMBIGUITY_MARGIN = 0.12

        private val PUNCTUATION_REGEX = Regex("[.,!?;:'\"()\\[\\]{}_\\-/\\\\|]+")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val OPTIONAL_FILLER_WORDS = setOf("the", "app", "player", "application", "please", "a", "an")

        private val PINNED_COMMON_APPS = setOf(
            "chrome", "vlc", "whatsapp", "youtube", "spotify", "telegram",
            "camera", "settings", "gmail", "maps", "termux", "calculator"
        )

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
            "vlc" to listOf("vlc", "vlc for android", "vlc media"),
            "lc" to listOf("vlc", "lc browser"),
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
