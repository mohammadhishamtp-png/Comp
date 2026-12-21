package com.adhdcompanion.focus.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class DebugLogExportResult(
    val text: String,
    val lineCount: Int,
    val savedFile: File,
    val errorMessage: String? = null
)

/**
 * Collects recent Kairos-relevant logcat lines on [Dispatchers.IO] without requiring
 * any extra Android permissions, redacts secrets/tokens, caps output at 60 KB keeping
 * the newest lines, and writes the same payload to `filesDir/debug/last_logs.txt`.
 */
object DebugLogExporter {

    private const val MAX_BYTES = 60 * 1024

    private val ALLOWED_TAGS = listOf(
        "KairosTTS",
        "sherpa-onnx",
        "GroqWhisperSTT",
        "JarvisService",
        "KairosDebug",
        "AndroidRuntime"
    )

    // Matches `logcat -v time` format: `12-20 18:45:12.345 I/TagName(12345): message`
    private val LOGCAT_TIME_TAG_REGEX = Regex("^[0-9]{2}-[0-9]{2}\\s+[0-9:.]+\\s+[VDIWEFA]/([^(]+?)\\s*\\(\\s*\\d+\\)\\s*:")
    private val GENERIC_TAG_REGEX = Regex("[VDIWEFA]/([^(:]+)")

    // Redaction patterns applied before returning or saving
    private val GROQ_KEY_REGEX = Regex("""gsk_[A-Za-z0-9_\-]+""")
    private val GOOGLE_KEY_REGEX = Regex("""AIza[A-Za-z0-9_\-]{8,}""")
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]+""")
    private val JSON_SECRET_FIELD_REGEX = Regex(
        """(?i)("(?:key|api_key|apiKey|authorization)"\s*:\s*")([^"]*)(")"""
    )
    private val HEADER_SECRET_FIELD_REGEX = Regex(
        """(?i)\b(authorization|key)\s*([:=])\s*([^\s,&"';\)]+)"""
    )

    suspend fun collectFilteredLogs(context: Context): DebugLogExportResult = withContext(Dispatchers.IO) {
        val outFile = File(File(context.applicationContext.filesDir, "debug"), "last_logs.txt")
        outFile.parentFile?.mkdirs()

        val rawLines = try {
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "800"))
            val collected = process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLines()
            }
            runCatching { process.errorStream.close() }
            runCatching { process.waitFor() }
            collected
        } catch (t: Throwable) {
            return@withContext DebugLogExportResult(
                text = "",
                lineCount = 0,
                savedFile = outFile,
                errorMessage = t.message ?: t.javaClass.simpleName
            )
        }

        val filteredAndRedacted = rawLines
            .filter { line -> matchesAllowedTag(line) }
            .map { line -> redactSensitive(line) }

        val cappedLines = capNewestAtBytes(filteredAndRedacted, MAX_BYTES)
        val finalText = cappedLines.joinToString("\n")

        runCatching {
            outFile.writeText(finalText, Charsets.UTF_8)
        }

        DebugLogExportResult(
            text = finalText,
            lineCount = cappedLines.size,
            savedFile = outFile
        )
    }

    internal fun matchesAllowedTag(line: String): Boolean {
        val tag = LOGCAT_TIME_TAG_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
            ?: GENERIC_TAG_REGEX.find(line)?.groupValues?.getOrNull(1)?.trim()
            ?: return false
        return ALLOWED_TAGS.any { allowed -> tag.contains(allowed, ignoreCase = true) }
    }

    internal fun redactSensitive(line: String): String {
        return line
            .replace(GROQ_KEY_REGEX, "gsk_[REDACTED]")
            .replace(GOOGLE_KEY_REGEX, "AIza[REDACTED]")
            .replace(BEARER_REGEX, "Bearer [REDACTED]")
            .replace(JSON_SECRET_FIELD_REGEX) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
            .replace(HEADER_SECRET_FIELD_REGEX) { m -> "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]" }
    }

    private fun capNewestAtBytes(lines: List<String>, maxBytes: Int): List<String> {
        if (lines.isEmpty()) return emptyList()
        val kept = ArrayDeque<String>()
        var usedBytes = 0
        for (i in lines.lastIndex downTo 0) {
            val line = lines[i]
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + if (kept.isEmpty()) 0 else 1
            if (usedBytes + lineBytes > maxBytes) {
                if (kept.isEmpty()) {
                    kept.addFirst(line.take(maxBytes))
                }
                break
            }
            kept.addFirst(line)
            usedBytes += lineBytes
        }
        return kept.toList()
    }
}
