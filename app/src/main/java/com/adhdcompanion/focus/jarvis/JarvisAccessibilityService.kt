package com.adhdcompanion.focus.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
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
                var current: AccessibilityNodeInfo? = node
                var clicked = false
                while (current != null) {
                    if (current.isClickable) {
                        clicked = current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        break
                    }
                    current = current.parent
                }
                if (clicked) return true
            }
            false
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
        if (isSensitivePaymentScreenActive()) return false
        val root = rootInActiveWindow ?: return false
        return try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditable(root)
                ?: return false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            @Suppress("DEPRECATION")
            focused.recycle()
            ok
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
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
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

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
