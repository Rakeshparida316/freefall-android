package run.freefall.android.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import run.freefall.android.agent.PrivacyGuard
import run.freefall.android.protocol.AXElement
import kotlin.coroutines.resume

data class UiSnapshot(
    val elements: List<AXElement>,
    val byId: Map<Int, AXElement>,
    val blockedReason: String? = null
)

/**
 * Hardened AccessibilityService:
 * - Refuses to read or act inside financial, banking, UPI/payment, crypto, authenticator,
 *   and password-manager apps.
 * - Redacts password fields (`isPassword`) and sensitive patterns (OTP/card/UPI/PAN/Aadhaar/secrets).
 * - Never sends any data off-device (INTERNET permission is removed from the app).
 */
class FreefallAccessibilityService : AccessibilityService() {

    private var lastPackage: String? = null
    private val elementNodes = mutableMapOf<Int, AccessibilityNodeInfo>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        _instance.value = this
        _connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            lastPackage = pkg
            val blocked = PrivacyGuard.isBlockedPackage(pkg)
            _blockedAppActive.value = blocked
            _frontmostApp.value = if (blocked) "Protected app" else resolveAppLabel(pkg)
        }
    }

    override fun onInterrupt() {
        // No continuous feedback active
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearNodeCache()
        _instance.value = null
        _connected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearNodeCache()
        _instance.value = null
        _connected.value = false
        super.onDestroy()
    }

    private fun clearNodeCache() {
        elementNodes.clear()
    }

    private fun currentPackage(): String? =
        rootInActiveWindow?.packageName?.toString() ?: lastPackage

    private fun isCurrentAppBlocked(): Boolean {
        val pkg = currentPackage()
        val blocked = PrivacyGuard.isBlockedPackage(pkg)
        _blockedAppActive.value = blocked
        return blocked
    }

    fun frontmostAppName(): String? {
        val pkg = currentPackage() ?: return null
        return if (PrivacyGuard.isBlockedPackage(pkg)) "Protected app" else resolveAppLabel(pkg)
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg)

    fun snapshotElements(maxCount: Int = 120): UiSnapshot {
        clearNodeCache()
        val root = rootInActiveWindow ?: return UiSnapshot(emptyList(), emptyMap())
        val pkg = root.packageName?.toString()
        if (PrivacyGuard.isBlockedPackage(pkg)) {
            _blockedAppActive.value = true
            return UiSnapshot(
                elements = emptyList(),
                byId = emptyMap(),
                blockedReason = "Protected financial or password app is open"
            )
        }
        _blockedAppActive.value = false

        val list = mutableListOf<AXElement>()
        val byId = mutableMapOf<Int, AXElement>()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || nextId > maxCount || depth > 24) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isPassword = node.isPassword
            val rawText = if (isPassword) null else node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val rawDesc = if (isPassword) null else node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val rawHint = if (isPassword) null else node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val text = rawText?.let { PrivacyGuard.redact(it) }
            val desc = rawDesc?.let { PrivacyGuard.redact(it) }
            val hint = rawHint?.let { PrivacyGuard.redact(it) }
            val viewId = node.viewIdResourceName?.takeIf { it.isNotBlank() }

            val meaningful = node.isVisibleToUser && bounds.width() > 0 && bounds.height() > 0 && (
                isPassword || node.isClickable || node.isEditable || node.isLongClickable ||
                    node.isScrollable || text != null || desc != null || hint != null
                )

            if (meaningful) {
                val n = nextId++
                val role = classifyRole(node)
                val el = AXElement(
                    n = n,
                    role = role,
                    title = if (node.isEditable) null else text,
                    label = desc,
                    placeholder = hint,
                    id = viewId,
                    value = if (node.isEditable && !isPassword) text else null,
                    enabled = node.isEnabled,
                    x = bounds.left,
                    y = bounds.top,
                    w = bounds.width(),
                    h = bounds.height(),
                    isPassword = isPassword
                )
                list.add(el)
                byId[n] = el
                if (!isPassword) {
                    elementNodes[n] = node
                }
            }

            if (isPassword) return // Never inspect descendants of password fields

            for (i in 0 until node.childCount) {
                if (nextId > maxCount) break
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        return UiSnapshot(list, byId)
    }

    private fun classifyRole(node: AccessibilityNodeInfo): String {
        val cls = node.className?.toString()?.lowercase().orEmpty()
        return when {
            node.isPassword -> "password_field"
            node.isEditable || "edittext" in cls -> "field"
            "button" in cls || (node.isClickable && node.childCount == 0) -> "button"
            "checkbox" in cls -> "checkbox"
            "switch" in cls || "toggle" in cls -> "switch"
            "recyclerview" in cls || "scrollview" in cls || "listview" in cls -> "scroll"
            "imageview" in cls -> "image"
            "textview" in cls -> "text"
            else -> "group"
        }
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 80L): Boolean {
        if (isCurrentAppBlocked()) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun doubleTap(x: Float, y: Float): Boolean {
        if (isCurrentAppBlocked()) return false
        val ok1 = tap(x, y, 60L)
        if (!ok1) return false
        kotlinx.coroutines.delay(90L)
        return tap(x, y, 60L)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 280L): Boolean {
        if (isCurrentAppBlocked()) return false
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 1200L))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    private suspend fun dispatch(gesture: GestureDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val started = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!started && cont.isActive) cont.resume(false)
        }

    fun pressElement(n: Int): Boolean {
        if (isCurrentAppBlocked()) return false
        val node = findNode(n) ?: return false
        if (node.isPassword) return false
        if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 4) {
            if (parent.isClickable) return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            parent = parent.parent
            hops++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun focusElement(n: Int): Boolean {
        if (isCurrentAppBlocked()) return false
        val node = findNode(n) ?: return false
        if (node.isPassword) return false
        return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
            node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
    }

    fun typeIntoElement(n: Int, text: String): Boolean {
        if (isCurrentAppBlocked()) return false
        val node = findNode(n) ?: return false
        if (node.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun typeIntoFocused(text: String): Boolean {
        if (isCurrentAppBlocked()) return false
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (focused.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun performSystemAction(action: String): Boolean {
        val id = when (action.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return performGlobalAction(id)
    }

    fun openApp(target: String): Boolean {
        if (PrivacyGuard.isBlockedPackage(target)) return false
        val pm = packageManager
        pm.getLaunchIntentForPackage(target)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
            return true
        }
        val needle = target.lowercase().trim()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase() == needle
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(needle) ||
                it.activityInfo.packageName.lowercase().contains(needle)
        } ?: return false

        if (PrivacyGuard.isBlockedPackage(match.activityInfo.packageName)) return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    private fun findNode(n: Int): AccessibilityNodeInfo? {
        elementNodes[n]?.let { if (it.refresh()) return it }
        snapshotElements()
        return elementNodes[n]
    }

    companion object {
        private val _instance = MutableStateFlow<FreefallAccessibilityService?>(null)
        val instance: StateFlow<FreefallAccessibilityService?> = _instance

        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected

        private val _frontmostApp = MutableStateFlow<String?>(null)
        val frontmostApp: StateFlow<String?> = _frontmostApp

        private val _blockedAppActive = MutableStateFlow(false)
        val blockedAppActive: StateFlow<Boolean> = _blockedAppActive
    }
}
