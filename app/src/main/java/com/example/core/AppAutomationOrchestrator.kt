package com.example.core

import android.content.Context
import android.provider.Settings
import com.example.service.JarvisAccessibilityService
import com.example.service.JarvisOverlayService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

data class PendingSendConfirmation(
    val appLabel: String,
    val contactName: String,
    val messageText: String
)

data class AutomationResult(
    val ok: Boolean,
    val status: String, // "Completed", "PendingConfirm", "HandedOff", "Blocked", "Cancelled", "Error"
    val summary: String
)

/**
 * Multi-step UI automation orchestrator backed by JarvisAccessibilityService.
 * Executes open app -> search contact -> open chat -> type message -> pause for 1-tap confirmation
 * before Send (unless autoSendMessages is ON).
 */
class AppAutomationOrchestrator(
    private val context: Context,
    private val deviceController: NativeDeviceController
) {
    private val cancelled = AtomicBoolean(false)

    private val _pendingSend = MutableStateFlow<PendingSendConfirmation?>(null)
    val pendingSend: StateFlow<PendingSendConfirmation?> = _pendingSend.asStateFlow()

    private val _stepStatus = MutableStateFlow<String?>(null)
    val stepStatus: StateFlow<String?> = _stepStatus.asStateFlow()

    fun cancelActiveFlow() {
        cancelled.set(true)
        _pendingSend.value = null
        _stepStatus.value = "Automation stopped."
        JarvisOverlayService.stop(context)
    }

    fun confirmPendingSend(): AutomationResult {
        val pending = _pendingSend.value
            ?: return AutomationResult(false, "Error", "No pending message awaiting confirmation.")
        _pendingSend.value = null
        val a11y = JarvisAccessibilityService.instance
            ?: return AutomationResult(false, "Blocked", "Accessibility Service is off. Enable it in Permission Control Center or tap Send manually.")
        val sent = a11y.clickByText("Send") || a11y.clickByText("भेजें")
        JarvisOverlayService.stop(context)
        return if (sent) {
            AutomationResult(true, "Completed", "Sent \"${pending.messageText}\" to ${pending.contactName} on ${pending.appLabel}.")
        } else {
            AutomationResult(false, "HandedOff", "Message typed for ${pending.contactName}; tap Send on screen.")
        }
    }

    fun dismissPendingSend() {
        _pendingSend.value = null
        _stepStatus.value = null
        JarvisOverlayService.stop(context)
    }

    suspend fun runSendMessageFlow(
        appQuery: String,
        contactName: String,
        messageText: String,
        autoSend: Boolean,
        showOverlay: Boolean
    ): AutomationResult {
        cancelled.set(false)
        _pendingSend.value = null
        val cleanApp = MultilingualNlu.normalizeAppQuery(appQuery)
        val cleanContact = contactName.trim()
        val cleanMsg = messageText.trim()

        if (cleanContact.isEmpty() || cleanMsg.isEmpty()) {
            return AutomationResult(false, "Error", "Need both contact name and message text.")
        }

        val canOverlay = showOverlay && Settings.canDrawOverlays(context)
        if (canOverlay) {
            JarvisOverlayService.onStopRequested = { cancelActiveFlow() }
            JarvisOverlayService.onConfirmRequested = { confirmPendingSend() }
        }

        fun report(step: String, showConfirm: Boolean = false) {
            _stepStatus.value = step
            if (canOverlay) {
                JarvisOverlayService.updateStatus(context, step, showConfirm)
            }
        }

        // Step 1: Launch target app
        report("Step 1/5: Opening $cleanApp...")
        val launch = deviceController.findAndLaunchApp(cleanApp)
        if (launch.status == "Error") {
            if (canOverlay) JarvisOverlayService.stop(context)
            return AutomationResult(false, "Error", launch.message)
        }
        if (cancelled.get()) return AutomationResult(false, "Cancelled", "Stopped by user.")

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

        // Step 2: Search contact
        delay(1200)
        if (cancelled.get()) return AutomationResult(false, "Cancelled", "Stopped by user.")
        report("Step 2/5: Searching $cleanContact...")
        val clickedSearch = a11y.clickByText("Search") || a11y.clickByText("Ask Meta AI or Search") || a11y.clickByText("खोजें")
        delay(500)
        if (!clickedSearch) {
            // Try typing directly if search input is already visible
            a11y.typeText(cleanContact, targetHint = "search")
        } else {
            a11y.typeText(cleanContact, targetHint = "search") || a11y.typeText(cleanContact)
        }

        // Step 3: Open matching chat
        delay(1100)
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
        delay(900)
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
            _pendingSend.value = PendingSendConfirmation(cleanApp, cleanContact, cleanMsg)
            report("Step 5/5: Ready to send \"$cleanMsg\" to $cleanContact", showConfirm = true)
            return AutomationResult(
                ok = true,
                status = "PendingConfirm",
                summary = "Prepared \"$cleanMsg\" for $cleanContact on $cleanApp. Tap Confirm Send before sending."
            )
        }
    }
}
