package com.adhdcompanion.focus.data.ai

import android.util.Log
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

enum class RateLimitedProvider(val label: String) {
    GROQ("groq"),
    GEMINI("gemini")
}

data class RateLimitDecision(
    val allowed: Boolean,
    val retryAfterSeconds: Long = 0L,
    val shouldAnnounceNotice: Boolean = false,
    val noticeText: String? = null,
    val reason: String? = null
)

/**
 * Shared rate-limit coordinator for Groq and Gemini calls.
 *
 * Phase 1 resilience guarantees:
 * - Honors `Retry-After` fully up to 60 minutes (3600 s); falls back to exponential backoff
 *   (30 -> 60 -> 120 -> 240 -> 300 s) when no `Retry-After` header is present.
 * - Persists cooldown end timestamps in [SecurePrefsManager] so an app restart never hammers APIs.
 * - Exposes [remainingSecondsFlow] (`StateFlow<Map<RateLimitedProvider, Long>>`) for live UI countdowns.
 * - Enforces a minimum 2 s spacing between audio uploads per provider.
 * - Tracks rolling 1-hour call counters for the assistant debug panel.
 * - Emits ONE spoken notice per cooldown window so Kairos never spams or loops.
 */
class RateLimitManager(
    private val prefs: SecurePrefsManager? = null,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val baseBackoffSec: Long = DEFAULT_BASE_BACKOFF_SEC,
    private val maxExpBackoffSec: Long = DEFAULT_MAX_EXP_BACKOFF_SEC,
    private val maxRetryAfterSec: Long = MAX_RETRY_AFTER_SEC,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val states = ConcurrentHashMap<RateLimitedProvider, ProviderState>()

    private val _remainingSecondsFlow = MutableStateFlow(
        RateLimitedProvider.entries.associateWith { 0L }
    )
    val remainingSecondsFlow: StateFlow<Map<RateLimitedProvider, Long>> = _remainingSecondsFlow.asStateFlow()

    private class ProviderState {
        var cooldownUntilMs: Long = 0L
        var consecutive429s: Int = 0
        var lastUploadAtMs: Long = 0L
        var noticeEmittedForCooldownUntilMs: Long = 0L
        val hourlyTimestamps = ArrayDeque<Long>()
    }

    init {
        // Hydrate persisted cooldowns immediately so app restarts honor active Retry-After windows.
        val now = clock()
        RateLimitedProvider.entries.forEach { provider ->
            val st = stateFor(provider)
            if (prefs != null) {
                val persistedUntil = prefs.getRateLimitCooldownUntil(provider.label)
                if (persistedUntil > now) {
                    st.cooldownUntilMs = persistedUntil
                    st.consecutive429s = prefs.getRateLimitConsecutive429(provider.label)
                    val rem = ((persistedUntil - now + 999L) / 1000L).coerceAtLeast(1L)
                    Log.i(TAG, "Restored persisted cooldown for ${provider.label}: ${rem}s remaining")
                } else if (persistedUntil > 0L) {
                    prefs.setRateLimitCooldownUntil(provider.label, 0L)
                    prefs.setRateLimitConsecutive429(provider.label, 0)
                }
            }
        }
        publishRemainingSeconds(now)
    }

    private fun stateFor(provider: RateLimitedProvider): ProviderState =
        states.getOrPut(provider) { ProviderState() }

    /**
     * Checks whether a cloud upload/request is allowed right now.
     * Reserves the minimum-interval slot when [enforceMinInterval] is true.
     */
    fun tryAcquire(
        provider: RateLimitedProvider,
        consumeHourlySlot: Boolean = true,
        enforceMinInterval: Boolean = true
    ): RateLimitDecision {
        val now = clock()
        val decision = synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)

            if (now < st.cooldownUntilMs) {
                val waitSec = ((st.cooldownUntilMs - now + 999L) / 1000L).coerceAtLeast(1L)
                val shouldAnnounce = st.noticeEmittedForCooldownUntilMs != st.cooldownUntilMs
                if (shouldAnnounce) {
                    st.noticeEmittedForCooldownUntilMs = st.cooldownUntilMs
                }
                val notice = if (shouldAnnounce) {
                    "${provider.label.replaceFirstChar { it.uppercaseChar() }} rate limited for ${formatDuration(waitSec)}."
                } else null
                RateLimitDecision(
                    allowed = false,
                    retryAfterSeconds = waitSec,
                    shouldAnnounceNotice = shouldAnnounce,
                    noticeText = notice,
                    reason = "${provider.label} 429 cooldown (${waitSec}s left)"
                )
            } else if (enforceMinInterval && st.lastUploadAtMs > 0L && (now - st.lastUploadAtMs) < minIntervalMs) {
                val waitSec = ((minIntervalMs - (now - st.lastUploadAtMs) + 999L) / 1000L).coerceAtLeast(1L)
                RateLimitDecision(
                    allowed = false,
                    retryAfterSeconds = waitSec,
                    shouldAnnounceNotice = false,
                    noticeText = null,
                    reason = "${provider.label} min-interval (${minIntervalMs}ms)"
                )
            } else {
                if (enforceMinInterval) {
                    st.lastUploadAtMs = now
                }
                if (consumeHourlySlot) {
                    st.hourlyTimestamps.addLast(now)
                }
                RateLimitDecision(allowed = true)
            }
        }
        publishRemainingSeconds(now)
        return decision
    }

    fun isCoolingDown(provider: RateLimitedProvider): Boolean {
        val now = clock()
        return synchronized(lock) {
            now < stateFor(provider).cooldownUntilMs
        }
    }

    fun remainingCooldownSeconds(provider: RateLimitedProvider): Long {
        val now = clock()
        return synchronized(lock) {
            val rem = stateFor(provider).cooldownUntilMs - now
            if (rem <= 0L) 0L else ((rem + 999L) / 1000L).coerceAtLeast(1L)
        }
    }

    /** Refreshes [remainingSecondsFlow] for live countdown tickers. */
    fun refreshCooldowns() {
        val now = clock()
        synchronized(lock) {
            RateLimitedProvider.entries.forEach { provider ->
                val st = stateFor(provider)
                if (st.cooldownUntilMs > 0L && now >= st.cooldownUntilMs) {
                    st.cooldownUntilMs = 0L
                    prefs?.setRateLimitCooldownUntil(provider.label, 0L)
                }
            }
        }
        publishRemainingSeconds(now)
    }

    /**
     * Records a successful response, clearing persisted consecutive-429 backoff.
     */
    fun recordSuccess(provider: RateLimitedProvider) {
        val now = clock()
        synchronized(lock) {
            val st = stateFor(provider)
            st.consecutive429s = 0
            if (st.cooldownUntilMs <= now) {
                st.cooldownUntilMs = 0L
                prefs?.setRateLimitCooldownUntil(provider.label, 0L)
            }
            prefs?.setRateLimitConsecutive429(provider.label, 0)
        }
        publishRemainingSeconds(now)
    }

    /**
     * Records an HTTP 429 response.
     * Honors `Retry-After` seconds fully (capped at 60 min = 3600 s); otherwise applies
     * exponential backoff (30 -> 60 -> 120 -> 240 -> 300 s). Persists cooldown end time.
     */
    fun recordRateLimited(provider: RateLimitedProvider, retryAfterHeader: String?): RateLimitDecision {
        val now = clock()
        val parsedSec = parseRetryAfterSeconds(retryAfterHeader)
        val decision = synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)
            st.consecutive429s += 1
            val expSec = (baseBackoffSec shl (st.consecutive429s - 1).coerceAtMost(4))
                .coerceAtMost(maxExpBackoffSec)
            val waitSec = (parsedSec ?: expSec).coerceIn(1L, maxRetryAfterSec)
            st.cooldownUntilMs = now + waitSec * 1000L
            prefs?.setRateLimitCooldownUntil(provider.label, st.cooldownUntilMs)
            prefs?.setRateLimitConsecutive429(provider.label, st.consecutive429s)

            val shouldAnnounce = st.noticeEmittedForCooldownUntilMs != st.cooldownUntilMs
            if (shouldAnnounce) {
                st.noticeEmittedForCooldownUntilMs = st.cooldownUntilMs
            }
            val notice = if (shouldAnnounce) {
                "${provider.label.replaceFirstChar { it.uppercaseChar() }} rate limited for ${formatDuration(waitSec)}."
            } else null

            Log.w(
                TAG,
                "429 recorded for ${provider.label}: retryAfter=${retryAfterHeader ?: "<none>"} " +
                    "wait=${waitSec}s consecutive=${st.consecutive429s} hourly=${st.hourlyTimestamps.size}"
            )
            RateLimitDecision(
                allowed = false,
                retryAfterSeconds = waitSec,
                shouldAnnounceNotice = shouldAnnounce,
                noticeText = notice,
                reason = "${provider.label} HTTP 429 (waiting ${waitSec}s)"
            )
        }
        publishRemainingSeconds(now)
        return decision
    }

    fun getHourlyCount(provider: RateLimitedProvider): Int {
        val now = clock()
        return synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)
            st.hourlyTimestamps.size
        }
    }

    fun debugSummary(): String {
        val now = clock()
        return synchronized(lock) {
            val groq = stateFor(RateLimitedProvider.GROQ).also { pruneHourly(it, now) }
            val gemini = stateFor(RateLimitedProvider.GEMINI).also { pruneHourly(it, now) }
            val groqCd = if (now < groq.cooldownUntilMs) "${((groq.cooldownUntilMs - now + 999L) / 1000L)}s" else "ok"
            val gemCd = if (now < gemini.cooldownUntilMs) "${((gemini.cooldownUntilMs - now + 999L) / 1000L)}s" else "ok"
            "groq=${groq.hourlyTimestamps.size}/h($groqCd) gemini=${gemini.hourlyTimestamps.size}/h($gemCd)"
        }
    }

    private fun publishRemainingSeconds(now: Long) {
        val snapshot = synchronized(lock) {
            RateLimitedProvider.entries.associateWith { provider ->
                val rem = stateFor(provider).cooldownUntilMs - now
                if (rem <= 0L) 0L else ((rem + 999L) / 1000L).coerceAtLeast(1L)
            }
        }
        _remainingSecondsFlow.value = snapshot
    }

    private fun parseRetryAfterSeconds(header: String?): Long? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // Numeric delta-seconds (integer or decimal like "864.2")
        raw.toDoubleOrNull()?.let { sec ->
            if (sec > 0.0) return kotlin.math.ceil(sec).toLong()
        }
        return null
    }

    private fun formatDuration(totalSec: Long): String {
        return when {
            totalSec >= 120L -> "${(totalSec + 59L) / 60L} minutes"
            else -> "$totalSec seconds"
        }
    }

    private fun pruneHourly(st: ProviderState, now: Long) {
        val cutoff = now - ONE_HOUR_MS
        while (st.hourlyTimestamps.isNotEmpty() && st.hourlyTimestamps.first() < cutoff) {
            st.hourlyTimestamps.removeFirst()
        }
    }

    companion object {
        private const val TAG = "KairosDebug"
        const val DEFAULT_MIN_INTERVAL_MS = 2_000L
        const val DEFAULT_BASE_BACKOFF_SEC = 30L
        const val DEFAULT_MAX_EXP_BACKOFF_SEC = 300L
        const val MAX_RETRY_AFTER_SEC = 3_600L // Honor Retry-After up to 60 minutes
        private const val ONE_HOUR_MS = 60L * 60L * 1000L
    }
}
