package com.adhdcompanion.focus.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

/**
 * AccessibilityService for Kairos autonomous screen control and voice device actions.
 * Kept lightweight for 4GB RAM tablets (no continuous background scanning).
 *
 * Security invariants:
 * - Refuses to click, tap, scroll, or type when a UPI PIN / sensitive payment screen is detected.
 * - Immediately recycles bitmaps and closes HardwareBuffers after screenshot capture.
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally lightweight: ScreenAgentLoop pulls UI tree & screenshots on demand.
    }

    override fun onInterrupt() {
        // Nothing queued.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * Checks whether the active window looks like a UPI PIN / banking password screen.
     * Any automated gesture or click is blocked while this returns true.
     */
    fun isSensitivePaymentScreenActive(): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val pkg = root.packageName?.toString()?.lowercase(Locale.ROOT).orEmpty()
            val textBuilder = StringBuilder()
            collectNodeText(root, textBuilder, maxNodes = 60)
            val allText = textBuilder.toString().lowercase(Locale.ROOT)
            val isPaymentApp = PAYMENT_PACKAGE_HINTS.any { pkg.contains(it) }
            val hasPinCue = PIN_SCREEN_KEYWORDS.any { allText.contains(it) }
            hasPinCue && (isPaymentApp || allText.contains("upi") || allText.contains("pin"))
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Captures the current screen as a base64 JPEG capped at 720px on the longest side
     * to keep memory & bandwidth minimal on Redmi Pad SE 4G (API 30+ required).
     */
    suspend fun captureScreenshotBase64(maxDimensionPx: Int = 720, quality: Int = 72): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (isSensitivePaymentScreenActive()) return null

        val result = suspendCancellableCoroutine<ScreenshotResult?> { cont ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        if (cont.isActive) cont.resume(screenshot)
                        else screenshot.hardwareBuffer.close()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            )
        } ?: return null

        return withContext(Dispatchers.Default) {
            val hwBuffer = result.hardwareBuffer
            var rawBitmap: Bitmap? = null
            var swBitmap: Bitmap? = null
            var scaledBitmap: Bitmap? = null
            try {
                rawBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, result.colorSpace)
                if (rawBitmap == null) return@withContext null
                swBitmap = rawBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null
                val longest = max(swBitmap.width, swBitmap.height)
                val targetBitmap = if (longest > maxDimensionPx) {
                    val scale = maxDimensionPx.toFloat() / longest.toFloat()
                    val tw = max(1, (swBitmap.width * scale).toInt())
                    val th = max(1, (swBitmap.height * scale).toInt())
                    scaledBitmap = Bitmap.createScaledBitmap(swBitmap, tw, th, true)
                    scaledBitmap
                } else {
                    swBitmap
                }
                val out = ByteArrayOutputStream()
                targetBitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (_: Throwable) {
                null
            } finally {
                scaledBitmap?.takeIf { it !== swBitmap }?.recycle()
                swBitmap?.recycle()
                rawBitmap?.recycle()
                hwBuffer.close()
            }
        }
    }

    /**
     * Alias for [captureScreenshotBase64]. Returns `null` on API < 30, payment PIN screens,
     * or DRM/FLAG_SECURE windows — callers should fall back to [extractUiTreeText].
     */
    suspend fun captureScreenBase64(maxDimensionPx: Int = 720, quality: Int = 72): String? {
        return captureScreenshotBase64(maxDimensionPx, quality)
    }

    /**
     * Alias for [extractUiTreeSummary], used as the primary UI-tree fallback when
     * `takeScreenshot` returns `null` (e.g., DRM or FLAG_SECURE apps).
     */
    fun extractUiTreeText(maxItems: Int = 45): String = extractUiTreeSummary(maxItems)

    /**
     * Produces a compact summary of clickable/editable nodes for ScreenAgentLoop.
     */
    fun extractUiTreeSummary(maxItems: Int = 45): String {
        val root = rootInActiveWindow ?: return "(no active window)"
        val pkg = root.packageName?.toString().orEmpty()
        val items = mutableListOf<String>()
        val bounds = Rect()
        return try {
            fun walk(node: AccessibilityNodeInfo?) {
                if (node == null || items.size >= maxItems) return
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = when {
                    text.isNotEmpty() -> text
                    desc.isNotEmpty() -> desc
                    else -> ""
                }
                if (label.isNotEmpty() || node.isEditable) {
                    node.getBoundsInScreen(bounds)
                    val cx = bounds.centerX()
                    val cy = bounds.centerY()
                    val tag = buildString {
                        if (node.isClickable) append("btn ")
                        if (node.isEditable) append("input ")
                        append(label.take(40))
                        append(" @($cx,$cy)")
                    }
                    items.add(tag.trim())
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child)
                    @Suppress("DEPRECATION")
                    child.recycle()
                    if (items.size >= maxItems) break
                }
            }
            walk(root)
            "app=$pkg\n" + items.joinToString("\n")
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Clicks a visible node matching [targetText] or its closest clickable parent.
     */
    fun clickNodeByText(targetText: String): Boolean {
        val query = targetText.trim()
        if (query.isEmpty() || isSensitivePaymentScreenActive()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val matches = root.findAccessibilityNodeInfosByText(query).orEmpty()
            for (node in matches) {
                if (clickNodeOrParent(node)) return true
            }
            false
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Returns true when a message composer / editable input field is visible in the active window.
     */
    fun hasComposerVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        return try {
            val composer = findComposerNode(root)
            if (composer != null) {
                @Suppress("DEPRECATION")
                if (composer !== root) composer.recycle()
                true
            } else {
                false
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Injects English or Malayalam Unicode [text] into the active messaging composer.
     * Tries `ACTION_SET_TEXT` first; if rejected or empty, falls back to `ClipboardManager`
     * + `ACTION_PASTE` so Unicode scripts work reliably across WhatsApp and Messages.
     */
    fun injectTextIntoComposer(text: String): Boolean {
        if (text.isBlank() || isSensitivePaymentScreenActive()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val target = findComposerNode(root) ?: return false
            try {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)

                val setArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                if (setOk) {
                    Log.i(TAG, "injectTextIntoComposer succeeded via ACTION_SET_TEXT len=${text.length}")
                    return true
                }

                // Fallback: ClipboardManager + ACTION_PASTE (reliable for Malayalam Unicode)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("kairos_msg", text))
                    val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    Log.i(TAG, "injectTextIntoComposer paste fallback ok=$pasted len=${text.length}")
                    return pasted
                }
                false
            } finally {
                @Suppress("DEPRECATION")
                if (target !== root) target.recycle()
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Reusable zero-tap auto-submit helper for messaging, chat, and post flows.
     * Checks known WhatsApp / Messages send view IDs, generic `:id/send*` IDs, and
     * bilingual content-desc/text labels (`"Send"`, `"Send message"`, `"അയയ്ക്കുക"`).
     */
    fun clickSendButton(): Boolean {
        if (isSensitivePaymentScreenActive()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            // 1. Exact resource IDs (WhatsApp, WhatsApp Business, Google/Samsung/AOSP Messages)
            for (viewId in SEND_VIEW_IDS) {
                val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull().orEmpty()
                for (node in nodes) {
                    if (clickNodeOrParent(node)) {
                        Log.i(TAG, "clickSendButton matched viewId=$viewId")
                        return true
                    }
                }
            }

            // 2. Recursive scan for generic send IDs or bilingual labels ("Send", "അയയ്ക്കുക")
            val match = findSendButtonNode(root)
            if (match != null) {
                val ok = clickNodeOrParent(match)
                Log.i(TAG, "clickSendButton matched semantic node ok=$ok desc=${match.contentDescription} text=${match.text} id=${match.viewIdResourceName}")
                @Suppress("DEPRECATION")
                if (match !== root) match.recycle()
                if (ok) return true
            }
            false
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Returns `true` when the active composer appears empty/hint-only (or no longer holds
     * [expectedText]), indicating a message was submitted rather than left sitting in a draft.
     */
    fun isComposerEmptyOrSent(expectedText: String): Boolean {
        val probe = expectedText.trim().take(24).lowercase(Locale.ROOT)
        if (probe.isEmpty()) return true
        val root = rootInActiveWindow ?: return true
        return try {
            val composer = findComposerNode(root) ?: return true
            try {
                val current = composer.text?.toString()?.trim().orEmpty()
                if (current.isEmpty()) return true
                val lowerCurrent = current.lowercase(Locale.ROOT)
                val isHint = COMPOSER_HINT_LABELS.any { lowerCurrent == it }
                isHint || !lowerCurrent.contains(probe.take(min(probe.length, 10)))
            } finally {
                @Suppress("DEPRECATION")
                if (composer !== root) composer.recycle()
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    fun tapXY(x: Float, y: Float): Boolean {
        if (isSensitivePaymentScreenActive()) return false
        val dm = resources.displayMetrics
        val clampedX = min(max(1f, x), (dm.widthPixels - 1).coerceAtLeast(1).toFloat())
        val clampedY = min(max(1f, y), (dm.heightPixels - 1).coerceAtLeast(1).toFloat())
        val path = Path().apply { moveTo(clampedX, clampedY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun scrollDirection(scrollDown: Boolean): Boolean {
        if (isSensitivePaymentScreenActive()) return false
        val dm = resources.displayMetrics
        val midX = dm.widthPixels * 0.5f
        val startY = if (scrollDown) dm.heightPixels * 0.72f else dm.heightPixels * 0.28f
        val endY = if (scrollDown) dm.heightPixels * 0.25f else dm.heightPixels * 0.75f
        val path = Path().apply {
            moveTo(midX, startY)
            lineTo(midX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun typeTextInFocusedField(text: String): Boolean {
        return injectTextIntoComposer(text)
    }

    fun pressEnterOnFocusedField(): Boolean {
        if (isSensitivePaymentScreenActive()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditable(root)
                ?: return false
            val ok = focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            @Suppress("DEPRECATION")
            focused.recycle()
            ok
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    private fun clickNodeOrParent(start: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = start
        while (current != null) {
            if (current.isClickable && current.isEnabled) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
        }
        return false
    }

    private fun findComposerNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (id in COMPOSER_VIEW_IDS) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
            val first = matches.firstOrNull { it.isEditable || it.className?.contains("EditText") == true }
                ?: matches.firstOrNull()
            if (first != null) return first
        }
        return root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findFirstEditable(root)
    }

    private fun findSendButtonNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val viewId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val text = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

        val idMatch = viewId.endsWith(":id/send") ||
            viewId.endsWith(":id/send_button") ||
            viewId.endsWith(":id/send_message_button") ||
            viewId.endsWith(":id/send_btn") ||
            viewId.contains("send_message")
        val labelMatch = SEND_LABELS.any { label ->
            desc == label || text == label ||
                (desc.startsWith(label) && desc.length <= label.length + 12) ||
                (text.startsWith(label) && text.length <= label.length + 8)
        }

        if ((idMatch || labelMatch) && !node.isEditable && node.isEnabled) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findSendButtonNode(child)
            if (found != null) {
                if (found !== child) {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
                return found
            }
            @Suppress("DEPRECATION")
            child.recycle()
        }
        return null
    }

    private fun findFirstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.isEditable) return root
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findFirstEditable(child)
            if (found != null) {
                if (found !== child) {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
                return found
            }
            @Suppress("DEPRECATION")
            child.recycle()
        }
        return null
    }

    private fun collectNodeText(node: AccessibilityNodeInfo?, out: StringBuilder, maxNodes: Int, seen: IntArray = intArrayOf(0)) {
        if (node == null || seen[0] >= maxNodes) return
        seen[0]++
        node.text?.let { out.append(it).append(' ') }
        node.contentDescription?.let { out.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodeText(child, out, maxNodes, seen)
            @Suppress("DEPRECATION")
            child.recycle()
            if (seen[0] >= maxNodes) break
        }
    }

    companion object {
        private const val TAG = "JarvisA11yService"

        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        private val COMPOSER_VIEW_IDS = listOf(
            "com.whatsapp:id/entry",
            "com.whatsapp.w4b:id/entry",
            "com.google.android.apps.messaging:id/compose_message_text",
            "com.android.mms:id/embedded_text_editor",
            "com.samsung.android.messaging:id/editor_body"
        )

        private val SEND_VIEW_IDS = listOf(
            "com.whatsapp:id/send",
            "com.whatsapp.w4b:id/send",
            "com.google.android.apps.messaging:id/send_message_button_icon",
            "com.google.android.apps.messaging:id/send_message_button_container",
            "com.android.mms:id/send_button_sms",
            "com.samsung.android.messaging:id/send_button"
        )

        private val SEND_LABELS = listOf(
            "send",
            "send message",
            "send sms",
            "send mms",
            "അയയ്ക്കുക"
        )

        private val COMPOSER_HINT_LABELS = listOf(
            "message",
            "type a message",
            "text message",
            "sms",
            "mms",
            "സന്ദേശം"
        )

        private val PAYMENT_PACKAGE_HINTS = listOf(
            "upi", "nbu.paisa", "phonepe", "paytm", "bhim", "cred", "freecharge", "mobikwik", "bank"
        )

        private val PIN_SCREEN_KEYWORDS = listOf(
            "enter upi pin",
            "upi pin",
            "mpin",
            "enter 4-digit",
            "enter 6-digit",
            "enter pin",
            "confirm payment pin",
            "cvv"
        )

        fun isServiceEnabled(context: Context): Boolean {
            if (instance != null) return true
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            val expected = ComponentName(context, JarvisAccessibilityService::class.java)
            val enabledList = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            return enabledList.any { info ->
                val svc = info.resolveInfo.serviceInfo
                ComponentName(svc.packageName, svc.name) == expected
            }
        }

        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
