package com.adhdcompanion.focus.tts

import java.util.Locale

/**
 * Splits utterances into ordered contiguous script segments and streaming sentence chunks:
 * - Malayalam Unicode (`U+0D00`–`U+0D7F`) -> `isMalayalam = true`
 * - Everything else (Latin, digits, Manglish in Latin letters) -> `isMalayalam = false`
 *
 * Also provides script-safety checks so non-Latin / non-Malayalam text (e.g. accidental Italian
 * diacritics only? No—foreign scripts like Cyrillic, Arabic, Devanagari, CJK, Greek, Hebrew,
 * Thai, etc.) is never sent to the English `sonnx` voice.
 */
object BilingualTextSplitter {

    data class ScriptSegment(
        val text: String,
        val isMalayalam: Boolean
    )

    fun split(raw: String): List<ScriptSegment> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()

        val segments = mutableListOf<ScriptSegment>()
        val buf = StringBuilder()
        var currentIsMl: Boolean? = null

        for (ch in text) {
            val chIsMl = isMalayalamChar(ch)
            val chIsLatinOrDigit = isLatinOrDigit(ch)

            when {
                chIsMl -> {
                    if (currentIsMl == false) {
                        flushSegment(segments, buf, false)
                    }
                    currentIsMl = true
                    buf.append(ch)
                }
                chIsLatinOrDigit -> {
                    if (currentIsMl == true) {
                        flushSegment(segments, buf, true)
                    }
                    currentIsMl = false
                    buf.append(ch)
                }
                else -> {
                    buf.append(ch)
                }
            }
        }

        val finalIsMl = currentIsMl ?: false
        flushSegment(segments, buf, finalIsMl)
        return segments
    }

    /**
     * Splits text into script segments and further breaks each segment into sentence-friendly
     * chunks of at most [maxWords] words so `sonnx` can pipeline chunk N+1 while chunk N plays.
     */
    fun splitSentenceChunks(raw: String, maxWords: Int = 12): List<ScriptSegment> {
        val limit = maxWords.coerceAtLeast(3)
        val scriptSegments = split(raw)
        if (scriptSegments.isEmpty()) return emptyList()

        val out = mutableListOf<ScriptSegment>()
        for (seg in scriptSegments) {
            val sentences = seg.text
                .split(Regex("(?<=[.!?।\\n])\\s+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (sentences.isEmpty()) continue

            for (sentence in sentences) {
                val words = sentence.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (words.size <= limit) {
                    out.add(ScriptSegment(text = sentence, isMalayalam = seg.isMalayalam))
                } else {
                    // Prefer splitting at commas/semicolons/colons when possible, then by maxWords
                    val clauses = sentence.split(Regex("(?<=[,;:])\\s+"))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val chunkBuf = mutableListOf<String>()
                    for (clause in clauses) {
                        val clauseWords = clause.split(Regex("\\s+")).filter { it.isNotEmpty() }
                        if (clauseWords.size > limit) {
                            if (chunkBuf.isNotEmpty()) {
                                out.add(ScriptSegment(chunkBuf.joinToString(" "), seg.isMalayalam))
                                chunkBuf.clear()
                            }
                            clauseWords.chunked(limit).forEach { part ->
                                out.add(ScriptSegment(part.joinToString(" "), seg.isMalayalam))
                            }
                        } else if (chunkBuf.size + clauseWords.size > limit && chunkBuf.isNotEmpty()) {
                            out.add(ScriptSegment(chunkBuf.joinToString(" "), seg.isMalayalam))
                            chunkBuf.clear()
                            chunkBuf.addAll(clauseWords)
                        } else {
                            chunkBuf.addAll(clauseWords)
                        }
                    }
                    if (chunkBuf.isNotEmpty()) {
                        out.add(ScriptSegment(chunkBuf.joinToString(" "), seg.isMalayalam))
                    }
                }
            }
        }
        return out
    }

    private fun flushSegment(
        out: MutableList<ScriptSegment>,
        buf: StringBuilder,
        isMl: Boolean
    ) {
        val chunk = buf.toString().trim()
        buf.clear()
        if (chunk.isNotEmpty()) {
            val last = out.lastOrNull()
            if (last != null && last.isMalayalam == isMl) {
                out[out.lastIndex] = last.copy(text = "${last.text} $chunk")
            } else {
                out.add(ScriptSegment(text = chunk, isMalayalam = isMl))
            }
        }
    }

    fun isMalayalamChar(ch: Char): Boolean = ch in '\u0D00'..'\u0D7F'

    private fun isBasicOrExtendedLatinLetter(ch: Char): Boolean {
        return (ch in 'A'..'Z') || (ch in 'a'..'z') ||
            (ch in '\u00C0'..'\u024F') || (ch in '\u1E00'..'\u1EFF')
    }

    private fun isLatinOrDigit(ch: Char): Boolean {
        return ch.isDigit() || isBasicOrExtendedLatinLetter(ch)
    }

    fun containsMalayalam(text: String): Boolean = text.any(::isMalayalamChar)

    /**
     * Returns true ONLY if all letters in [text] belong to Latin or Malayalam scripts.
     * Used for TTS safety so non-Latin/non-Malayalam text never goes to the English `sonnx` voice.
     */
    fun isLatinOrMalayalamScriptOnly(text: String): Boolean {
        for (ch in text) {
            if (ch.isLetter() && !isMalayalamChar(ch) && !isBasicOrExtendedLatinLetter(ch)) {
                return false
            }
        }
        return true
    }

    /**
     * Best-effort locale hint for Android TTS when a non-Latin/non-Malayalam script slips in.
     */
    fun detectFallbackLocaleForScript(text: String): Locale? {
        for (ch in text) {
            if (!ch.isLetter()) continue
            val block = Character.UnicodeBlock.of(ch)
            return when (block) {
                Character.UnicodeBlock.MALAYALAM -> Locale("ml", "IN")
                Character.UnicodeBlock.DEVANAGARI -> Locale("hi", "IN")
                Character.UnicodeBlock.TAMIL -> Locale("ta", "IN")
                Character.UnicodeBlock.TELUGU -> Locale("te", "IN")
                Character.UnicodeBlock.KANNADA -> Locale("kn", "IN")
                Character.UnicodeBlock.ARABIC -> Locale("ar")
                Character.UnicodeBlock.CYRILLIC -> Locale("ru")
                Character.UnicodeBlock.GREEK -> Locale("el")
                Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS -> Locale.SIMPLIFIED_CHINESE
                Character.UnicodeBlock.HIRAGANA, Character.UnicodeBlock.KATAKANA -> Locale.JAPANESE
                Character.UnicodeBlock.HANGUL_SYLLABLES -> Locale.KOREAN
                else -> continue
            }
        }
        return null
    }
}
