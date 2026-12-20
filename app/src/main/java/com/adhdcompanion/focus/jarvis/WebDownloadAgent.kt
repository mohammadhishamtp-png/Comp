package com.adhdcompanion.focus.jarvis

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import com.adhdcompanion.focus.data.ai.ActionRouter
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

data class WebDownloadResult(
    val success: Boolean,
    val message: String,
    val resolvedUrl: String? = null,
    val localFilePath: String? = null
)

/**
 * Autonomous web & file download agent for Hisham.
 * - Direct file URLs go straight to DownloadManager (`Downloads/Kairos/`).
 * - Webpages are inspected in a short-lived offscreen WebView (JS enabled, images blocked,
 *   file/content access disabled) to find downloadable links (`a[href]`) matching
 *   `.pdf`, `.zip`, `.apk`, `.mp4`, `.mp3`, or Hisham's query keywords, then Groq selects the best link.
 * - Supports Termux (`curl -L -O` / `yt-dlp`) saving into `~/storage/downloads/Kairos` with
 *   strict POSIX single-quote escaping.
 */
class WebDownloadAgent(
    context: Context,
    private val actionRouter: ActionRouter
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingDownloadReceivers = mutableSetOf<Long>()

    fun isSafeWebUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        return (scheme == "https" || scheme == "http") && !uri.host.isNullOrBlank()
    }

    fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val candidate = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return if (isSafeWebUrl(candidate)) candidate else null
    }

    suspend fun browseAndDownload(
        rawUrl: String,
        query: String,
        useTermux: Boolean,
        onSpeakUpdate: (String) -> Unit
    ): WebDownloadResult {
        val safeUrl = normalizeUrl(rawUrl)
            ?: return WebDownloadResult(false, "I need a valid web link to download from, Hisham.")

        if (useTermux) {
            return dispatchTermuxDownload(safeUrl, query, onSpeakUpdate)
        }

        val lower = safeUrl.lowercase(Locale.ROOT)
        if (DOWNLOAD_EXTENSIONS.any { ext -> lower.substringBefore('?').endsWith(ext) }) {
            return enqueueSystemDownload(safeUrl, query, onSpeakUpdate)
        }

        onSpeakUpdate("Scanning that page for your file, Hisham.")
        val links = extractLinksWithOffscreenWebView(safeUrl)
        if (links.isEmpty()) {
            return WebDownloadResult(
                success = false,
                message = "I couldn't find downloadable links on that page, Hisham."
            )
        }

        val queryLower = query.trim().lowercase(Locale.ROOT)
        val filtered = links.filter { (text, href) ->
            val h = href.lowercase(Locale.ROOT).substringBefore('?')
            val matchesExt = DOWNLOAD_EXTENSIONS.any { h.endsWith(it) }
            val matchesQuery = queryLower.isNotBlank() &&
                (text.lowercase(Locale.ROOT).contains(queryLower) || h.contains(queryLower))
            matchesExt || matchesQuery
        }.ifEmpty { links }

        val candidateLines = filtered.take(40).map { (text, href) ->
            "${text.take(60)} -> $href"
        }

        val pickedIndex = actionRouter.selectBestLinkIndex(
            userGoal = query.ifBlank { "Find the primary downloadable file" },
            numberedLinks = candidateLines
        ) ?: 0

        val chosenUrl = filtered.getOrNull(pickedIndex)?.second
            ?: return WebDownloadResult(false, "No matching file link found, Hisham.")

        if (!isSafeWebUrl(chosenUrl)) {
            return WebDownloadResult(false, "Skipped an unsafe link, Hisham.")
        }

        return enqueueSystemDownload(chosenUrl, query, onSpeakUpdate)
    }

    fun enqueueSystemDownload(
        url: String,
        hintName: String,
        onSpeakUpdate: (String) -> Unit
    ): WebDownloadResult {
        if (!isSafeWebUrl(url)) {
            return WebDownloadResult(false, "Only http and https links are allowed, Hisham.")
        }
        val uri = Uri.parse(url)
        val rawName = uri.lastPathSegment
            ?.substringBefore('?')
            ?.takeIf { it.isNotBlank() && it.contains('.') }
            ?: sanitizeFilename(hintName.ifBlank { "kairos_download_${System.currentTimeMillis()}" })

        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return WebDownloadResult(false, "Download manager unavailable, Hisham.")

        return runCatching {
            val request = DownloadManager.Request(uri).apply {
                setTitle(rawName)
                setDescription("Downloaded by Kairos for Hisham")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "Kairos/$rawName"
                )
                setAllowedOverMetered(true)
                setAllowedOverRoaming(false)
            }
            val downloadId = dm.enqueue(request)
            registerCompletionSpeaker(downloadId, onSpeakUpdate)
            onSpeakUpdate("Downloading that for you, Hisham.")
            WebDownloadResult(
                success = true,
                message = "Downloading $rawName for you, Hisham.",
                resolvedUrl = url
            )
        }.getOrElse { err ->
            WebDownloadResult(false, "Download failed to start, Hisham: ${err.message?.take(40)}")
        }
    }

    private fun registerCompletionSpeaker(downloadId: Long, onSpeakUpdate: (String) -> Unit) {
        synchronized(pendingDownloadReceivers) {
            if (!pendingDownloadReceivers.add(downloadId)) return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
                if (id != downloadId) return
                synchronized(pendingDownloadReceivers) {
                    pendingDownloadReceivers.remove(downloadId)
                }
                runCatching { appContext.unregisterReceiver(this) }
                mainHandler.post {
                    onSpeakUpdate("Download complete, Hisham.")
                }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    fun dispatchTermuxDownload(
        safeUrl: String,
        query: String,
        onSpeakUpdate: (String) -> Unit
    ): WebDownloadResult {
        if (!isSafeWebUrl(safeUrl)) {
            return WebDownloadResult(false, "Invalid download URL for Termux, Hisham.")
        }
        val escapedUrl = posixSingleQuote(safeUrl)
        val isVideoLike = query.contains("video", true) ||
            query.contains("youtube", true) ||
            query.contains("yt-dlp", true) ||
            safeUrl.contains("youtube.com", true) ||
            safeUrl.contains("youtu.be", true)

        val command = if (isVideoLike) {
            "mkdir -p ~/storage/downloads/Kairos && cd ~/storage/downloads/Kairos && yt-dlp $escapedUrl"
        } else {
            "mkdir -p ~/storage/downloads/Kairos && cd ~/storage/downloads/Kairos && curl -L -O $escapedUrl"
        }

        val intent = Intent(TERMUX_ACTION_RUN).apply {
            setClassName(TERMUX_PACKAGE, TERMUX_RUN_SERVICE)
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", false)
        }

        return runCatching {
            appContext.startService(intent)
            onSpeakUpdate("Downloading with Termux for you, Hisham.")
            WebDownloadResult(
                success = true,
                message = "Started Termux download into ~/storage/downloads/Kairos, Hisham.",
                resolvedUrl = safeUrl
            )
        }.getOrElse {
            WebDownloadResult(
                success = false,
                message = "Termux permission or setup needed first, Hisham."
            )
        }
    }

    suspend fun findLocalFile(filenameQuery: String): WebDownloadResult = withContext(Dispatchers.IO) {
        val needle = filenameQuery.trim()
        if (needle.isEmpty()) {
            return@withContext WebDownloadResult(false, "Tell me the file name to look for, Hisham.")
        }

        // First check MediaStore.Downloads (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME
            )
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$needle%")
            runCatching {
                appContext.contentResolver.query(
                    collection,
                    projection,
                    selection,
                    args,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val name = cursor.getString(1)
                        val uri = ContentUris.withAppendedId(collection, id)
                        return@withContext WebDownloadResult(
                            success = true,
                            message = "Found $name in Downloads, Hisham.",
                            resolvedUrl = uri.toString(),
                            localFilePath = name
                        )
                    }
                }
            }
        }

        // Fallback: app-owned Downloads/Kairos directory
        val localDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Kairos"
        )
        val matched = localDir.listFiles()?.firstOrNull {
            it.name.contains(needle, ignoreCase = true)
        }
        return@withContext if (matched != null) {
            WebDownloadResult(
                success = true,
                message = "Found ${matched.name} in Downloads/Kairos, Hisham.",
                localFilePath = matched.absolutePath
            )
        } else {
            WebDownloadResult(false, "I couldn't find $needle in Downloads, Hisham.")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun extractLinksWithOffscreenWebView(url: String): List<Pair<String, String>> {
        return withTimeoutOrNull(14_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val webView = WebView(appContext)
                    val finished = BooleanArray(1)

                    fun cleanup() {
                        runCatching {
                            webView.stopLoading()
                            webView.destroy()
                        }
                    }

                    with(webView.settings) {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        loadsImagesAutomatically = false
                        blockNetworkImage = true
                        allowFileAccess = false
                        allowContentAccess = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            if (finished[0] || !cont.isActive) return
                            val js = """
                                (function() {
                                  var out = [];
                                  var links = document.querySelectorAll('a[href]');
                                  for (var i = 0; i < Math.min(links.length, 80); i++) {
                                    var a = links[i];
                                    var href = a.href || '';
                                    if (!href.startsWith('http://') && !href.startsWith('https://')) continue;
                                    var txt = (a.innerText || a.title || '').trim().replace(/\s+/g, ' ').slice(0, 80);
                                    out.push({ t: txt, u: href });
                                  }
                                  return JSON.stringify(out);
                                })();
                            """.trimIndent()
                            webView.evaluateJavascript(js) { rawJson ->
                                if (finished[0]) return@evaluateJavascript
                                finished[0] = true
                                val parsed = parseJsLinkArray(rawJson)
                                cleanup()
                                if (cont.isActive) cont.resume(parsed)
                            }
                        }
                    }

                    cont.invokeOnCancellation {
                        finished[0] = true
                        mainHandler.post { cleanup() }
                    }

                    webView.loadUrl(url)
                }
            }
        } ?: emptyList()
    }

    private fun parseJsLinkArray(rawEvalResult: String?): List<Pair<String, String>> {
        if (rawEvalResult.isNullOrBlank() || rawEvalResult == "null") return emptyList()
        return runCatching {
            val unwrapped = JsonParser.parseString(rawEvalResult).asString
            val arr = JsonParser.parseString(unwrapped).asJsonArray
            buildList {
                for (elem in arr) {
                    val obj = elem.asJsonObject
                    val href = obj.get("u")?.asString?.trim().orEmpty()
                    val text = obj.get("t")?.asString?.trim().orEmpty()
                    if (isSafeWebUrl(href)) {
                        add(text to href)
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun sanitizeFilename(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "kairos_file" }
    }

    private fun posixSingleQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    companion object {
        private const val TERMUX_PACKAGE = "com.termux"
        private const val TERMUX_RUN_SERVICE = "com.termux.app.RunCommandService"
        private const val TERMUX_ACTION_RUN = "com.termux.RUN_COMMAND"
        private val DOWNLOAD_EXTENSIONS = listOf(".pdf", ".zip", ".apk", ".mp4", ".mp3", ".epub", ".csv", ".doc", ".docx")
    }
}
