package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class UiNodeSnapshot(
    val index: Int = 0,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val className: String,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean = false,
    val checked: Boolean = false,
    val bounds: Rect,
    val parentClickableBounds: Rect? = null
)

/**
 * User-enabled Android Accessibility Service for live indexed screen observation and
 * universal UI automation across installed apps and browsers.
 * Zero background data exfiltration — active window snapshots are read only on explicit commands.
 */
class JarvisAccessibilityService : AccessibilityService() {

    private val indexedNodes = LinkedHashMap<Int, AccessibilityNodeInfo>()

    @Volatile
    var lastWindowEventAtMs: Long = 0L
        private set

    @Volatile
    var lastContentEventAtMs: Long = 0L
        private set

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> lastWindowEventAtMs = now
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> lastContentEventAtMs = now
        }
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) {
            _currentPackage.value = pkg
        }
    }

    override fun onInterrupt() {
        // User or OS interrupted accessibility feedback
    }

    override fun onDestroy() {
        indexedNodes.clear()
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    fun currentWindowPackage(): String {
        return rootInActiveWindow?.packageName?.toString() ?: _currentPackage.value
    }

    fun isExternalAppForeground(jarvisPackageName: String): Boolean {
        val pkg = currentWindowPackage().trim()
        if (pkg.isBlank()) return false
        if (pkg.equals(jarvisPackageName, ignoreCase = true)) return false
        if (pkg.startsWith("com.android.systemui", ignoreCase = true) ||
            pkg.contains("launcher", ignoreCase = true)
        ) return false
        return true
    }

    /**
     * Event-driven + light-poll UI settle helper that returns as soon as the foreground window has
     * stabilized for >= [settleWindowMs] (replacing brittle multi-second fixed sleeps).
     */
    suspend fun waitForScreenSettle(
        timeoutMs: Long = 1500L,
        settleWindowMs: Long = 140L,
        pollMs: Long = 120L
    ): String {
        val start = System.currentTimeMillis()
        var lastSignature = ""
        while (System.currentTimeMillis() - start < timeoutMs) {
            val nodes = captureScreenNodes(maxNodes = 45)
            val pkg = currentWindowPackage()
            val sig = "$pkg:${nodes.size}:${nodes.take(12).joinToString("|") { it.text.ifBlank { it.contentDescription }.take(18) }}"
            val lastEvt = maxOf(lastWindowEventAtMs, lastContentEventAtMs)
            val eventQuiet = (System.currentTimeMillis() - lastEvt) >= settleWindowMs
            if (nodes.isNotEmpty() && sig == lastSignature && (eventQuiet || System.currentTimeMillis() - start >= pollMs)) {
                break
            }
            lastSignature = sig
            delay(pollMs)
        }
        return captureIndexedScreenJson()
    }

    /**
     * Polls until the foreground window has interactive nodes and its structure stops changing
     * (or until [timeoutMs] elapses), replacing brittle fixed short delays.
     */
    suspend fun waitForScreenStable(timeoutMs: Long = 2400L, pollMs: Long = 150L): String {
        val start = System.currentTimeMillis()
        var lastSignature = ""
        var stableHits = 0
        while (System.currentTimeMillis() - start < timeoutMs) {
            val nodes = captureScreenNodes(maxNodes = 45)
            val pkg = currentWindowPackage()
            val sig = "$pkg:${nodes.size}:${nodes.take(12).joinToString("|") { it.text.ifBlank { it.contentDescription }.take(18) }}"
            val lastEvt = maxOf(lastWindowEventAtMs, lastContentEventAtMs)
            val eventQuiet = (System.currentTimeMillis() - lastEvt) >= 150L
            if (nodes.isNotEmpty() && sig == lastSignature) {
                stableHits++
                if (stableHits >= 2 || eventQuiet) break
            } else {
                lastSignature = sig
                stableHits = 0
            }
            delay(pollMs)
        }
        return captureIndexedScreenJson()
    }

    fun captureScreenNodes(maxNodes: Int = 70): List<UiNodeSnapshot> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<UiNodeSnapshot>()
        val newMap = LinkedHashMap<Int, AccessibilityNodeInfo>()
        traverse(root, out, newMap, maxNodes)
        synchronized(indexedNodes) {
            indexedNodes.clear()
            indexedNodes.putAll(newMap)
        }
        return out
    }

    /**
     * Compact indexed JSON tree of interactive elements for LLM Observe -> Plan -> Act loops.
     */
    fun captureIndexedScreenJson(maxNodes: Int = 75): String {
        val nodes = captureScreenNodes(maxNodes)
        val pkg = currentWindowPackage()
        val arr = JSONArray()
        nodes.forEach { n ->
            val obj = JSONObject()
                .put("i", n.index)
                .put("cls", n.className.substringAfterLast('.'))
            if (n.text.isNotBlank()) obj.put("text", n.text.take(90))
            if (n.contentDescription.isNotBlank()) obj.put("desc", n.contentDescription.take(90))
            val shortId = n.viewId.substringAfterLast('/')
            if (shortId.isNotBlank()) obj.put("id", shortId.take(48))
            if (n.clickable) obj.put("click", true)
            if (n.editable) obj.put("edit", true)
            if (n.scrollable) obj.put("scroll", true)
            if (n.checked) obj.put("checked", true)
            obj.put("b", "${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}")
            val pb = n.parentClickableBounds
            if (!n.clickable && pb != null && pb.width() > 0 && pb.height() > 0) {
                obj.put("pb", "${pb.left},${pb.top},${pb.right},${pb.bottom}")
            }
            arr.put(obj)
        }
        return JSONObject()
            .put("pkg", pkg)
            .put("elements", arr)
            .toString()
    }

    fun readScreenSummary(maxLines: Int = 25): String {
        val nodes = captureScreenNodes(maxNodes = 80)
        if (nodes.isEmpty()) return "Active screen has no readable accessibility nodes."
        val pkg = currentWindowPackage()
        val lines = nodes.mapNotNull { n ->
            val label = n.text.ifBlank { n.contentDescription }.trim()
            if (label.isEmpty()) null else buildString {
                append("[${n.index}] ")
                append(label.take(80))
                if (n.editable) append(" [input]")
                else if (n.clickable) append(" [button]")
            }
        }.distinct().take(maxLines)
        return buildString {
            if (pkg.isNotBlank()) append("App: $pkg\n")
            if (lines.isEmpty()) append("No labeled controls found.")
            else append(lines.joinToString("\n"))
        }
    }

    fun clickByIndex(index: Int): Boolean {
        val node = synchronized(indexedNodes) { indexedNodes[index] } ?: return false
        return performClickWithFallback(node)
    }

    fun clickByText(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return false
        val exact = findFirstNode(root) { node ->
            val t = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            t == needle || d == needle
        }
        val target = exact ?: findFirstNode(root) { node ->
            val t = node.text?.toString()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase().orEmpty()
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            t.contains(needle) || d.contains(needle) || id.endsWith(needle)
        } ?: return false
        return performClickWithFallback(target)
    }

    fun captureVisibleItemTitles(maxItems: Int = 10): List<String> {
        val nodes = captureScreenNodes(maxNodes = 80)
        return nodes.asSequence()
            .filter { (it.clickable || it.parentClickableBounds != null) && !it.editable }
            .map { it.text.ifBlank { it.contentDescription }.trim() }
            .filter { it.length in 3..90 }
            .distinct()
            .take(maxItems)
            .toList()
    }

    fun clickVisibleItemByOrdinal(index: Int): Boolean {
        if (isSecureScreenDetected() || index < 0) return false
        val nodes = captureScreenNodes(maxNodes = 80)
        val candidates = nodes.filter { n ->
            val label = n.text.ifBlank { n.contentDescription }.trim()
            (n.clickable || n.parentClickableBounds != null) &&
                !n.editable &&
                label.length >= 4 &&
                n.bounds.top > 180
        }
        val hit = candidates.getOrNull(index) ?: return false
        return clickByIndex(hit.index)
    }

    suspend fun openInAppSection(section: String): Boolean {
        if (isSecureScreenDetected()) return false
        val candidates = when (section.trim().lowercase()) {
            "settings" -> listOf("Settings", "App settings", "Setting")
            "profile" -> listOf("You", "Profile", "Account", "My channel", "Switch account")
            "shorts" -> listOf("Shorts")
            "library" -> listOf("Library", "You")
            "subscriptions" -> listOf("Subscriptions")
            "notifications" -> listOf("Notifications")
            "downloads" -> listOf("Downloads")
            "history" -> listOf("History")
            "search" -> listOf("Search", "Ask Meta AI or Search")
            else -> listOf(section.trim())
        }
        for (label in candidates) {
            if (clickByText(label)) return true
        }
        // 1-hop YouTube pattern: if "Settings" wasn't on Home, tap "You"/"Account" then "Settings"
        if (section.equals("settings", ignoreCase = true)) {
            if (clickByText("You") || clickByText("Account") || clickByText("Profile")) {
                delay(180L)
                if (clickByText("Settings")) return true
            }
        }
        return false
    }

    suspend fun performInAppSearch(query: String): Boolean {
        if (isSecureScreenDetected() || query.isBlank()) return false
        val clean = query.trim()
        // Try typing directly if search input is already visible; otherwise open search button first
        val alreadyTyped = typeText(clean, targetHint = "search")
        if (!alreadyTyped) {
            val clickedSearch = clickByText("Search") ||
                clickByText("Ask Meta AI or Search") ||
                clickByText("Search YouTube") ||
                clickByText("खोजें")
            if (!clickedSearch) return false
            delay(160L)
            if (!(typeText(clean, targetHint = "search") || typeText(clean))) {
                return false
            }
        }
        delay(120L)
        return pressEnter() || true
    }

    fun typeByIndex(index: Int, text: String): Boolean {
        val node = synchronized(indexedNodes) { indexedNodes[index] } ?: return typeText(text)
        return setTextWithClipboardFallback(node, text)
    }

    fun typeText(text: String, targetHint: String? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val hintLower = targetHint?.trim()?.lowercase().orEmpty()
        val inputNode = if (hintLower.isNotEmpty()) {
            findFirstNode(root) { node ->
                val hintMatch = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.lowercase()?.contains(hintLower) == true
                } else false
                node.isEditable && (
                    node.text?.toString()?.lowercase()?.contains(hintLower) == true ||
                        node.contentDescription?.toString()?.lowercase()?.contains(hintLower) == true ||
                        hintMatch ||
                        node.viewIdResourceName?.lowercase()?.contains(hintLower) == true
                    )
            } ?: findFirstNode(root) { it.isEditable && it.isFocused }
                ?: findFirstNode(root) { it.isEditable }
        } else {
            findFirstNode(root) { it.isEditable && it.isFocused }
                ?: findFirstNode(root) { it.isEditable }
        } ?: return false

        return setTextWithClipboardFallback(inputNode, text)
    }

    private fun setTextWithClipboardFallback(node: AccessibilityNodeInfo, text: String): Boolean {
        // Focus/click input node first so stubborn fields (Play Store, WebViews, WhatsApp) accept input
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { performClickWithFallback(node) }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val directOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (directOk) return true

        // Clipboard fallback for custom EditText / WebView inputs
        return runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
            cm.setPrimaryClip(ClipData.newPlainText("JARVIS", text))
            val selectAllArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, node.text?.length ?: 0)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectAllArgs)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
    }

    fun copyFocusedText(): String? {
        val root = rootInActiveWindow ?: return null
        val focused = findFirstNode(root) { it.isFocused } ?: return null
        val copied = focused.text?.toString()?.takeIf { it.isNotBlank() }
        if (copied != null) {
            runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("JARVIS", copied))
            }
        }
        return copied
    }

    fun pasteIntoFocused(): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findFirstNode(root) { it.isEditable && it.isFocused }
            ?: findFirstNode(root) { it.isEditable }
            ?: return false
        return runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
    }

    fun pressEnter(): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = findFirstNode(root) { it.isEditable && it.isFocused }
            ?: findFirstNode(root) { it.isEditable }
        if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ok = runCatching {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
            if (ok) return true
        }
        return clickByText("Search") || clickByText("Send") || clickByText("Go") || clickByText("Done")
    }

    fun scroll(direction: String): Boolean {
        val dir = direction.trim().lowercase()
        val root = rootInActiveWindow
        if (root != null) {
            val scrollable = findFirstNode(root) { it.isScrollable }
            if (scrollable != null) {
                val action = when (dir) {
                    "up", "back", "previous", "backward", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                }
                val ok = runCatching { scrollable.performAction(action) }.getOrDefault(false)
                if (ok) return true
            }
        }
        return swipeDirection(dir)
    }

    fun swipeDirection(dir: String): Boolean = swipeByDirection(dir.trim().lowercase())

    suspend fun scrollUntilFound(query: String, direction: String = "down", maxSwipes: Int = 6): Boolean {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return false
        for (attempt in 0..maxSwipes) {
            val nodes = captureScreenNodes(maxNodes = 80)
            val hit = nodes.any { n ->
                n.text.lowercase().contains(needle) ||
                    n.contentDescription.lowercase().contains(needle) ||
                    n.viewId.substringAfterLast('/').lowercase().contains(needle)
            }
            if (hit) return true
            if (attempt < maxSwipes) {
                val scrolled = scroll(direction)
                if (!scrolled) swipeDirection(direction)
                delay(220L)
            }
        }
        return false
    }

    private fun swipeByDirection(dir: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat().coerceAtLeast(480f)
        val h = dm.heightPixels.toFloat().coerceAtLeast(800f)
        val (x1, y1, x2, y2) = when (dir) {
            "up", "backward", "previous" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f)
            "left" -> listOf(w * 0.80f, h * 0.5f, w * 0.20f, h * 0.5f)
            "right" -> listOf(w * 0.20f, h * 0.5f, w * 0.80f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.78f, w * 0.5f, h * 0.28f)
        }
        return runCatching {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }.getOrDefault(false)
    }

    /**
     * Best-effort detection & dismissal of blocking permission/promo popups so multi-step flows recover cleanly.
     */
    fun dismissBlockingPopup(): String? {
        val candidates = listOf(
            "While using the app", "Allow", "Not now", "Skip", "Later",
            "Close", "No thanks", "Cancel", "Dismiss", "Got it"
        )
        val root = rootInActiveWindow ?: return null
        val nodes = captureScreenNodes(maxNodes = 40)
        // Only treat as a popup if the screen looks like a compact overlay/dialog or explicitly shows dismiss actions
        val hasDialogCue = nodes.size <= 22 || nodes.any {
            val t = it.text.lowercase()
            t.contains("allow ") || t.contains("permission") || t.contains("update available") || t.contains("rate us")
        }
        if (!hasDialogCue) return null
        for (label in candidates) {
            val hit = findFirstNode(root) { n ->
                val t = n.text?.toString()?.trim().orEmpty()
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                t.equals(label, ignoreCase = true) || d.equals(label, ignoreCase = true)
            }
            if (hit != null && performClickWithFallback(hit)) {
                return label
            }
        }
        return null
    }

    /**
     * Detects likely FLAG_SECURE / banking / PIN / OTP screens so automation pauses safely.
     */
    fun isSecureScreenDetected(): Boolean {
        val pkg = currentWindowPackage().lowercase()
        val sensitivePkg = listOf("paytm", "phonepe", "gpay", "paisa", "upi", "bank", "authenticator", "keyguard")
        if (sensitivePkg.any { pkg.contains(it) }) {
            val nodes = captureScreenNodes(maxNodes = 15)
            if (nodes.isEmpty()) return true
        }
        val root = rootInActiveWindow ?: return pkg.isNotBlank() && sensitivePkg.any { pkg.contains(it) }
        val passwordNode = findFirstNode(root) { it.isPassword }
        return passwordNode != null && (pkg.contains("pay") || pkg.contains("bank") || pkg.contains("upi"))
    }

    fun performGlobal(actionName: String): Boolean {
        val code = when (actionName.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(code)
    }

    private fun performClickWithFallback(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                if (ok) return true
            }
            cur = cur.parent
            depth++
        }
        val directOk = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (directOk) return true

        // Gesture tap fallback for custom-drawn buttons / Compose nodes / top-right profile avatars / gear icons
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            return tapAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
        }
        val parentBounds = findClickableParentBounds(node)
        if (parentBounds != null && parentBounds.width() > 0 && parentBounds.height() > 0) {
            return tapAtCoordinates(parentBounds.exactCenterX(), parentBounds.exactCenterY())
        }
        return false
    }

    private fun findClickableParentBounds(node: AccessibilityNodeInfo): Rect? {
        var parent = node.parent
        var depth = 0
        while (parent != null && depth < 5) {
            if (parent.isClickable) {
                val r = Rect()
                parent.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) return r
            }
            parent = parent.parent
            depth++
        }
        return null
    }

    fun tapAtCoordinates(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (x <= 0f || y <= 0f) return false
        return runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }.getOrDefault(false)
    }

    private fun traverse(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiNodeSnapshot>,
        map: MutableMap<Int, AccessibilityNodeInfo>,
        maxNodes: Int
    ) {
        if (node == null || out.size >= maxNodes) return
        val text = node.text?.toString().orEmpty().trim()
        val desc = node.contentDescription?.toString().orEmpty().trim()
        val hasId = !node.viewIdResourceName.isNullOrBlank()
        if (text.isNotBlank() || desc.isNotBlank() || node.isEditable || node.isClickable || node.isScrollable || (hasId && node.isFocusable)) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val parentBounds = if (!node.isClickable) findClickableParentBounds(node) else null
                val idx = out.size
                out.add(
                    UiNodeSnapshot(
                        index = idx,
                        text = text,
                        contentDescription = desc,
                        viewId = node.viewIdResourceName.orEmpty(),
                        className = node.className?.toString().orEmpty(),
                        clickable = node.isClickable,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        checked = if (Build.VERSION.SDK_INT >= 36) {
                            node.checked == AccessibilityNodeInfo.CHECKED_STATE_TRUE
                        } else {
                            @Suppress("DEPRECATION")
                            node.isChecked
                        },
                        bounds = rect,
                        parentClickableBounds = parentBounds
                    )
                )
                map[idx] = node
            }
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChild(i), out, map, maxNodes)
            if (out.size >= maxNodes) return
        }
    }

    private fun findFirstNode(
        node: AccessibilityNodeInfo?,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val hit = findFirstNode(node.getChild(i), predicate)
            if (hit != null) return hit
        }
        return null
    }

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentPackage = MutableStateFlow("")
        val currentPackage: StateFlow<String> = _currentPackage.asStateFlow()

        fun isEnabledInSettings(context: Context): Boolean {
            val expected = "${context.packageName}/${JarvisAccessibilityService::class.java.name}"
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) } || instance != null
        }
    }
}
