package com.example.core

import android.content.Context
import android.provider.Settings
import com.example.data.prefs.ExecutionMode
import com.example.service.JarvisAccessibilityService
import com.example.service.JarvisOverlayService
import com.example.service.JarvisSessionService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PendingSendConfirmation(
    val appLabel: String,
    val contactName: String,
    val messageText: String,
    val reason: String = "",
    val confirmClickText: String = "Send"
)

data class AutomationResult(
    val ok: Boolean,
    val status: String, // "Completed", "PendingConfirm", "HandedOff", "Blocked", "Cancelled", "Error"
    val summary: String,
    val externalToolSuggestion: String? = null
)

data class TaskContextSnapshot(
    val currentApp: String = "",
    val currentPackage: String = "",
    val lastSearchQuery: String = "",
    val lastVisibleItems: List<String> = emptyList(),
    val lastAction: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Universal multi-step UI automation orchestrator backed by JarvisAccessibilityService.
 * Runs Observe -> Plan -> Act -> Verify loops across ALL installed apps and browsers (up to 40 steps),
 * plus sub-300ms deterministic local fast paths for in-app/media/navigation controls (0 LLM calls).
 */
class AppAutomationOrchestrator(
    private val context: Context,
    private val deviceController: NativeDeviceController,
    private val isVoiceSessionActive: () -> Boolean = { false }
) {
    private val cancelled = AtomicBoolean(false)
    private val runToken = AtomicLong(0L)

    private val _pendingSend = MutableStateFlow<PendingSendConfirmation?>(null)
    val pendingSend: StateFlow<PendingSendConfirmation?> = _pendingSend.asStateFlow()

    private val _stepStatus = MutableStateFlow<String?>(null)
    val stepStatus: StateFlow<String?> = _stepStatus.asStateFlow()

    private val _taskContext = MutableStateFlow(TaskContextSnapshot())
    val taskContext: StateFlow<TaskContextSnapshot> = _taskContext.asStateFlow()

    @Volatile
    private var pendingConfirmIndex: Int? = null

    fun cancelActiveFlow(stopService: Boolean = true) {
        runToken.incrementAndGet()
        cancelled.set(true)
        pendingConfirmIndex = null
        _pendingSend.value = null
        _stepStatus.value = "Automation stopped."
        JarvisOverlayService.stop(context)
        if (stopService) {
            if (isVoiceSessionActive()) {
                JarvisSessionService.restoreVoiceSessionStatus(context)
            } else {
                JarvisSessionService.stopSession(context)
            }
        }
    }

    fun confirmPendingSend(): AutomationResult {
        val pending = _pendingSend.value
            ?: return AutomationResult(false, "Error", "No pending action awaiting confirmation.")
        val targetIdx = pendingConfirmIndex
        pendingConfirmIndex = null
        _pendingSend.value = null
        val a11y = JarvisAccessibilityService.instance
            ?: return AutomationResult(false, "Blocked", "Accessibility Service is off. Enable it in Permission Control Center or tap ${pending.confirmClickText} manually.")
        val clicked = (targetIdx != null && a11y.clickByIndex(targetIdx)) ||
            a11y.clickByText(pending.confirmClickText) ||
            a11y.clickByText("Send") ||
            a11y.clickByText("भेजें") ||
            a11y.clickByText("Confirm") ||
            a11y.clickByText("Pay") ||
            a11y.clickByText("Delete")
        JarvisOverlayService.stop(context)
        return if (clicked) {
            val detail = if (pending.reason.isNotBlank()) pending.reason else "Sent \"${pending.messageText}\" to ${pending.contactName} on ${pending.appLabel}."
            AutomationResult(true, "Completed", "Confirmed: $detail")
        } else {
            AutomationResult(false, "HandedOff", "Ready on ${pending.appLabel}; please tap ${pending.confirmClickText} on screen to finish.")
        }
    }

    fun dismissPendingSend() {
        pendingConfirmIndex = null
        _pendingSend.value = null
        _stepStatus.value = null
        JarvisOverlayService.stop(context)
    }

    /**
     * Universal Observe -> Plan -> Act -> Verify loop working on ANY installed Android app or browser.
     * [planNextAction] receives (goal, screenJson, stepHistorySummary) and returns an atomic JSON command:
     *   {"action":"click","index":3,"text":"Install","label":"Tapping Install..."}
     *   {"action":"type","index":2,"text":"Free Fire India","label":"Typing search..."}
     *   {"action":"scroll","direction":"down"}
     *   {"action":"press_back" | "press_home" | "press_enter" | "copy_text" | "paste_text"}
     *   {"action":"wait","ms":1000}
     *   {"action":"ask_user_confirm","reason":"Confirm payment/delete/send","index":5,"text":"Send"}
     *   {"action":"need_external_tool","suggestion":"https://... or description"}
     *   {"action":"done","summary":"Installed Free Fire India."}
     */
    suspend fun runGoalFlow(
        appQuery: String,
        goal: String,
        autoSend: Boolean,
        showOverlay: Boolean,
        executionMode: ExecutionMode = ExecutionMode.FAST,
        maxSteps: Int = DEFAULT_MAX_STEPS,
        planVisionAction: (suspend (goal: String, annotatedImageBase64: String, screenJson: String, history: List<String>) -> JSONObject?)? = null,
        planNextAction: suspend (goal: String, screenJson: String, history: List<String>) -> JSONObject?
    ): AutomationResult {
        val myToken = runToken.incrementAndGet()
        cancelled.set(false)
        pendingConfirmIndex = null
        _pendingSend.value = null
        fun isAborted(): Boolean = cancelled.get() || runToken.get() != myToken

        val cleanApp = MultilingualNlu.normalizeAppQuery(appQuery)
        val cleanGoal = goal.trim()

        if (cleanGoal.isEmpty()) {
            return AutomationResult(false, "Error", "No automation goal specified.")
        }

        val stepDelayMs = executionMode.stepDelayMs
        val forceOverlayForBackground = executionMode == ExecutionMode.BACKGROUND
        val canOverlay = (showOverlay || forceOverlayForBackground) && Settings.canDrawOverlays(context)
        if (canOverlay) {
            JarvisOverlayService.onStopRequested = { cancelActiveFlow() }
            JarvisOverlayService.onConfirmRequested = { confirmPendingSend() }
        }

        val modePrefix = if (executionMode == ExecutionMode.BACKGROUND) "[Background] " else ""
        JarvisSessionService.startAutomationSession(context, "${modePrefix}Opening $cleanApp...")
        fun report(step: String, showConfirm: Boolean = false) {
            val labeled = "$modePrefix$step"
            _stepStatus.value = labeled
            JarvisSessionService.updateStatus(context, labeled)
            if (canOverlay) {
                JarvisOverlayService.updateStatus(context, labeled, showConfirm)
            }
        }

        val a11y = JarvisAccessibilityService.instance
        val alreadyForeground = a11y != null && isTargetPackageForeground(a11y.currentWindowPackage(), cleanApp)

        // Step 0: Launch target app or URL (skip relaunch if target app is already foreground!)
        if (!alreadyForeground) {
            report("Opening $cleanApp...")
            val launch = if (cleanApp.startsWith("http://") || cleanApp.startsWith("https://")) {
                deviceController.openUrlInBrowser(cleanApp)
            } else {
                deviceController.findAndLaunchApp(cleanApp)
            }
            if (launch.status == "Error") {
                return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Error", launch.message))
            }
            if (isAborted()) return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Cancelled", "Replaced by new command."))
        } else {
            report("Using active $cleanApp screen...")
        }

        if (a11y == null) {
            return finishOverlayAndReturn(
                canOverlay,
                AutomationResult(
                    ok = true,
                    status = "HandedOff",
                    summary = "Opened $cleanApp. Enable JARVIS Accessibility Service for automated steps."
                )
            )
        }

        val history = mutableListOf<String>()
        val recentSignatures = mutableListOf<String>()
        val backtrackStack = ArrayDeque<String>()
        var consecutiveDeadEnds = 0
        var lastCopiedText = ""
        val effectiveGoal = if (autoSend) "$cleanGoal (autoSend=true)" else "$cleanGoal (autoSend=false: ask_user_confirm before sending messages, payments, or deleting)"

        for (step in 1..maxSteps) {
            if (isAborted()) return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Cancelled", "Stopped by user."))

            report("Step $step/$maxSteps: Observing screen...")
            val screenJson = a11y.waitForScreenSettle(
                timeoutMs = if (executionMode == ExecutionMode.FAST) 1500L else 2600L,
                settleWindowMs = 140L,
                pollMs = if (executionMode == ExecutionMode.FAST) 120L else 180L
            )
            if (isAborted()) return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Cancelled", "Stopped by user."))

            // Respect FLAG_SECURE / banking / PIN / OTP screens
            if (a11y.isSecureScreenDetected()) {
                val reason = "Sensitive screen detected. Paused for safety."
                _pendingSend.value = PendingSendConfirmation(cleanApp, cleanApp, cleanGoal, reason = reason, confirmClickText = "Continue")
                report(reason, showConfirm = true)
                return AutomationResult(ok = true, status = "PendingConfirm", summary = reason)
            }

            // Detect repeated identical screens -> auto-dismiss popup, scroll, or automatic BACK backtrack
            val screenSig = computeScreenSignature(screenJson)
            val isStuckLoop = isLoopRepeated(recentSignatures, screenSig)
            recentSignatures.add(screenSig)
            if (!isStuckLoop) {
                consecutiveDeadEnds = 0
                if (backtrackStack.lastOrNull() != screenSig) {
                    backtrackStack.addLast(screenSig)
                    if (backtrackStack.size > 16) backtrackStack.removeFirst()
                }
            } else {
                consecutiveDeadEnds++
                val dismissed = a11y.dismissRoutinePopup()
                if (dismissed != null) {
                    history.add("Step $step: auto_dismiss_popup(\"$dismissed\") -> ok")
                    report("Step $step/$maxSteps: Dismissed popup \"$dismissed\"")
                    delay(200)
                    continue
                } else if (consecutiveDeadEnds >= 2) {
                    val popped = a11y.performGlobal("back")
                    history.add("Step $step: backtrack_after_dead_end(press_back=$popped) — explore alternate path or different tab")
                    report("Step $step/$maxSteps: Backtracking from dead-end...")
                    consecutiveDeadEnds = 0
                    delay(260)
                    continue
                } else {
                    history.add("Step $step: LOOP_WARNING - screen repeated identically; try scrolling, pressing back, or a different element index.")
                    a11y.scroll("down")
                    delay(200)
                }
            }

            // Set-of-Mark Vision fallback when Accessibility nodes are sparse (e.g. WebView / Canvas / game UI)
            val sparseUi = isSparseAccessibilityTree(screenJson)
            val visionPlan = if (sparseUi && planVisionAction != null) {
                val annotated = a11y.captureAnnotatedScreenshotForVision()
                if (!annotated.isNullOrBlank()) {
                    report("Step $step/$maxSteps: Using visual UI detection...")
                    planVisionAction(effectiveGoal, annotated, screenJson, history)
                } else null
            } else null

            val plan = visionPlan ?: planNextAction(effectiveGoal, screenJson, history)
                ?: return finishOverlayAndReturn(
                    canOverlay,
                    AutomationResult(
                        ok = false,
                        status = "HandedOff",
                        summary = "Opened $cleanApp and observed the screen, but the AI planner did not return a valid next step. Complete \"$cleanGoal\" manually or check your AI Provider."
                    )
                )

            val action = plan.optString("action").trim().lowercase()
            val label = plan.optString("label").ifBlank { action }
            report("Step $step/$maxSteps: $label")

            when (action) {
                "done" -> {
                    val summary = plan.optString("summary").ifBlank { "Completed \"$cleanGoal\" in $cleanApp." }
                    return finishOverlayAndReturn(canOverlay, AutomationResult(true, "Completed", summary))
                }
                "need_external_tool" -> {
                    val suggestion = plan.optString("suggestion").ifBlank { "Open a web tool in Chrome to finish this task." }
                    val url = if (suggestion.startsWith("http")) suggestion else null
                    if (url != null) {
                        deviceController.openUrlInBrowser(url)
                    }
                    return finishOverlayAndReturn(
                        canOverlay,
                        AutomationResult(
                            ok = true,
                            status = "HandedOff",
                            summary = "External tool recommended: $suggestion",
                            externalToolSuggestion = suggestion
                        )
                    )
                }
                "ask_user_confirm" -> {
                    val reason = plan.optString("reason").ifBlank { "Confirm sensitive action in $cleanApp" }
                    val targetText = plan.optString("text").ifBlank { "Send" }
                    pendingConfirmIndex = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index") else null
                    _pendingSend.value = PendingSendConfirmation(
                        appLabel = cleanApp,
                        contactName = cleanApp,
                        messageText = cleanGoal,
                        reason = reason,
                        confirmClickText = targetText
                    )
                    report("Confirm required: $reason", showConfirm = true)
                    return AutomationResult(
                        ok = true,
                        status = "PendingConfirm",
                        summary = "Paused before final step: $reason. Tap Confirm to proceed or Dismiss to stop."
                    )
                }
                "click" -> {
                    val beforeHash = a11y.computeScreenFingerprintHash()
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text").trim()
                    var clicked = (idx >= 0 && a11y.clickByIndex(idx)) || (txt.isNotEmpty() && a11y.clickByText(txt))
                    delay(stepDelayMs)
                    val afterHash = a11y.computeScreenFingerprintHash()
                    var delta = beforeHash != afterHash
                    // Delta verification fallback: if UI didn't change and node had bounds, retry gesture tap at bounds center
                    if (!delta && idx >= 0) {
                        val rect = a11y.boundsForIndex(idx)
                        if (rect != null && rect.width() > 0 && rect.height() > 0) {
                            val coordOk = a11y.tapAtCoordinates(rect.exactCenterX(), rect.exactCenterY())
                            if (coordOk) {
                                clicked = true
                                delay(stepDelayMs)
                                delta = a11y.computeScreenFingerprintHash() != beforeHash
                            }
                        }
                    }
                    history.add("Step $step: click(index=$idx, text=$txt) -> ${if (clicked) "ok" else "failed"} (uiChanged=$delta)")
                }
                "long_press" -> {
                    val beforeHash = a11y.computeScreenFingerprintHash()
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text").trim()
                    val ok = (idx >= 0 && a11y.longPressByIndex(idx)) || (txt.isNotEmpty() && a11y.longPressByText(txt))
                    delay(stepDelayMs)
                    val delta = a11y.computeScreenFingerprintHash() != beforeHash
                    history.add("Step $step: long_press(index=$idx, text=$txt) -> $ok (uiChanged=$delta)")
                }
                "double_tap" -> {
                    val beforeHash = a11y.computeScreenFingerprintHash()
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text").trim()
                    val ok = (idx >= 0 && a11y.doubleTapByIndex(idx)) || (txt.isNotEmpty() && a11y.doubleTapByText(txt))
                    delay(stepDelayMs)
                    val delta = a11y.computeScreenFingerprintHash() != beforeHash
                    history.add("Step $step: double_tap(index=$idx, text=$txt) -> $ok (uiChanged=$delta)")
                }
                "vision_tap" -> {
                    val beforeHash = a11y.computeScreenFingerprintHash()
                    val dm = context.resources.displayMetrics
                    val x = when {
                        plan.has("nx") -> (plan.optDouble("nx", 0.5).toFloat() * dm.widthPixels)
                        else -> plan.optDouble("x", 0.0).toFloat()
                    }
                    val y = when {
                        plan.has("ny") -> (plan.optDouble("ny", 0.5).toFloat() * dm.heightPixels)
                        else -> plan.optDouble("y", 0.0).toFloat()
                    }
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val ok = if (idx >= 0) a11y.clickByIndex(idx) else a11y.tapAtCoordinates(x, y)
                    delay(stepDelayMs)
                    val delta = a11y.computeScreenFingerprintHash() != beforeHash
                    history.add("Step $step: vision_tap(index=$idx, x=${x.toInt()}, y=${y.toInt()}) -> $ok (uiChanged=$delta)")
                }
                "type" -> {
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text")
                    val typed = if (idx >= 0) a11y.typeByIndex(idx, txt) else a11y.typeText(txt)
                    val targetBounds = if (idx >= 0) a11y.boundsForIndex(idx) else null
                    if (plan.optBoolean("submit", false)) {
                        delay(120L)
                        a11y.pressEnter()
                    } else if (plan.optBoolean("dismissKeyboard", false)) {
                        a11y.dismissImeIfObscuring(targetBounds)
                    }
                    history.add("Step $step: type(index=$idx, text=\"${txt.take(40)}\") -> ${if (typed) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "toggle_verify" -> {
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text").trim().ifBlank { null }
                    val desired = if (plan.has("desired") && !plan.isNull("desired")) plan.optBoolean("desired") else null
                    val (verified, detail) = a11y.toggleAndVerify(query = txt, index = idx.takeIf { it >= 0 }, desiredChecked = desired)
                    history.add("Step $step: toggle_verify(index=$idx, text=$txt) -> $verified ($detail)")
                    delay(stepDelayMs)
                }
                "scroll", "scroll_2d" -> {
                    val dir = plan.optString("direction").ifBlank { "down" }
                    val ok = a11y.scroll2D(dir)
                    history.add("Step $step: scroll_2d($dir) -> ${if (ok) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "swipe" -> {
                    val dir = plan.optString("direction").ifBlank { "up" }
                    val ok = a11y.swipeDirection(dir)
                    history.add("Step $step: swipe($dir) -> ${if (ok) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "drag" -> {
                    val x1 = plan.optDouble("x1", 0.0).toFloat()
                    val y1 = plan.optDouble("y1", 0.0).toFloat()
                    val x2 = plan.optDouble("x2", 0.0).toFloat()
                    val y2 = plan.optDouble("y2", 0.0).toFloat()
                    val dir = plan.optString("direction").trim()
                    val ok = if (x1 > 0f && y1 > 0f && x2 > 0f && y2 > 0f) {
                        a11y.dragGesture(x1, y1, x2, y2, plan.optLong("durationMs", 420L))
                    } else if (dir.isNotEmpty()) {
                        a11y.swipeDirection(dir)
                    } else false
                    history.add("Step $step: drag -> $ok")
                    delay(stepDelayMs)
                }
                "scroll_until_found" -> {
                    val target = plan.optString("text").trim()
                    val dir = plan.optString("direction").ifBlank { "down" }
                    val found = a11y.scrollUntilFound(target, dir, maxSwipes = 10)
                    history.add("Step $step: scroll_until_found(\"$target\", $dir) -> ${if (found) "found" else "not_found"}")
                    delay(stepDelayMs)
                }
                "dismiss_popup" -> {
                    val dismissed = a11y.dismissRoutinePopup()
                    history.add("Step $step: dismiss_popup -> ${dismissed ?: "none"}")
                    delay(200)
                }
                "screenshot" -> {
                    val ok = a11y.takeScreenshotAction()
                    history.add("Step $step: screenshot -> $ok")
                    delay(250)
                }
                "split_screen" -> {
                    val ok = a11y.toggleSplitScreen()
                    history.add("Step $step: split_screen -> $ok")
                    delay(250)
                }
                "press_back" -> {
                    val ok = a11y.performGlobal("back")
                    history.add("Step $step: press_back -> $ok")
                    delay(180)
                }
                "press_home" -> {
                    val ok = a11y.performGlobal("home")
                    history.add("Step $step: press_home -> $ok")
                    delay(180)
                }
                "press_recents" -> {
                    val ok = a11y.performGlobal("recents")
                    history.add("Step $step: press_recents -> $ok")
                    delay(180)
                }
                "open_notifications" -> {
                    val ok = a11y.performGlobal("notifications")
                    history.add("Step $step: open_notifications -> $ok")
                    delay(180)
                }
                "press_enter" -> {
                    val ok = a11y.pressEnter()
                    history.add("Step $step: press_enter -> $ok")
                    delay(200)
                }
                "copy_text" -> {
                    val copied = a11y.copyFocusedText().orEmpty()
                    lastCopiedText = copied
                    history.add("Step $step: copy_text -> \"${copied.take(40)}\"")
                    delay(140)
                }
                "paste_text" -> {
                    val ok = a11y.pasteIntoFocused()
                    history.add("Step $step: paste_text (\"${lastCopiedText.take(20)}\") -> $ok")
                    delay(160)
                }
                "wait" -> {
                    val ms = plan.optLong("ms", 900L).coerceIn(250L, 4000L)
                    delay(ms)
                    history.add("Step $step: wait(${ms}ms)")
                }
                else -> {
                    history.add("Step $step: unknown action \"$action\"")
                    return finishOverlayAndReturn(
                        canOverlay,
                        AutomationResult(false, "HandedOff", "Agent stopped on unrecognized action \"$action\" while running \"$cleanGoal\".")
                    )
                }
            }
        }

        return finishOverlayAndReturn(
            canOverlay,
            AutomationResult(
                ok = true,
                status = "HandedOff",
                summary = "Completed $maxSteps steps toward \"$cleanGoal\" in $cleanApp. Verify on screen to finish."
            )
        )
    }

    internal fun isSparseAccessibilityTree(screenJson: String): Boolean {
        return runCatching {
            val arr = JSONObject(screenJson).optJSONArray("elements") ?: return true
            if (arr.length() <= 4) return true
            var labeledInteractive = 0
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val hasLabel = obj.optString("text").isNotBlank() || obj.optString("desc").isNotBlank() || obj.optString("hint").isNotBlank()
                if (hasLabel && (obj.optBoolean("click") || obj.optBoolean("edit") || obj.has("pb"))) {
                    labeledInteractive++
                }
            }
            labeledInteractive <= 2
        }.getOrDefault(false)
    }

    internal fun computeScreenSignature(screenJson: String): String {
        val fp = runCatching { JSONObject(screenJson).optString("fp") }.getOrDefault("")
        if (fp.isNotBlank()) return fp
        return "${screenJson.length}:${screenJson.take(180).hashCode()}:${screenJson.takeLast(80).hashCode()}"
    }

    internal fun isLoopRepeated(previousSignatures: List<String>, currentSignature: String): Boolean {
        if (previousSignatures.size < 2) return false
        return previousSignatures.takeLast(2).all { it == currentSignature }
    }

    private fun finishOverlayAndReturn(canOverlay: Boolean, result: AutomationResult): AutomationResult {
        if (canOverlay) JarvisOverlayService.stop(context)
        if (isVoiceSessionActive()) {
            JarvisSessionService.restoreVoiceSessionStatus(context)
        } else {
            JarvisSessionService.stopSession(context)
        }
        _stepStatus.value = result.summary
        return result
    }

    internal fun isTargetPackageForeground(foregroundPkg: String, targetAppQuery: String): Boolean {
        val fg = foregroundPkg.trim().lowercase()
        val q = MultilingualNlu.normalizeAppQuery(targetAppQuery).lowercase()
        if (fg.isBlank() || q.isBlank()) return false
        return when (q) {
            "youtube", "yt" -> fg.contains("youtube")
            "whatsapp", "wa" -> fg.contains("whatsapp")
            "play store" -> fg.contains("vending")
            "chrome" -> fg.contains("chrome")
            "gmail" -> fg.contains("google.android.gm")
            "maps" -> fg.contains("apps.maps")
            "instagram" -> fg.contains("instagram")
            "telegram" -> fg.contains("telegram")
            "spotify" -> fg.contains("spotify")
            else -> fg.contains(q.replace(" ", ""))
        }
    }

    /**
     * Sub-300ms zero-quota local execution path for Media controls, Global nav/scroll/swipe,
     * percent volume, in-app search, in-app section tabs (Settings/Profile/Shorts), and ordinal item taps.
     */
    suspend fun executeLocalInAppFastPath(intent: NluIntent): ActionOutcome? {
        val a11y = JarvisAccessibilityService.instance
        val pkg = a11y?.currentWindowPackage().orEmpty()
        val externalFg = a11y?.isExternalAppForeground(context.packageName) == true

        fun updateSnapshot(actionLabel: String, searchQ: String? = null) {
            val visible = a11y?.captureVisibleItemTitles(8).orEmpty()
            if (visible.isNotEmpty()) {
                MultilingualNlu.setReferentList(visible)
            }
            val prev = _taskContext.value
            _taskContext.value = TaskContextSnapshot(
                currentApp = prev.currentApp,
                currentPackage = pkg.ifBlank { prev.currentPackage },
                lastSearchQuery = searchQ ?: prev.lastSearchQuery,
                lastVisibleItems = if (visible.isNotEmpty()) visible else prev.lastVisibleItems,
                lastAction = actionLabel,
                updatedAtMs = System.currentTimeMillis()
            )
        }

        return when (intent) {
            is NluIntent.MediaControl -> {
                val res = deviceController.dispatchMediaAction(intent.action)
                updateSnapshot("media_${intent.action.name.lowercase()}")
                res
            }
            is NluIntent.SetVolumePercent -> {
                val res = deviceController.setMediaVolumePercent(intent.percent)
                updateSnapshot("volume_${intent.percent}")
                res
            }
            is NluIntent.GlobalNav -> {
                if (a11y == null) {
                    if (intent.action == GlobalNavAction.HOME) {
                        return deviceController.goToAndroidHome()
                    }
                    return ActionOutcome("Error", "Enable Accessibility Service first.")
                }
                val ok = when (intent.action) {
                    GlobalNavAction.BACK -> a11y.performGlobal("back")
                    GlobalNavAction.HOME -> a11y.performGlobal("home")
                    GlobalNavAction.RECENTS -> a11y.performGlobal("recents")
                    GlobalNavAction.NOTIFICATIONS -> a11y.performGlobal("notifications")
                    GlobalNavAction.SCROLL_DOWN -> a11y.scroll("down")
                    GlobalNavAction.SCROLL_UP -> a11y.scroll("up")
                    GlobalNavAction.SWIPE_LEFT -> a11y.swipeDirection("left")
                    GlobalNavAction.SWIPE_RIGHT -> a11y.swipeDirection("right")
                }
                val msg = when {
                    !ok -> "Couldn't perform ${intent.action.name.lowercase()}."
                    intent.action == GlobalNavAction.BACK -> "Gone back."
                    intent.action == GlobalNavAction.HOME -> "On Home screen."
                    intent.action == GlobalNavAction.RECENTS -> "Opened Recents."
                    intent.action == GlobalNavAction.NOTIFICATIONS -> "Notifications opened."
                    intent.action == GlobalNavAction.SCROLL_DOWN -> "Scrolled down."
                    intent.action == GlobalNavAction.SCROLL_UP -> "Scrolled up."
                    intent.action == GlobalNavAction.SWIPE_LEFT -> "Swiped left."
                    intent.action == GlobalNavAction.SWIPE_RIGHT -> "Swiped right."
                    else -> "Done."
                }
                updateSnapshot("nav_${intent.action.name.lowercase()}")
                ActionOutcome(if (ok) "Completed" else "Error", msg)
            }
            is NluIntent.InAppSearch -> {
                if (externalFg && a11y != null) {
                    if (a11y.isSecureScreenDetected()) {
                        return ActionOutcome("Blocked", "Protected screen detected.")
                    }
                    val ok = a11y.performInAppSearch(intent.query)
                    if (ok) {
                        updateSnapshot("in_app_search", searchQ = intent.query)
                        ActionOutcome("Completed", "Searching ${intent.query}.")
                    } else {
                        ActionOutcome("Error", "Search bar not found on screen.")
                    }
                } else {
                    deviceController.openWebSearch(intent.query)
                }
            }
            is NluIntent.InAppOpenSection -> {
                if (externalFg && a11y != null) {
                    if (a11y.isSecureScreenDetected()) {
                        return ActionOutcome("Blocked", "Protected screen detected.")
                    }
                    val ok = a11y.openInAppSection(intent.section)
                    if (ok) {
                        updateSnapshot("open_section_${intent.section}")
                        val label = intent.section.replaceFirstChar { it.uppercase() }
                        ActionOutcome("Completed", "$label opened.")
                    } else if (intent.section == "settings") {
                        deviceController.openSystemSettings("general")
                    } else {
                        ActionOutcome("Error", "${intent.section} not found on screen.")
                    }
                } else if (intent.section == "settings") {
                    deviceController.openSystemSettings("general")
                } else {
                    ActionOutcome("Error", "Open the app first to open ${intent.section}.")
                }
            }
            is NluIntent.InAppSelectItem -> {
                if (a11y != null && externalFg) {
                    if (a11y.isSecureScreenDetected()) {
                        return ActionOutcome("Blocked", "Protected screen detected.")
                    }
                    val ok = a11y.clickVisibleItemByOrdinal(intent.index)
                    if (ok) {
                        updateSnapshot("select_item_${intent.index}")
                        ActionOutcome("Completed", "Opened item ${intent.index + 1}.")
                    } else {
                        ActionOutcome("Error", "Item ${intent.index + 1} not found.")
                    }
                } else {
                    null
                }
            }
            is NluIntent.SetStreamVolume -> {
                val res = when {
                    intent.percent != null -> deviceController.setStreamVolumePercent(intent.stream, intent.percent)
                    intent.direction != null -> deviceController.adjustStreamVolume(intent.stream, intent.direction)
                    else -> ActionOutcome("Completed", "${intent.stream} volume: ${deviceController.getStreamVolumePercent(intent.stream)}%")
                }
                updateSnapshot("stream_volume_${intent.stream}")
                res
            }
            is NluIntent.SetRingerMode -> {
                val res = deviceController.setRingerMode(intent.mode)
                updateSnapshot("ringer_${intent.mode}")
                res
            }
            is NluIntent.ToggleSpeakerphone -> {
                val res = deviceController.setSpeakerphoneOn(intent.enable)
                updateSnapshot("speaker_${intent.enable}")
                res
            }
            is NluIntent.SetAlarm -> {
                val res = deviceController.setAlarm(intent.hour, intent.minute, intent.label)
                updateSnapshot("set_alarm")
                res
            }
            is NluIntent.SetTimer -> {
                val res = deviceController.setTimer(intent.seconds, intent.label)
                updateSnapshot("set_timer")
                res
            }
            is NluIntent.DeviceStatusQuery -> {
                when (intent.target) {
                    "battery" -> deviceController.getBatteryStatusSummary()
                    "storage" -> deviceController.getStorageSummary()
                    else -> deviceController.getNetworkStatusSummary()
                }
            }
            is NluIntent.NotificationControl -> {
                when (intent.action) {
                    "clear" -> deviceController.dismissAllNotifications()
                    "reply" -> deviceController.replyToLatestNotification(intent.target.ifBlank { null }, intent.replyText)
                    else -> deviceController.readNotificationsSummary()
                }
            }
            is NluIntent.AccessibilityControl -> {
                if (a11y == null) {
                    ActionOutcome("Error", "Enable Accessibility Service first for ${intent.action}.")
                } else {
                    val ok = a11y.performGlobal(intent.action)
                    val label = if (intent.action == "screenshot") "Screenshot captured." else "Toggled split screen."
                    ActionOutcome(if (ok) "Completed" else "Error", if (ok) label else "Could not perform ${intent.action}.")
                }
            }
            else -> null
        }
    }

    suspend fun runSendMessageFlow(
        appQuery: String,
        contactName: String,
        messageText: String,
        autoSend: Boolean,
        showOverlay: Boolean,
        executionMode: ExecutionMode = ExecutionMode.FAST
    ): AutomationResult {
        val myToken = runToken.incrementAndGet()
        cancelled.set(false)
        pendingConfirmIndex = null
        _pendingSend.value = null
        fun isAborted(): Boolean = cancelled.get() || runToken.get() != myToken
        val stepDelayMs = executionMode.stepDelayMs

        val cleanApp = MultilingualNlu.normalizeAppQuery(appQuery)
        val cleanContact = MultilingualNlu.stripFillerParticles(contactName).ifBlank { contactName.trim() }
        val cleanMsg = MultilingualNlu.stripFillerParticles(messageText).ifBlank { messageText.trim() }

        if (cleanContact.isEmpty() || cleanMsg.isEmpty()) {
            return AutomationResult(false, "Error", "Need both contact name and message text.")
        }

        val canOverlay = (showOverlay || executionMode == ExecutionMode.BACKGROUND) && Settings.canDrawOverlays(context)
        if (canOverlay) {
            JarvisOverlayService.onStopRequested = { cancelActiveFlow() }
            JarvisOverlayService.onConfirmRequested = { confirmPendingSend() }
        }

        if (executionMode == ExecutionMode.BACKGROUND) {
            JarvisSessionService.startAutomationSession(context, "[Background] Opening $cleanApp...")
        }

        fun report(step: String, showConfirm: Boolean = false) {
            val labeled = if (executionMode == ExecutionMode.BACKGROUND) "[Background] $step" else step
            _stepStatus.value = labeled
            if (executionMode == ExecutionMode.BACKGROUND) {
                JarvisSessionService.updateStatus(context, labeled)
            }
            if (canOverlay) {
                JarvisOverlayService.updateStatus(context, labeled, showConfirm)
            }
        }

        // Step 1: Launch target app
        report("Step 1/5: Opening $cleanApp...")
        val launch = deviceController.findAndLaunchApp(cleanApp)
        if (launch.status == "Error") {
            if (canOverlay) JarvisOverlayService.stop(context)
            return AutomationResult(false, "Error", launch.message)
        }
        if (isAborted()) return AutomationResult(false, "Cancelled", "Stopped by user.")

        // Check Accessibility availability before attempting UI automation
        val a11y = JarvisAccessibilityService.instance
        if (a11y == null) {
            if (canOverlay) JarvisOverlayService.stop(context)
            return AutomationResult(
                ok = true,
                status = "HandedOff",
                summary = "Opened $cleanApp. To auto-search \"$cleanContact\" and type \"$cleanMsg\", enable JARVIS Accessibility Service in Permission Control Center."
            )
        }

        // Step 2: Search contact with smart stabilization polling
        a11y.waitForScreenStable(timeoutMs = 3000L, pollMs = 350L)
        if (isAborted()) return AutomationResult(false, "Cancelled", "Stopped by user.")
        report("Step 2/5: Searching $cleanContact...")
        val clickedSearch = a11y.clickByText("Search") || a11y.clickByText("Ask Meta AI or Search") || a11y.clickByText("खोजें")
        delay(stepDelayMs)
        if (!clickedSearch) {
            a11y.typeText(cleanContact, targetHint = "search")
        } else {
            a11y.typeText(cleanContact, targetHint = "search") || a11y.typeText(cleanContact)
        }

        // Step 3: Open matching chat
        a11y.waitForScreenStable(timeoutMs = 2500L, pollMs = 350L)
        if (cancelled.get()) return AutomationResult(false, "Cancelled", "Stopped by user.")
        report("Step 3/5: Opening chat with $cleanContact...")
        val openedChat = a11y.clickByText(cleanContact)
        if (!openedChat) {
            if (canOverlay) JarvisOverlayService.stop(context)
            return AutomationResult(
                ok = false,
                status = "HandedOff",
                summary = "Searched \"$cleanContact\" in $cleanApp, but could not auto-select the chat. Tap the contact on screen."
            )
        }

        // Step 4: Type message
        a11y.waitForScreenStable(timeoutMs = 2500L, pollMs = 350L)
        if (cancelled.get()) return AutomationResult(false, "Cancelled", "Stopped by user.")
        report("Step 4/5: Typing \"$cleanMsg\"...")
        val typed = a11y.typeText(cleanMsg, targetHint = "message") || a11y.typeText(cleanMsg)
        if (!typed) {
            if (canOverlay) JarvisOverlayService.stop(context)
            return AutomationResult(
                ok = false,
                status = "HandedOff",
                summary = "Opened $cleanContact in $cleanApp, but could not locate message input field."
            )
        }

        // Step 5: Auto-send or pause for 1-tap confirmation
        if (autoSend) {
            delay(400)
            if (cancelled.get()) return AutomationResult(false, "Cancelled", "Stopped by user.")
            report("Step 5/5: Sending message...")
            val sent = a11y.clickByText("Send") || a11y.clickByText("भेजें")
            if (canOverlay) JarvisOverlayService.stop(context)
            return if (sent) {
                AutomationResult(true, "Completed", "Sent \"$cleanMsg\" to $cleanContact on $cleanApp.")
            } else {
                AutomationResult(true, "HandedOff", "Typed \"$cleanMsg\" for $cleanContact. Tap Send to finish.")
            }
        } else {
            _pendingSend.value = PendingSendConfirmation(cleanApp, cleanContact, cleanMsg, confirmClickText = "Send")
            report("Step 5/5: Ready to send \"$cleanMsg\" to $cleanContact", showConfirm = true)
            return AutomationResult(
                ok = true,
                status = "PendingConfirm",
                summary = "Prepared \"$cleanMsg\" for $cleanContact on $cleanApp. Tap Confirm Send before sending."
            )
        }
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 40
    }
}
