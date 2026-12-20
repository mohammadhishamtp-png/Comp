package com.adhdcompanion.focus.jarvis

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

data class ConversationTurn(
    val userText: String,
    val assistantText: String,
    val timestampMillis: Long = System.currentTimeMillis()
)

data class JarvisAgentState(
    val isServiceRunning: Boolean = false,
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isRouting: Boolean = false,
    val isScreenAgentRunning: Boolean = false,
    val screenAgentStep: Int = 0,
    val screenAgentMaxSteps: Int = 15,
    val statusText: String = "Ready.",
    val lastActionWireName: String? = null,
    val lastReply: String? = null,
    val lastSttRaw: String? = null,
    val lastSttLangLabel: String? = null,
    val lastTtsFinal: String? = null,
    val debugLine: String? = null,
    val turnId: Long = 0L,
    val needsAccessibility: Boolean = false
)

/**
 * Lightweight shared state bus, 6-turn rolling conversation memory, and global
 * STOP AGENT kill-switch shared between JarvisForegroundService, ScreenAgentLoop,
 * WebDownloadAgent, and Compose UI.
 */
object JarvisAgentBus {
    private const val MAX_HISTORY_TURNS = 6

    private val _state = MutableStateFlow(JarvisAgentState())
    val state: StateFlow<JarvisAgentState> = _state.asStateFlow()

    private val stopRequested = AtomicBoolean(false)
    private val historyLock = Any()
    private val recentTurns = ArrayDeque<ConversationTurn>(MAX_HISTORY_TURNS)

    @Volatile
    private var activeAgentCanceller: (() -> Unit)? = null

    fun updateState(transform: (JarvisAgentState) -> JarvisAgentState) {
        _state.update(transform)
    }

    fun recordTurn(userText: String, assistantText: String) {
        val u = userText.trim()
        val a = assistantText.trim()
        if (u.isEmpty() && a.isEmpty()) return
        synchronized(historyLock) {
            if (recentTurns.size >= MAX_HISTORY_TURNS) {
                recentTurns.removeFirst()
            }
            recentTurns.addLast(ConversationTurn(userText = u, assistantText = a))
        }
    }

    fun getFormattedHistory(): String {
        synchronized(historyLock) {
            if (recentTurns.isEmpty()) return ""
            return buildString {
                recentTurns.forEachIndexed { idx, turn ->
                    append("Turn ${idx + 1} - User: ${turn.userText}\n")
                    append("Turn ${idx + 1} - Kairos: ${turn.assistantText}\n")
                }
            }.trim()
        }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            recentTurns.clear()
        }
    }

    fun registerActiveAgentCanceller(canceller: (() -> Unit)?) {
        activeAgentCanceller = canceller
    }

    fun requestStop() {
        stopRequested.set(true)
        activeAgentCanceller?.invoke()
        _state.update {
            it.copy(
                isScreenAgentRunning = false,
                screenAgentStep = 0,
                isRouting = false,
                statusText = "Stopped."
            )
        }
    }

    fun clearStop() {
        stopRequested.set(false)
    }

    fun isStopRequested(): Boolean = stopRequested.get()
}
