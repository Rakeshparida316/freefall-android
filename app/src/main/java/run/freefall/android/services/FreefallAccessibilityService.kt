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
import run.freefall.android.protocol.AXElement
import kotlin.coroutines.resume

/**
 * Reads the live Android UI tree (strictly redacting password fields) and executes
 * Accessibility element actions (#N), touch gestures, global actions, and app launches.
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
            _frontmostApp.value = resolveAppLabel(pkg)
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

    fun frontmostAppName(): String? {
        val pkg = rootInActiveWindow?.packageName?.toString() ?: lastPackage ?: return null
        return resolveAppLabel(pkg)
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg)

    fun snapshotElements(maxCount: Int = 120): Pair<List<AXElement>, Map<Int, AXElement>> {
        clearNodeCache()
        val root = rootInActiveWindow ?: return emptyList<AXElement>() to emptyMap()
        val list = mutableListOf<AXElement>()
        val byId = mutableMapOf<Int, AXElement>()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || nextId > maxCount || depth > 24) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val isPassword = node.isPassword
            val text = if (isPassword) null else node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val desc = if (isPassword) null else node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val hint = if (isPassword) null else node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }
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
                elementNodes[n] = node
            }

            if (isPassword) return // Never inspect descendants of password fields

            for (i in 0 until node.childCount) {
                if (nextId > maxCount) break
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        return list to byId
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
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun doubleTap(x: Float, y: Float): Boolean {
        val ok1 = tap(x, y, 60L)
        if (!ok1) return false
        kotlinx.coroutines.delay(90L)
        return tap(x, y, 60L)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 280L): Boolean {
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
        val node = findNode(n) ?: return false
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
        val node = findNode(n) ?: return false
        return node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
            node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
    }

    fun typeIntoElement(n: Int, text: String): Boolean {
        val node = findNode(n) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun typeIntoFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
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
        val pm = packageManager
        // Exact package launch first
        pm.getLaunchIntentForPackage(target)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(it)
            return true
        }
        // Match by installed app label
        val needle = target.lowercase().trim()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase() == needle
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().contains(needle) ||
                it.activityInfo.packageName.lowercase().contains(needle)
        } ?: return false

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
    }
}
