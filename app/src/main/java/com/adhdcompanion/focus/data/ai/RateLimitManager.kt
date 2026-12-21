package com.adhdcompanion.focus.data.ai

import android.util.Log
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
 * Guarantees:
 * - Parses `Retry-After` headers (defaults to 30 s) with exponential backoff up to 120 s.
 * - Enforces a minimum 2 s spacing between uploads per provider.
 * - Tracks rolling 1-hour call counters for the assistant debug panel.
 * - Emits ONE spoken notice (`"Voice service rate limited, waiting N seconds"`) per cooldown
 *   window so Kairos never spams or enters a 429 retry loop.
 */
class RateLimitManager(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val baseBackoffSec: Long = DEFAULT_BASE_BACKOFF_SEC,
    private val maxBackoffSec: Long = MAX_BACKOFF_SEC,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val states = ConcurrentHashMap<RateLimitedProvider, ProviderState>()

    private class ProviderState {
        var cooldownUntilMs: Long = 0L
        var consecutive429s: Int = 0
        var lastUploadAtMs: Long = 0L
        var noticeEmittedForCooldownUntilMs: Long = 0L
        val hourlyTimestamps = ArrayDeque<Long>()
    }

    private fun stateFor(provider: RateLimitedProvider): ProviderState =
        states.getOrPut(provider) { ProviderState() }

    /**
     * Checks whether a cloud upload/request is allowed right now.
     * Reserves the minimum-interval slot when allowed.
     */
    fun tryAcquire(
        provider: RateLimitedProvider,
        consumeHourlySlot: Boolean = true,
        enforceMinInterval: Boolean = true
    ): RateLimitDecision {
        val now = clock()
        synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)

            if (now < st.cooldownUntilMs) {
                val waitSec = ((st.cooldownUntilMs - now + 999L) / 1000L).coerceAtLeast(1L)
                val shouldAnnounce = st.noticeEmittedForCooldownUntilMs != st.cooldownUntilMs
                if (shouldAnnounce) {
                    st.noticeEmittedForCooldownUntilMs = st.cooldownUntilMs
                }
                val notice = if (shouldAnnounce) {
                    "Voice service rate limited, waiting $waitSec seconds."
                } else null
                return RateLimitDecision(
                    allowed = false,
                    retryAfterSeconds = waitSec,
                    shouldAnnounceNotice = shouldAnnounce,
                    noticeText = notice,
                    reason = "${provider.label} 429 cooldown (${waitSec}s left)"
                )
            }

            if (enforceMinInterval) {
                val sinceLast = now - st.lastUploadAtMs
                if (st.lastUploadAtMs > 0L && sinceLast < minIntervalMs) {
                    val waitSec = ((minIntervalMs - sinceLast + 999L) / 1000L).coerceAtLeast(1L)
                    return RateLimitDecision(
                        allowed = false,
                        retryAfterSeconds = waitSec,
                        shouldAnnounceNotice = false,
                        noticeText = null,
                        reason = "${provider.label} min-interval (${minIntervalMs}ms)"
                    )
                }
                st.lastUploadAtMs = now
            }

            if (consumeHourlySlot) {
                st.hourlyTimestamps.addLast(now)
            }
            return RateLimitDecision(allowed = true)
        }
    }

    fun isCoolingDown(provider: RateLimitedProvider): Boolean {
        val now = clock()
        synchronized(lock) {
            return now < stateFor(provider).cooldownUntilMs
        }
    }

    fun remainingCooldownSeconds(provider: RateLimitedProvider): Long {
        val now = clock()
        synchronized(lock) {
            val rem = stateFor(provider).cooldownUntilMs - now
            return if (rem <= 0L) 0L else ((rem + 999L) / 1000L).coerceAtLeast(1L)
        }
    }

    /**
     * Records a successful response, resetting the exponential 429 backoff counter.
     */
    fun recordSuccess(provider: RateLimitedProvider) {
        synchronized(lock) {
            val st = stateFor(provider)
            st.consecutive429s = 0
        }
    }

    /**
     * Records an HTTP 429 response.
     * Parses `Retry-After` seconds if present; otherwise applies exponential backoff (30 -> 60 -> 120 s).
     * Returns whether this cooldown should be spoken once to the user and the wait duration in seconds.
     */
    fun recordRateLimited(provider: RateLimitedProvider, retryAfterHeader: String?): RateLimitDecision {
        val now = clock()
        val parsedSec = retryAfterHeader?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)
            st.consecutive429s += 1
            val expSec = (baseBackoffSec shl (st.consecutive429s - 1).coerceAtMost(4)).coerceAtMost(maxBackoffSec)
            val waitSec = (parsedSec ?: expSec).coerceIn(1L, maxBackoffSec)
            st.cooldownUntilMs = now + waitSec * 1000L
            val shouldAnnounce = st.noticeEmittedForCooldownUntilMs != st.cooldownUntilMs
            if (shouldAnnounce) {
                st.noticeEmittedForCooldownUntilMs = st.cooldownUntilMs
            }
            val notice = if (shouldAnnounce) {
                "Voice service rate limited, waiting $waitSec seconds."
            } else null
            Log.w(
                TAG,
                "429 recorded for ${provider.label}: retryAfter=${retryAfterHeader ?: "<none>"} " +
                    "backoff=${waitSec}s consecutive=${st.consecutive429s} hourly=${st.hourlyTimestamps.size}"
            )
            return RateLimitDecision(
                allowed = false,
                retryAfterSeconds = waitSec,
                shouldAnnounceNotice = shouldAnnounce,
                noticeText = notice,
                reason = "${provider.label} HTTP 429 (waiting ${waitSec}s)"
            )
        }
    }

    fun getHourlyCount(provider: RateLimitedProvider): Int {
        val now = clock()
        synchronized(lock) {
            val st = stateFor(provider)
            pruneHourly(st, now)
            return st.hourlyTimestamps.size
        }
    }

    fun debugSummary(): String {
        val now = clock()
        synchronized(lock) {
            val groq = stateFor(RateLimitedProvider.GROQ).also { pruneHourly(it, now) }
            val gemini = stateFor(RateLimitedProvider.GEMINI).also { pruneHourly(it, now) }
            val groqCd = if (now < groq.cooldownUntilMs) "${((groq.cooldownUntilMs - now + 999L) / 1000L)}s" else "ok"
            val gemCd = if (now < gemini.cooldownUntilMs) "${((gemini.cooldownUntilMs - now + 999L) / 1000L)}s" else "ok"
            return "groq=${groq.hourlyTimestamps.size}/h($groqCd) gemini=${gemini.hourlyTimestamps.size}/h($gemCd)"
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
        const val MAX_BACKOFF_SEC = 120L
        private const val ONE_HOUR_MS = 60L * 60L * 1000L
    }
}
