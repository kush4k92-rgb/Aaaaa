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

/**
 * Universal multi-step UI automation orchestrator backed by JarvisAccessibilityService.
 * Runs Observe -> Plan -> Act -> Verify loops across ALL installed apps and browsers (up to 50 steps),
 * plus a fast deterministic message-send path when no LLM planner is needed or available.
 */
class AppAutomationOrchestrator(
    private val context: Context,
    private val deviceController: NativeDeviceController
) {
    private val cancelled = AtomicBoolean(false)
    private val runToken = AtomicLong(0L)

    private val _pendingSend = MutableStateFlow<PendingSendConfirmation?>(null)
    val pendingSend: StateFlow<PendingSendConfirmation?> = _pendingSend.asStateFlow()

    private val _stepStatus = MutableStateFlow<String?>(null)
    val stepStatus: StateFlow<String?> = _stepStatus.asStateFlow()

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
            JarvisSessionService.stopSession(context)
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

        // Step 0: Launch target app or URL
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

        val a11y = JarvisAccessibilityService.instance
        if (a11y == null) {
            return finishOverlayAndReturn(
                canOverlay,
                AutomationResult(
                    ok = true,
                    status = "HandedOff",
                    summary = "Opened $cleanApp. To run multi-step automation (\"$cleanGoal\"), enable JARVIS Accessibility Service in Permission Control Center."
                )
            )
        }

        val history = mutableListOf<String>()
        val recentSignatures = mutableListOf<String>()
        var lastCopiedText = ""
        val effectiveGoal = if (autoSend) "$cleanGoal (autoSend=true)" else "$cleanGoal (autoSend=false: ask_user_confirm before sending messages, payments, or deleting)"

        for (step in 1..maxSteps) {
            if (isAborted()) return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Cancelled", "Stopped by user."))

            report("Step $step/$maxSteps: Observing screen...")
            val screenJson = a11y.waitForScreenStable(
                timeoutMs = if (executionMode == ExecutionMode.FAST) 2600L else 4000L,
                pollMs = if (executionMode == ExecutionMode.FAST) 250L else 350L
            )
            if (isAborted()) return finishOverlayAndReturn(canOverlay, AutomationResult(false, "Cancelled", "Stopped by user."))

            // Respect FLAG_SECURE / banking / PIN / OTP screens
            if (a11y.isSecureScreenDetected()) {
                val reason = "Sensitive or protected banking/PIN screen detected. Automation paused for safety."
                _pendingSend.value = PendingSendConfirmation(cleanApp, cleanApp, cleanGoal, reason = reason, confirmClickText = "Continue")
                report(reason, showConfirm = true)
                return AutomationResult(ok = true, status = "PendingConfirm", summary = reason)
            }

            // Detect repeated identical screens -> auto-dismiss blocking popup or try alternative scroll
            val screenSig = computeScreenSignature(screenJson)
            val isStuckLoop = isLoopRepeated(recentSignatures, screenSig)
            recentSignatures.add(screenSig)
            if (isStuckLoop) {
                val dismissed = a11y.dismissBlockingPopup()
                if (dismissed != null) {
                    history.add("Step $step: auto_dismiss_popup(\"$dismissed\") -> ok")
                    report("Step $step/$maxSteps: Dismissed popup \"$dismissed\"")
                    delay(650)
                    continue
                } else {
                    history.add("Step $step: LOOP_WARNING - screen repeated identically; try scrolling, pressing back, or a different element index.")
                    a11y.scroll("down")
                    delay(500)
                }
            }

            val plan = planNextAction(effectiveGoal, screenJson, history)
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
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text").trim()
                    val clicked = (idx >= 0 && a11y.clickByIndex(idx)) || (txt.isNotEmpty() && a11y.clickByText(txt))
                    history.add("Step $step: click(index=$idx, text=$txt) -> ${if (clicked) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "type" -> {
                    val idx = if (plan.has("index") && !plan.isNull("index")) plan.optInt("index", -1) else -1
                    val txt = plan.optString("text")
                    val typed = if (idx >= 0) a11y.typeByIndex(idx, txt) else a11y.typeText(txt)
                    history.add("Step $step: type(index=$idx, text=\"${txt.take(40)}\") -> ${if (typed) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "scroll" -> {
                    val dir = plan.optString("direction").ifBlank { "down" }
                    val ok = a11y.scroll(dir)
                    history.add("Step $step: scroll($dir) -> ${if (ok) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "swipe" -> {
                    val dir = plan.optString("direction").ifBlank { "up" }
                    val ok = a11y.swipeDirection(dir)
                    history.add("Step $step: swipe($dir) -> ${if (ok) "ok" else "failed"}")
                    delay(stepDelayMs)
                }
                "scroll_until_found" -> {
                    val target = plan.optString("text").trim()
                    val dir = plan.optString("direction").ifBlank { "down" }
                    val found = a11y.scrollUntilFound(target, dir, maxSwipes = 8)
                    history.add("Step $step: scroll_until_found(\"$target\", $dir) -> ${if (found) "found" else "not_found"}")
                    delay(stepDelayMs)
                }
                "press_back" -> {
                    val ok = a11y.performGlobal("back")
                    history.add("Step $step: press_back -> $ok")
                    delay(600)
                }
                "press_home" -> {
                    val ok = a11y.performGlobal("home")
                    history.add("Step $step: press_home -> $ok")
                    delay(600)
                }
                "press_recents" -> {
                    val ok = a11y.performGlobal("recents")
                    history.add("Step $step: press_recents -> $ok")
                    delay(600)
                }
                "open_notifications" -> {
                    val ok = a11y.performGlobal("notifications")
                    history.add("Step $step: open_notifications -> $ok")
                    delay(600)
                }
                "press_enter" -> {
                    val ok = a11y.pressEnter()
                    history.add("Step $step: press_enter -> $ok")
                    delay(800)
                }
                "copy_text" -> {
                    val copied = a11y.copyFocusedText().orEmpty()
                    lastCopiedText = copied
                    history.add("Step $step: copy_text -> \"${copied.take(40)}\"")
                    delay(300)
                }
                "paste_text" -> {
                    val ok = a11y.pasteIntoFocused()
                    history.add("Step $step: paste_text (\"${lastCopiedText.take(20)}\") -> $ok")
                    delay(350)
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

    internal fun computeScreenSignature(screenJson: String): String {
        return "${screenJson.length}:${screenJson.take(180).hashCode()}:${screenJson.takeLast(80).hashCode()}"
    }

    internal fun isLoopRepeated(previousSignatures: List<String>, currentSignature: String): Boolean {
        if (previousSignatures.size < 2) return false
        return previousSignatures.takeLast(2).all { it == currentSignature }
    }

    private fun finishOverlayAndReturn(canOverlay: Boolean, result: AutomationResult): AutomationResult {
        if (canOverlay) JarvisOverlayService.stop(context)
        JarvisSessionService.stopSession(context)
        _stepStatus.value = result.summary
        return result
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
