package com.adhdcompanion.focus.tts

/**
 * Splits utterances into ordered contiguous script segments:
 * - Malayalam Unicode (`U+0D00`–`U+0D7F`) -> `isMalayalam = true`
 * - Everything else (Latin, digits, Manglish in Latin letters) -> `isMalayalam = false`
 *
 * Neutral punctuation and whitespace stay attached to the active segment so no characters
 * are ever dropped or emitted as empty fragments.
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
                    // Whitespace or punctuation stays attached to current segment
                    buf.append(ch)
                }
            }
        }

        val finalIsMl = currentIsMl ?: false
        flushSegment(segments, buf, finalIsMl)
        return segments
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

    private fun isLatinOrDigit(ch: Char): Boolean {
        return ch.isDigit() || (ch in 'A'..'Z') || (ch in 'a'..'z')
    }

    fun containsMalayalam(text: String): Boolean = text.any(::isMalayalamChar)
}
