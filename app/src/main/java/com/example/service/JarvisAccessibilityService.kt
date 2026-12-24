package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UiNodeSnapshot(
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val className: String,
    val clickable: Boolean,
    val editable: Boolean,
    val bounds: Rect
)

/**
 * User-enabled Android Accessibility Service for live screen reading and safe UI automation.
 * Zero background data exfiltration — active window snapshots are read only on explicit commands.
 */
class JarvisAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isNotBlank()) {
            _currentPackage.value = pkg
        }
    }

    override fun onInterrupt() {
        // User or OS interrupted accessibility feedback
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    fun currentWindowPackage(): String {
        return rootInActiveWindow?.packageName?.toString() ?: _currentPackage.value
    }

    fun captureScreenNodes(maxNodes: Int = 60): List<UiNodeSnapshot> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<UiNodeSnapshot>()
        traverse(root, out, maxNodes)
        return out
    }

    fun readScreenSummary(maxLines: Int = 25): String {
        val nodes = captureScreenNodes(maxNodes = 80)
        if (nodes.isEmpty()) return "Active screen has no readable accessibility nodes."
        val pkg = currentWindowPackage()
        val lines = nodes.mapNotNull { n ->
            val label = n.text.ifBlank { n.contentDescription }.trim()
            if (label.isEmpty()) null else buildString {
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

    fun clickByText(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return false
        val target = findFirstNode(root) { node ->
            val t = node.text?.toString()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.lowercase().orEmpty()
            val id = node.viewIdResourceName?.lowercase().orEmpty()
            t.contains(needle) || d.contains(needle) || id.endsWith(needle)
        } ?: return false
        return performClickUpTree(target)
    }

    fun typeText(text: String, targetHint: String? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val hintLower = targetHint?.trim()?.lowercase().orEmpty()
        val inputNode = if (hintLower.isNotEmpty()) {
            findFirstNode(root) { node ->
                val hintMatch = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    node.hintText?.toString()?.lowercase()?.contains(hintLower) == true
                } else false
                node.isEditable && (
                    node.text?.toString()?.lowercase()?.contains(hintLower) == true ||
                        node.contentDescription?.toString()?.lowercase()?.contains(hintLower) == true ||
                        hintMatch ||
                        node.viewIdResourceName?.lowercase()?.contains(hintLower) == true
                    )
            } ?: findFirstNode(root) { it.isEditable && it.isFocused }
        } else {
            findFirstNode(root) { it.isEditable && it.isFocused }
                ?: findFirstNode(root) { it.isEditable }
        } ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(direction: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val scrollable = findFirstNode(root) { it.isScrollable } ?: return false
        val action = when (direction.trim().lowercase()) {
            "up", "back", "previous", "backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        }
        return scrollable.performAction(action)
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

    private fun performClickUpTree(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun traverse(node: AccessibilityNodeInfo?, out: MutableList<UiNodeSnapshot>, maxNodes: Int) {
        if (node == null || out.size >= maxNodes) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isNotBlank() || desc.isNotBlank() || node.isEditable || node.isClickable) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            out.add(
                UiNodeSnapshot(
                    text = text,
                    contentDescription = desc,
                    viewId = node.viewIdResourceName.orEmpty(),
                    className = node.className?.toString().orEmpty(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    bounds = rect
                )
            )
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChild(i), out, maxNodes)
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
