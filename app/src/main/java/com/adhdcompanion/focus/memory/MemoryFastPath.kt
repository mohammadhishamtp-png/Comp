package com.adhdcompanion.focus.memory

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Deterministic EN / Malayalam / Manglish memory fast-path commands evaluated BEFORE any LLM.
 *
 * Handles:
 * - `"remember that <fact>"` / `"remember <fact>"` / Malayalam / Manglish
 * - `"forget <fact>"` / Malayalam / Manglish
 * - `"what do you remember"` / Malayalam / Manglish
 * - `"forget everything"` (requires explicit spoken confirmation!)
 * - `"new chat"` (clears [ConversationBuffer])
 *
 * Never logs stored facts or places them in the debug readout.
 */
class MemoryFastPath(
    private val repository: MemoryRepository,
    private val conversationBuffer: ConversationBuffer,
    private val isMemoryEnabled: () -> Boolean
) {
    sealed interface MemoryFastPathResult {
        data object NotMatched : MemoryFastPathResult
        data class Handled(val spokenReply: String, val tag: String) : MemoryFastPathResult
    }

    private val awaitingClearAllConfirm = AtomicBoolean(false)

    suspend fun tryHandle(rawUtterance: String): MemoryFastPathResult {
        val trimmed = rawUtterance.trim()
        val normalized = trimmed.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?;:'\"()\\[\\]{}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (normalized.isEmpty()) return MemoryFastPathResult.NotMatched

        // 0. Pending confirmation for "forget everything"
        if (awaitingClearAllConfirm.get()) {
            return when {
                YES_WORDS.any { normalized == it || normalized.startsWith("$it ") } -> {
                    awaitingClearAllConfirm.set(false)
                    repository.clearAll()
                    conversationBuffer.clear()
                    MemoryFastPathResult.Handled("Cleared all saved memories.", "memory:clear_all")
                }
                NO_WORDS.any { normalized == it || normalized.startsWith("$it ") } -> {
                    awaitingClearAllConfirm.set(false)
                    MemoryFastPathResult.Handled("Okay, keeping your memories.", "memory:clear_cancel")
                }
                else -> {
                    awaitingClearAllConfirm.set(false)
                    MemoryFastPathResult.NotMatched
                }
            }
        }

        // 1. "new chat"
        if (NEW_CHAT_ALIASES.any { normalized == it }) {
            conversationBuffer.clear()
            return MemoryFastPathResult.Handled("Started a new chat.", "memory:new_chat")
        }

        // 2. "forget everything" (requires spoken confirmation)
        if (FORGET_ALL_ALIASES.any { normalized == it || normalized.contains(it) }) {
            awaitingClearAllConfirm.set(true)
            return MemoryFastPathResult.Handled(
                "Are you sure you want to forget everything? Say yes to confirm.",
                "memory:clear_confirm_prompt"
            )
        }

        // 3. "what do you remember"
        if (LIST_ALIASES.any { normalized == it || normalized.contains(it) }) {
            if (!isMemoryEnabled()) {
                return MemoryFastPathResult.Handled("Memory is currently turned off in Settings.", "memory:disabled")
            }
            val items = repository.getAllDecrypted()
            if (items.isEmpty()) {
                return MemoryFastPathResult.Handled("I don't have any saved facts yet.", "memory:list_empty")
            }
            val preview = items.take(5).joinToString("; ") { "${it.key}: ${it.value}" }
            val extra = if (items.size > 5) " and ${items.size - 5} more." else "."
            return MemoryFastPathResult.Handled("I remember $preview$extra", "memory:list")
        }

        // 4. "remember that <fact>"
        val rememberFact = extractAfterPrefixOrBeforeSuffix(trimmed, normalized, REMEMBER_PREFIXES, REMEMBER_SUFFIXES)
        if (!rememberFact.isNullOrBlank()) {
            if (!isMemoryEnabled()) {
                return MemoryFastPathResult.Handled("Memory is turned off in Settings.", "memory:disabled")
            }
            return when (val saved = repository.remember(key = "", value = rememberFact)) {
                is MemorySaveResult.Saved -> MemoryFastPathResult.Handled("Okay, I'll remember that.", "memory:saved")
                is MemorySaveResult.Rejected -> MemoryFastPathResult.Handled(saved.message, "memory:rejected")
            }
        }

        // 5. "forget <fact>"
        val forgetQuery = extractAfterPrefixOrBeforeSuffix(trimmed, normalized, FORGET_PREFIXES, FORGET_SUFFIXES)
        if (!forgetQuery.isNullOrBlank()) {
            val removed = repository.forgetByQuery(forgetQuery)
            return if (removed.isEmpty()) {
                MemoryFastPathResult.Handled("I didn't find a matching memory to forget.", "memory:forget_none")
            } else {
                val noun = if (removed.size == 1) "1 memory" else "${removed.size} memories"
                MemoryFastPathResult.Handled("Forgot $noun.", "memory:forgot")
            }
        }

        return MemoryFastPathResult.NotMatched
    }

    private fun extractAfterPrefixOrBeforeSuffix(
        original: String,
        normalized: String,
        prefixes: List<String>,
        suffixes: List<String>
    ): String? {
        for (p in prefixes) {
            if (normalized.startsWith("$p ")) {
                val rawRest = original.trim().drop(p.length).trim()
                    .trimStart(',', ':', '-', ' ')
                if (rawRest.isNotBlank()) return rawRest
            }
        }
        for (s in suffixes) {
            if (normalized.endsWith(" $s")) {
                val cut = original.trim().length - s.length
                if (cut > 0) {
                    val rawRest = original.trim().substring(0, cut).trim()
                        .trimEnd(',', ':', '-', ' ')
                    if (rawRest.isNotBlank()) return rawRest
                }
            }
        }
        return null
    }

    companion object {
        private val YES_WORDS = listOf("yes", "confirm", "yeah", "sure", "അതെ", "ആം", "athe", "confirm cheyyu")
        private val NO_WORDS = listOf("no", "cancel", "stop", "keep", "വേണ്ട", "അല്ല", "venda", "alla")

        private val NEW_CHAT_ALIASES = listOf(
            "new chat", "start new chat", "reset chat", "clear chat",
            "പുതിയ ചാറ്റ്", "puthiya chat"
        )

        private val FORGET_ALL_ALIASES = listOf(
            "forget everything", "clear all memory", "clear all memories", "delete all memories",
            "എല്ലാം മറക്കൂ", "എല്ലാം മറക്കുക", "ellam marakku", "ellam marakkuka"
        )

        private val LIST_ALIASES = listOf(
            "what do you remember", "list memories", "show memories", "what did i tell you to remember",
            "എന്തൊക്കെ ഓർമ്മയുണ്ട്", "എന്താണ് ഓർമ്മയുള്ളത്", "entokke ormayundu", "enthokke ormayundu"
        )

        private val REMEMBER_PREFIXES = listOf(
            "remember that", "please remember that", "remember this", "remember",
            "keep in mind that", "don't forget that", "dont forget that",
            "ormichu vekkuka", "orthu vekku", "ഓർത്തു വെക്കൂ", "ഓർമ്മിക്ക്"
        )

        private val REMEMBER_SUFFIXES = listOf(
            "orthu vekku", "ormichu vekkuka", "ഓർത്തു വെക്കൂ", "ഓർമ്മിക്ക്", "എന്ന് ഓർമ്മിക്ക്"
        )

        private val FORGET_PREFIXES = listOf(
            "forget that", "forget about", "forget",
            "maranneku", "മറന്നേക്കൂ", "മറക്കൂ"
        )

        private val FORGET_SUFFIXES = listOf(
            "maranneku", "marakku", "മറന്നേക്കൂ", "മറക്കൂ"
        )
    }
}
