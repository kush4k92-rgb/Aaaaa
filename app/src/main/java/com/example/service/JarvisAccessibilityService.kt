package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlin.coroutines.resume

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
    val parentClickableBounds: Rect? = null,
    val hintText: String = "",
    val longClickable: Boolean = false,
    val stateDescription: String = "",
    val windowType: String = "APP"
)

/**
 * User-enabled Android Accessibility Service for live multi-window indexed screen observation
 * and universal L1->L2->L3->LN UI automation across installed apps, dialogs, WebViews, and browsers.
 * Zero background data exfiltration — active window snapshots are read only on explicit commands.
 */
class JarvisAccessibilityService : AccessibilityService() {

    private val indexedNodes = LinkedHashMap<Int, AccessibilityNodeInfo>()
    private val indexedBounds = LinkedHashMap<Int, Rect>()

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
        indexedBounds.clear()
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

    fun boundsForIndex(index: Int): Rect? = synchronized(indexedNodes) {
        indexedBounds[index]?.let { Rect(it) }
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
            val nodes = captureScreenNodes(maxNodes = 60)
            val pkg = currentWindowPackage()
            val sig = "$pkg:${nodes.size}:${nodes.take(14).joinToString("|") { it.text.ifBlank { it.contentDescription }.take(18) }}"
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
            val nodes = captureScreenNodes(maxNodes = 60)
            val pkg = currentWindowPackage()
            val sig = "$pkg:${nodes.size}:${nodes.take(14).joinToString("|") { it.text.ifBlank { it.contentDescription }.take(18) }}"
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

    /**
     * Multi-window screen capture: traverses ALL visible windows (active app, dialogs,
     * system overlays, and IME) ordered so the focused/topmost application & dialog controls come first.
     */
    fun captureScreenNodes(maxNodes: Int = 150): List<UiNodeSnapshot> {
        val collected = mutableListOf<Pair<UiNodeSnapshot, AccessibilityNodeInfo>>()
        val visibleWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())

        if (visibleWindows.isNotEmpty()) {
            val ordered = visibleWindows.sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                    .thenBy { windowTypePriority(it.type) }
                    .thenByDescending { it.layer }
            )
            for (win in ordered) {
                if (collected.size >= maxNodes * 2) break
                val winRoot = runCatching { win.root }.getOrNull() ?: continue
                val winPkg = winRoot.packageName?.toString().orEmpty()
                // Skip our own overlay HUD if present so agent doesn't click its own status pill
                if (winPkg == packageName && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val winTypeLabel = when (win.type) {
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "OVERLAY"
                    else -> "APP"
                }
                traverseCollect(winRoot, winTypeLabel, collected, maxNodes * 2)
            }
        }

        if (collected.isEmpty()) {
            val root = rootInActiveWindow ?: return emptyList()
            traverseCollect(root, "APP", collected, maxNodes * 2)
        }

        // Prioritize interactive / editable / labeled nodes while keeping top-to-bottom reading order
        val finalPairs = if (collected.size <= maxNodes) {
            collected
        } else {
            val prioritized = collected.sortedByDescending { (snap, _) ->
                var score = 0
                if (snap.windowType == "APP") score += 20
                if (snap.clickable || snap.parentClickableBounds != null) score += 15
                if (snap.editable) score += 18
                if (snap.text.isNotBlank() || snap.contentDescription.isNotBlank()) score += 10
                if (snap.scrollable) score += 6
                if (snap.longClickable) score += 4
                score
            }.take(maxNodes)
            prioritized.sortedWith(compareBy<Pair<UiNodeSnapshot, AccessibilityNodeInfo>> {
                when (it.first.windowType) {
                    "APP" -> 0
                    "SYSTEM" -> 1
                    else -> 2
                }
            }.thenBy { it.first.bounds.top }.thenBy { it.first.bounds.left })
        }

        val out = ArrayList<UiNodeSnapshot>(finalPairs.size)
        val newNodes = LinkedHashMap<Int, AccessibilityNodeInfo>(finalPairs.size)
        val newBounds = LinkedHashMap<Int, Rect>(finalPairs.size)
        finalPairs.forEachIndexed { idx, (snap, node) ->
            out.add(snap.copy(index = idx))
            newNodes[idx] = node
            newBounds[idx] = Rect(snap.bounds)
        }

        synchronized(indexedNodes) {
            indexedNodes.clear()
            indexedNodes.putAll(newNodes)
            indexedBounds.clear()
            indexedBounds.putAll(newBounds)
        }
        return out
    }

    private fun windowTypePriority(type: Int): Int = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> 0
        AccessibilityWindowInfo.TYPE_SYSTEM -> 1
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> 2
        else -> 3
    }

    /**
     * Deterministic UI fingerprint hash over visible package and nodes for delta verification.
     */
    fun computeScreenFingerprintHash(
        nodes: List<UiNodeSnapshot> = captureScreenNodes(maxNodes = 120),
        pkg: String = currentWindowPackage()
    ): String {
        return computeFingerprintForSnapshots(nodes, pkg)
    }

    /**
     * Compact indexed JSON tree of interactive elements for LLM Observe -> Plan -> Act loops.
     */
    fun captureIndexedScreenJson(maxNodes: Int = 150): String {
        val nodes = captureScreenNodes(maxNodes)
        val pkg = currentWindowPackage()
        val arr = JSONArray()
        nodes.forEach { n ->
            val obj = JSONObject()
                .put("i", n.index)
                .put("cls", n.className.substringAfterLast('.'))
            if (n.text.isNotBlank()) obj.put("text", n.text.take(90))
            if (n.contentDescription.isNotBlank()) obj.put("desc", n.contentDescription.take(90))
            if (n.hintText.isNotBlank()) obj.put("hint", n.hintText.take(60))
            if (n.stateDescription.isNotBlank()) obj.put("state", n.stateDescription.take(40))
            val shortId = n.viewId.substringAfterLast('/')
            if (shortId.isNotBlank()) obj.put("id", shortId.take(48))
            if (n.clickable) obj.put("click", true)
            if (n.longClickable) obj.put("longClick", true)
            if (n.editable) obj.put("edit", true)
            if (n.scrollable) obj.put("scroll", true)
            if (n.checked) obj.put("checked", true)
            if (n.windowType != "APP") obj.put("win", n.windowType)
            obj.put("b", "${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom}")
            val pb = n.parentClickableBounds
            if (!n.clickable && pb != null && pb.width() > 0 && pb.height() > 0) {
                obj.put("pb", "${pb.left},${pb.top},${pb.right},${pb.bottom}")
            }
            arr.put(obj)
        }
        return JSONObject()
            .put("pkg", pkg)
            .put("fp", computeFingerprintForSnapshots(nodes, pkg))
            .put("elements", arr)
            .toString()
    }

    /**
     * Set-of-Mark visual fallback for WebViews / Canvas / unlabeled icon buttons (Android 11+ / API 30+).
     * Captures the screen and draws numbered cyan boxes `[i]` over interactive nodes, returning a compact Base64 JPEG.
     */
    suspend fun captureAnnotatedScreenshotForVision(maxWidthPx: Int = 720): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val nodes = captureScreenNodes(maxNodes = 90)
        val rawBitmap = captureAccessibilityBitmap() ?: return null
        return withContext(Dispatchers.Default) {
            runCatching {
                val srcW = rawBitmap.width.coerceAtLeast(1)
                val srcH = rawBitmap.height.coerceAtLeast(1)
                val scale = if (srcW > maxWidthPx) maxWidthPx.toFloat() / srcW.toFloat() else 1f
                val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                val dstH = (srcH * scale).toInt().coerceAtLeast(1)

                val softBitmap = rawBitmap.copy(Bitmap.Config.ARGB_8888, true)
                rawBitmap.recycle()

                val canvasBitmap = if (scale < 0.99f) {
                    Bitmap.createScaledBitmap(softBitmap, dstW, dstH, true).also {
                        if (it !== softBitmap) softBitmap.recycle()
                    }
                } else {
                    softBitmap
                }

                val canvas = Canvas(canvasBitmap)
                val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = Color.parseColor("#32DFF5")
                    strokeWidth = 2.5f
                }
                val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = Color.parseColor("#D9080E1A")
                }
                val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#32DFF5")
                    textSize = 20f
                    isFakeBoldText = true
                }

                nodes.filter { it.clickable || it.editable || it.parentClickableBounds != null }.take(55).forEach { n ->
                    val r = n.bounds
                    val left = (r.left * scale).coerceIn(0f, dstW - 2f)
                    val top = (r.top * scale).coerceIn(0f, dstH - 2f)
                    val right = (r.right * scale).coerceIn(left + 2f, dstW.toFloat())
                    val bottom = (r.bottom * scale).coerceIn(top + 2f, dstH.toFloat())
                    val rectF = RectF(left, top, right, bottom)
                    canvas.drawRect(rectF, boxPaint)

                    val tag = "${n.index}"
                    val tw = tagTextPaint.measureText(tag)
                    val bgRect = RectF(left, top, (left + tw + 10f).coerceAtMost(dstW.toFloat()), (top + 24f).coerceAtMost(dstH.toFloat()))
                    canvas.drawRect(bgRect, tagBgPaint)
                    canvas.drawText(tag, left + 5f, (top + 18f).coerceAtMost(dstH.toFloat()), tagTextPaint)
                }

                val baos = ByteArrayOutputStream()
                canvasBitmap.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                canvasBitmap.recycle()
                Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            }.getOrNull()
        }
    }

    private suspend fun captureAccessibilityBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(2500L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                val bmp = runCatching {
                                    val wrapped = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                    screenshot.hardwareBuffer.close()
                                    wrapped
                                }.getOrNull()
                                if (cont.isActive) cont.resume(bmp)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    fun readScreenSummary(maxLines: Int = 25): String {
        val nodes = captureScreenNodes(maxNodes = 100)
        if (nodes.isEmpty()) return "Active screen has no readable accessibility nodes."
        val pkg = currentWindowPackage()
        val lines = nodes.mapNotNull { n ->
            val label = n.text.ifBlank { n.contentDescription }.ifBlank { n.hintText }.trim()
            if (label.isEmpty()) null else buildString {
                append("[${n.index}] ")
                append(label.take(80))
                if (n.editable) append(" [input]")
                else if (n.clickable) append(" [button]")
                if (n.stateDescription.isNotBlank()) append(" (${n.stateDescription})")
            }
        }.distinct().take(maxLines)
        return buildString {
            if (pkg.isNotBlank()) append("App: $pkg\n")
            if (lines.isEmpty()) append("No labeled controls found.")
            else append(lines.joinToString("\n"))
        }
    }

    fun clickByIndex(index: Int): Boolean {
        val node = synchronized(indexedNodes) { indexedNodes[index] }
        if (node != null && performClickWithFallback(node)) return true
        val rect = boundsForIndex(index) ?: return false
        return if (rect.width() > 0 && rect.height() > 0) {
            tapAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
        } else false
    }

    fun longPressByIndex(index: Int): Boolean {
        val node = synchronized(indexedNodes) { indexedNodes[index] }
        if (node != null) {
            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && depth < 5) {
                if (cur.isLongClickable) {
                    val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
                cur = cur.parent
                depth++
            }
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                return longPressAtCoordinates(r.exactCenterX(), r.exactCenterY())
            }
        }
        val rect = boundsForIndex(index) ?: return false
        return if (rect.width() > 0 && rect.height() > 0) {
            longPressAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
        } else false
    }

    fun longPressByText(query: String): Boolean {
        val target = findNodeByQuery(query) ?: return false
        val ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)
        if (ok) return true
        val r = Rect()
        target.getBoundsInScreen(r)
        return r.width() > 0 && r.height() > 0 && longPressAtCoordinates(r.exactCenterX(), r.exactCenterY())
    }

    fun doubleTapByIndex(index: Int): Boolean {
        val rect = boundsForIndex(index) ?: return false
        return if (rect.width() > 0 && rect.height() > 0) {
            doubleTapAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
        } else false
    }

    fun doubleTapByText(query: String): Boolean {
        val target = findNodeByQuery(query) ?: return false
        val r = Rect()
        target.getBoundsInScreen(r)
        return r.width() > 0 && r.height() > 0 && doubleTapAtCoordinates(r.exactCenterX(), r.exactCenterY())
    }

    fun clickByText(query: String): Boolean {
        val target = findNodeByQuery(query) ?: return false
        return performClickWithFallback(target)
    }

    private fun orderedWindowRoots(): List<AccessibilityNodeInfo> {
        val visibleWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        val roots = mutableListOf<AccessibilityNodeInfo>()
        if (visibleWindows.isNotEmpty()) {
            val ordered = visibleWindows.sortedWith(
                compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                    .thenBy { windowTypePriority(it.type) }
                    .thenByDescending { it.layer }
            )
            for (win in ordered) {
                val winRoot = runCatching { win.root }.getOrNull() ?: continue
                val winPkg = winRoot.packageName?.toString().orEmpty()
                if (winPkg == packageName && win.type == AccessibilityWindowInfo.TYPE_APPLICATION) continue
                roots.add(winRoot)
            }
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        return roots
    }

    private fun findNodeByQuery(query: String): AccessibilityNodeInfo? {
        val roots = orderedWindowRoots()
        if (roots.isEmpty()) return null
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null
        for (root in roots) {
            val exact = findFirstNode(root) { node ->
                val t = node.text?.toString()?.trim()?.lowercase().orEmpty()
                val d = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
                val h = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim()?.lowercase().orEmpty() else ""
                t == needle || d == needle || h == needle
            }
            if (exact != null) return exact
        }
        for (root in roots) {
            val partial = findFirstNode(root) { node ->
                val t = node.text?.toString()?.lowercase().orEmpty()
                val d = node.contentDescription?.toString()?.lowercase().orEmpty()
                val id = node.viewIdResourceName?.lowercase().orEmpty()
                val h = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.lowercase().orEmpty() else ""
                t.contains(needle) || d.contains(needle) || h.contains(needle) || id.endsWith(needle)
            }
            if (partial != null) return partial
        }
        return null
    }

    fun captureVisibleItemTitles(maxItems: Int = 10): List<String> {
        val nodes = captureScreenNodes(maxNodes = 100)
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
        val nodes = captureScreenNodes(maxNodes = 100)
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
        val node = synchronized(indexedNodes) { indexedNodes[index] }
        if (node != null) {
            return setTextWithClipboardFallback(node, text)
        }
        return typeText(text)
    }

    fun typeText(text: String, targetHint: String? = null): Boolean {
        val roots = orderedWindowRoots()
        if (roots.isEmpty()) return false
        val hintLower = targetHint?.trim()?.lowercase().orEmpty()
        val inputNode = if (hintLower.isNotEmpty()) {
            roots.firstNotNullOfOrNull { root ->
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
                }
            } ?: roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable && it.isFocused } }
                ?: roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable } }
        } else {
            roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable && it.isFocused } }
                ?: roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable } }
        } ?: return false

        return setTextWithClipboardFallback(inputNode, text)
    }

    /**
     * Dismisses the soft keyboard only when an IME window actually exists and obscures
     * the target bounds (or bottom region), avoiding accidental navigation-back outside text fields.
     */
    fun dismissImeIfObscuring(targetBounds: Rect? = null): Boolean {
        val visibleWindows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        val imeWindow = visibleWindows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            ?: return false
        val imeRect = Rect()
        imeWindow.getBoundsInScreen(imeRect)
        if (imeRect.isEmpty) return false
        val overlaps = targetBounds == null || Rect.intersects(imeRect, targetBounds)
        return if (overlaps) performGlobalAction(GLOBAL_ACTION_BACK) else false
    }

    private fun setTextWithClipboardFallback(node: AccessibilityNodeInfo, text: String): Boolean {
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        runCatching { performClickWithFallback(node) }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val directOk = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (directOk) {
            runCatching { node.refresh() }
            val currentText = node.text?.toString().orEmpty()
            if (currentText.isNotEmpty() || text.isEmpty()) return true
        }

        // Clipboard fallback for custom EditText / WebView / Compose BasicTextField inputs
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

    suspend fun toggleAndVerify(
        query: String? = null,
        index: Int? = null,
        desiredChecked: Boolean? = null
    ): Pair<Boolean, String> {
        val beforeNodes = captureScreenNodes(maxNodes = 120)
        val beforeSnap = when {
            index != null -> beforeNodes.firstOrNull { it.index == index }
            !query.isNullOrBlank() -> beforeNodes.firstOrNull {
                val q = query.trim().lowercase()
                it.text.lowercase().contains(q) || it.contentDescription.lowercase().contains(q)
            }
            else -> null
        }
        val beforeChecked = beforeSnap?.checked
        val beforeState = beforeSnap?.stateDescription.orEmpty()
        if (desiredChecked != null && beforeChecked == desiredChecked) {
            return true to "Already ${if (desiredChecked) "ON" else "OFF"}"
        }
        val clicked = when {
            index != null -> clickByIndex(index)
            !query.isNullOrBlank() -> clickByText(query)
            else -> false
        }
        if (!clicked) return false to "Toggle target not found"
        delay(200L)
        val afterNodes = captureScreenNodes(maxNodes = 120)
        val afterSnap = when {
            beforeSnap != null -> afterNodes.firstOrNull {
                it.bounds == beforeSnap.bounds ||
                    (beforeSnap.text.isNotBlank() && it.text == beforeSnap.text) ||
                    (beforeSnap.contentDescription.isNotBlank() && it.contentDescription == beforeSnap.contentDescription)
            } ?: afterNodes.getOrNull(beforeSnap.index)
            !query.isNullOrBlank() -> afterNodes.firstOrNull {
                val q = query.trim().lowercase()
                it.text.lowercase().contains(q) || it.contentDescription.lowercase().contains(q)
            }
            else -> null
        }
        val afterChecked = afterSnap?.checked
        val afterState = afterSnap?.stateDescription.orEmpty()
        val verified = when {
            desiredChecked != null && afterChecked != null -> afterChecked == desiredChecked
            beforeChecked != null && afterChecked != null -> beforeChecked != afterChecked
            beforeState != afterState -> true
            else -> computeFingerprintForSnapshots(beforeNodes, currentWindowPackage()) !=
                computeFingerprintForSnapshots(afterNodes, currentWindowPackage())
        }
        val detail = if (afterChecked != null) {
            "State=${if (afterChecked) "ON" else "OFF"} (verified=$verified)"
        } else {
            "Toggled (verified=$verified)"
        }
        return verified to detail
    }

    fun copyFocusedText(): String? {
        val focused = orderedWindowRoots().firstNotNullOfOrNull { root ->
            findFirstNode(root) { it.isFocused }
        } ?: return null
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
        val roots = orderedWindowRoots()
        val target = roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable && it.isFocused } }
            ?: roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable } }
            ?: return false
        return runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
    }

    fun pressEnter(): Boolean {
        val roots = orderedWindowRoots()
        val target = roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable && it.isFocused } }
            ?: roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isEditable } }
        if (target != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ok = runCatching {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
            if (ok) return true
        }
        return clickByText("Search") || clickByText("Send") || clickByText("Go") || clickByText("Done")
    }

    fun scroll(direction: String): Boolean = scroll2D(direction)

    fun scroll2D(direction: String): Boolean {
        val dir = direction.trim().lowercase()
        val scrollable = orderedWindowRoots().firstNotNullOfOrNull { root ->
            findFirstNode(root) { it.isScrollable }
        }
        if (scrollable != null) {
            if (dir == "left" || dir == "right") {
                // Horizontal gesture works reliably across both ViewPager/HorizontalScrollView & Compose LazyRow
                if (swipeByDirection(dir)) return true
            }
            val action = when (dir) {
                "up", "back", "previous", "backward", "left" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            }
            val ok = runCatching { scrollable.performAction(action) }.getOrDefault(false)
            if (ok) return true
        }
        return swipeDirection(dir)
    }

    fun swipeDirection(dir: String): Boolean = swipeByDirection(dir.trim().lowercase())

    suspend fun scrollUntilFound(query: String, direction: String = "down", maxSwipes: Int = 10): Boolean {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return false
        var lastHash = ""
        var staleHits = 0
        for (attempt in 0..maxSwipes) {
            val nodes = captureScreenNodes(maxNodes = 120)
            val hit = nodes.any { n ->
                n.text.lowercase().contains(needle) ||
                    n.contentDescription.lowercase().contains(needle) ||
                    n.hintText.lowercase().contains(needle) ||
                    n.viewId.substringAfterLast('/').lowercase().contains(needle)
            }
            if (hit) return true
            val currentHash = computeFingerprintForSnapshots(nodes, currentWindowPackage())
            if (currentHash == lastHash) {
                staleHits++
                if (staleHits >= 2) return false
            } else {
                staleHits = 0
                lastHash = currentHash
            }
            if (attempt < maxSwipes) {
                val scrolled = scroll2D(direction)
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
        return dragGesture(x1, y1, x2, y2, durationMs = 280L)
    }

    fun dragGesture(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 420L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return runCatching {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(100L, 1800L))
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }.getOrDefault(false)
    }

    fun longPressAtCoordinates(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || x <= 0f || y <= 0f) return false
        return runCatching {
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(500L, 1500L))
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }.getOrDefault(false)
    }

    fun doubleTapAtCoordinates(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || x <= 0f || y <= 0f) return false
        return runCatching {
            val p1 = Path().apply { moveTo(x, y) }
            val p2 = Path().apply { moveTo(x, y) }
            val s1 = GestureDescription.StrokeDescription(p1, 0L, 45L)
            val s2 = GestureDescription.StrokeDescription(p2, 95L, 45L)
            dispatchGesture(GestureDescription.Builder().addStroke(s1).addStroke(s2).build(), null, null)
        }.getOrDefault(false)
    }

    fun dismissRoutinePopup(): String? = dismissBlockingPopup()

    /**
     * Best-effort detection & dismissal of blocking permission/promo popups so multi-step flows recover cleanly.
     */
    fun dismissBlockingPopup(): String? {
        val candidates = listOf(
            "While using the app", "Allow", "Not now", "Skip", "Later",
            "Close", "No thanks", "Cancel", "Dismiss", "Got it", "Accept"
        )
        val roots = orderedWindowRoots()
        if (roots.isEmpty()) return null
        val nodes = captureScreenNodes(maxNodes = 60)
        val hasDialogCue = nodes.size <= 26 || nodes.any {
            val t = it.text.lowercase()
            t.contains("allow ") || t.contains("permission") || t.contains("update available") ||
                t.contains("rate us") || t.contains("accept") || t.contains("cookies")
        }
        if (!hasDialogCue) return null
        for (label in candidates) {
            val hit = roots.firstNotNullOfOrNull { root ->
                findFirstNode(root) { n ->
                    val t = n.text?.toString()?.trim().orEmpty()
                    val d = n.contentDescription?.toString()?.trim().orEmpty()
                    t.equals(label, ignoreCase = true) || d.equals(label, ignoreCase = true)
                }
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
        val roots = orderedWindowRoots()
        if (roots.isEmpty()) return pkg.isNotBlank() && sensitivePkg.any { pkg.contains(it) }
        val passwordNode = roots.firstNotNullOfOrNull { root -> findFirstNode(root) { it.isPassword } }
        return passwordNode != null && (pkg.contains("pay") || pkg.contains("bank") || pkg.contains("upi"))
    }

    fun takeScreenshotAction(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun toggleSplitScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            @Suppress("DEPRECATION")
            performGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
        } else {
            false
        }
    }

    fun performGlobal(actionName: String): Boolean {
        val clean = actionName.trim().lowercase()
        if (clean == "screenshot") return takeScreenshotAction()
        if (clean == "split_screen") return toggleSplitScreen()
        val code = when (clean) {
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

    private fun traverseCollect(
        node: AccessibilityNodeInfo?,
        windowTypeLabel: String,
        collected: MutableList<Pair<UiNodeSnapshot, AccessibilityNodeInfo>>,
        limit: Int
    ) {
        if (node == null || collected.size >= limit) return
        val text = node.text?.toString().orEmpty().trim()
        val desc = node.contentDescription?.toString().orEmpty().trim()
        val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty().trim()
        } else ""
        val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            node.stateDescription?.toString().orEmpty().trim()
        } else ""
        val hasId = !node.viewIdResourceName.isNullOrBlank()
        if (text.isNotBlank() || desc.isNotBlank() || hint.isNotBlank() || stateDesc.isNotBlank() ||
            node.isEditable || node.isClickable || node.isLongClickable || node.isScrollable ||
            (hasId && node.isFocusable)
        ) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                val parentBounds = if (!node.isClickable) findClickableParentBounds(node) else null
                val snap = UiNodeSnapshot(
                    index = collected.size,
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
                    parentClickableBounds = parentBounds,
                    hintText = hint,
                    longClickable = node.isLongClickable,
                    stateDescription = stateDesc,
                    windowType = windowTypeLabel
                )
                collected.add(snap to node)
            }
        }
        for (i in 0 until node.childCount) {
            traverseCollect(node.getChild(i), windowTypeLabel, collected, limit)
            if (collected.size >= limit) return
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

        fun computeFingerprintForSnapshots(nodes: List<UiNodeSnapshot>, pkg: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(pkg.toByteArray(Charsets.UTF_8))
            nodes.take(120).forEach { n ->
                val line = "${n.windowType}|${n.className}|${n.text.take(40)}|${n.contentDescription.take(40)}|${n.hintText.take(24)}|${n.stateDescription}|${n.checked}|${n.bounds.left},${n.bounds.top},${n.bounds.right},${n.bounds.bottom};"
                md.update(line.toByteArray(Charsets.UTF_8))
            }
            return md.digest().take(8).joinToString("") { "%02x".format(it) }
        }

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
