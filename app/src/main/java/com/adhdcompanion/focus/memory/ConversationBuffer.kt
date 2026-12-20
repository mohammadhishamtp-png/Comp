package com.adhdcompanion.focus.memory

/**
 * In-memory ring buffer storing the last 8 conversation turns, tagged by `turnId`.
 * Automatically clears after 5 minutes of inactivity or on explicit `"new chat"`.
 *
 * Memory contents are never logged.
 */
class ConversationBuffer(
    private val maxTurns: Int = MAX_TURNS,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS
) {
    data class Turn(
        val turnId: Long,
        val userText: String,
        val assistantText: String,
        val timestampMillis: Long
    )

    private val lock = Any()
    private val turns = ArrayDeque<Turn>(maxTurns)
    private var lastActivityMillis: Long = 0L

    fun recordTurn(
        turnId: Long,
        userText: String,
        assistantText: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val u = userText.trim()
        val a = assistantText.trim()
        if (u.isEmpty() && a.isEmpty()) return
        synchronized(lock) {
            pruneIfIdleLocked(nowMillis)
            if (turns.size >= maxTurns) {
                turns.removeFirst()
            }
            turns.addLast(Turn(turnId = turnId, userText = u, assistantText = a, timestampMillis = nowMillis))
            lastActivityMillis = nowMillis
        }
    }

    fun snapshot(nowMillis: Long = System.currentTimeMillis()): List<Turn> {
        synchronized(lock) {
            pruneIfIdleLocked(nowMillis)
            return turns.toList()
        }
    }

    /**
     * Formats recent turns for cloud LLM prompts (Groq) or trimmed for local LiteRT-LM context.
     */
    fun formatForPrompt(
        maxChars: Int = DEFAULT_MAX_CHARS,
        nowMillis: Long = System.currentTimeMillis()
    ): String {
        val items = snapshot(nowMillis)
        if (items.isEmpty()) return ""

        val selected = ArrayDeque<String>()
        var usedChars = 0
        for (i in items.indices.reversed()) {
            val turn = items[i]
            val line = "Turn #${turn.turnId}\nUser: ${turn.userText}\nKairos: ${turn.assistantText}"
            if (selected.isNotEmpty() && usedChars + line.length + 2 > maxChars) {
                break
            }
            val clipped = if (line.length > maxChars) line.takeLast(maxChars) else line
            selected.addFirst(clipped)
            usedChars += clipped.length + 2
        }
        return selected.joinToString("\n\n").trim()
    }

    fun clear() {
        synchronized(lock) {
            turns.clear()
            lastActivityMillis = 0L
        }
    }

    private fun pruneIfIdleLocked(nowMillis: Long) {
        if (lastActivityMillis > 0L && nowMillis - lastActivityMillis > idleTimeoutMs) {
            turns.clear()
            lastActivityMillis = 0L
        }
    }

    companion object {
        const val MAX_TURNS = 8
        const val IDLE_TIMEOUT_MS = 5L * 60L * 1000L
        const val DEFAULT_MAX_CHARS = 2400
        const val OFFLINE_MAX_CHARS = 700
    }
}
