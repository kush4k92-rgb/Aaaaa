package com.example.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.TelecomManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.data.db.ProviderProfileEntity
import com.example.service.JarvisOverlayService
import com.example.service.JarvisSessionService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

enum class AiCallState(val label: String) {
    IDLE("Idle"),
    AWAITING_CONFIRM("Confirm Call"),
    DIALING("Dialing..."),
    ACTIVE_SPEAKERPHONE("AI Call Active • Speakerphone Mode"),
    USER_TOOK_OVER("User Call Active • AI Paused"),
    SUMMARIZING("Generating Call Summary...")
}

data class PendingCallConfirmation(
    val contactName: String,
    val phoneNumber: String,
    val instruction: String,
    val rawCommand: String
)

data class CallTurn(
    val speaker: String, // "JARVIS" or "CALLER"
    val text: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class CallSummaryPayload(
    val contactName: String,
    val phoneNumber: String,
    val durationSec: Long,
    val instruction: String,
    val turns: List<CallTurn>,
    val formattedMarkdown: String
)

/**
 * Manages Speakerphone AI Call Mode (Android OS blocks third-party cellular uplink injection,
 * so the call uses Speakerphone + AcousticEchoCanceler + user's configured AI Live Voice API).
 */
class AiCallAssistantManager(
    private val context: Context,
    private val deviceController: NativeDeviceController,
    private val speechController: SpeechSessionController
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val telephonyManager = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

    private val _pendingCall = MutableStateFlow<PendingCallConfirmation?>(null)
    val pendingCall: StateFlow<PendingCallConfirmation?> = _pendingCall.asStateFlow()

    private val _callState = MutableStateFlow(AiCallState.IDLE)
    val callState: StateFlow<AiCallState> = _callState.asStateFlow()

    private val _activeContactLabel = MutableStateFlow("")
    val activeContactLabel: StateFlow<String> = _activeContactLabel.asStateFlow()

    private val _isAiMuted = MutableStateFlow(false)
    val isAiMuted: StateFlow<Boolean> = _isAiMuted.asStateFlow()

    private val _callTranscript = MutableStateFlow<List<CallTurn>>(emptyList())
    val callTranscript: StateFlow<List<CallTurn>> = _callTranscript.asStateFlow()

    private var activeCallContext: PendingCallConfirmation? = null
    private var callStartedAtMs: Long = 0L
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerState: Boolean = false
    private var activeVoiceProvider: ProviderProfileEntity? = null
    private var activeVoiceApiKey: String? = null
    private var activeVoiceId: String = ""

    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    var onCallEndedWithSummary: ((CallSummaryPayload) -> Unit)? = null

    fun stageCallRequest(
        contactName: String,
        instruction: String,
        rawCommand: String
    ): Pair<Boolean, String> {
        val resolved = if (contactName.any { it.isDigit() } && contactName.count { it.isDigit() } >= 5) {
            contactName to contactName
        } else {
            deviceController.lookupContactNumber(contactName)
        }
        if (resolved == null) {
            return false to "Could not find \"$contactName\" in Contacts. Grant Contacts permission in Permission Control Center or say the phone number."
        }
        val number = resolved.second.replace(" ", "").trim()
        val req = PendingCallConfirmation(
            contactName = resolved.first,
            phoneNumber = number,
            instruction = instruction.trim(),
            rawCommand = rawCommand.trim()
        )
        _pendingCall.value = req
        _callState.value = AiCallState.AWAITING_CONFIRM
        return true to "Ready to call **${req.contactName}** ($number) in **Speakerphone AI Call Mode**.\nGoal: _\"${req.instruction}\"_\nTap **Confirm Call** to start."
    }

    fun dismissPendingCall() {
        _pendingCall.value = null
        if (_callState.value == AiCallState.AWAITING_CONFIRM) {
            _callState.value = AiCallState.IDLE
        }
    }

    fun confirmAndStartCall(
        provider: ProviderProfileEntity?,
        apiKey: String?,
        voiceId: String
    ): ActionOutcome {
        val req = _pendingCall.value ?: return ActionOutcome("Error", "No pending AI call confirmation.")
        _pendingCall.value = null
        activeCallContext = req
        activeVoiceProvider = provider
        activeVoiceApiKey = apiKey
        activeVoiceId = voiceId
        _activeContactLabel.value = "${req.contactName} (${req.phoneNumber})"
        _callTranscript.value = emptyList()
        _isAiMuted.value = false
        _callState.value = AiCallState.DIALING
        callStartedAtMs = 0L

        registerCallStateObserver()
        wireOverlayCallbacks()

        val hasCallPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL

        return runCatching {
            val intent = Intent(action, Uri.parse("tel:${req.phoneNumber}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            JarvisOverlayService.updateCallHud(
                context = context,
                status = "AI Call • Dialing ${req.contactName}\nSpeakerphone AI Call Mode",
                isMuted = false
            )
            ActionOutcome(
                if (hasCallPerm) "Dispatched" else "HandedOff",
                if (hasCallPerm) {
                    "Dialing ${req.contactName} in Speakerphone AI Call Mode. JARVIS will join on connect."
                } else {
                    "Opened Dialer for ${req.contactName}. Grant CALL_PHONE for direct calling."
                },
                req.phoneNumber
            )
        }.getOrElse { e ->
            cleanupCallState()
            ActionOutcome("Error", "Could not place call: ${e.localizedMessage}")
        }
    }

    /**
     * Called from either TelephonyCallback/PhoneStateListener or JarvisCallStateReceiver.
     */
    fun onTelephonyStateChanged(stateStr: String) {
        val req = activeCallContext ?: return
        when (stateStr.uppercase(Locale.ROOT)) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                if (_callState.value == AiCallState.DIALING) {
                    JarvisOverlayService.updateCallHud(
                        context = context,
                        status = "AI Call • Ringing ${req.contactName}\nSpeakerphone AI Call Mode",
                        isMuted = _isAiMuted.value
                    )
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (_callState.value == AiCallState.ACTIVE_SPEAKERPHONE || _callState.value == AiCallState.USER_TOOK_OVER) {
                    return
                }
                callStartedAtMs = System.currentTimeMillis()
                enableSpeakerphoneRouting()
                _callState.value = AiCallState.ACTIVE_SPEAKERPHONE
                JarvisSessionService.startVoiceSession(
                    context,
                    "Speakerphone AI Call Active • ${req.contactName}"
                )
                JarvisOverlayService.updateCallHud(
                    context = context,
                    status = "AI Call Active • ${req.contactName}\nSpeakerphone AI Call Mode",
                    isMuted = false
                )
                val systemPrompt = buildCallSystemPrompt(req.contactName, req.instruction)
                val startedLive = speechController.startLiveVoiceSession(
                    provider = activeVoiceProvider,
                    apiKey = activeVoiceApiKey,
                    voiceId = activeVoiceId,
                    systemInstruction = systemPrompt
                )
                if (!startedLive) {
                    appendTranscript(
                        "JARVIS",
                        "Speakerphone AI Call Mode active, but Live Audio model is not connected. Goal was: ${req.instruction}"
                    )
                } else {
                    appendTranscript("JARVIS", "Joined call in Speakerphone AI Call Mode for goal: ${req.instruction}")
                }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (_callState.value == AiCallState.IDLE || _callState.value == AiCallState.AWAITING_CONFIRM) return
                val durationSec = if (callStartedAtMs > 0L) {
                    ((System.currentTimeMillis() - callStartedAtMs) / 1000L).coerceAtLeast(0L)
                } else 0L
                val turnsSnapshot = _callTranscript.value.toList()
                val latestPartial = speechController.partialTranscript.value.trim()
                val finalTurns = if (latestPartial.isNotBlank() && turnsSnapshot.none { it.text == latestPartial }) {
                    turnsSnapshot + CallTurn("CALLER", latestPartial)
                } else turnsSnapshot

                _callState.value = AiCallState.SUMMARIZING
                stopAiAudioAndRestoreRouting()
                JarvisOverlayService.stop(context)

                val summaryMd = buildStructuredCallSummary(
                    contactName = req.contactName,
                    durationSec = durationSec,
                    instruction = req.instruction,
                    turns = finalTurns
                )
                val payload = CallSummaryPayload(
                    contactName = req.contactName,
                    phoneNumber = req.phoneNumber,
                    durationSec = durationSec,
                    instruction = req.instruction,
                    turns = finalTurns,
                    formattedMarkdown = summaryMd
                )
                cleanupCallState()
                onCallEndedWithSummary?.invoke(payload)
            }
        }
    }

    fun appendTranscript(speaker: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        _callTranscript.value = _callTranscript.value + CallTurn(speaker, clean)
    }

    fun toggleMuteAi() {
        val next = !_isAiMuted.value
        _isAiMuted.value = next
        if (next) {
            speechController.pauseSession()
        } else if (_callState.value == AiCallState.ACTIVE_SPEAKERPHONE) {
            val req = activeCallContext ?: return
            speechController.startLiveVoiceSession(
                provider = activeVoiceProvider,
                apiKey = activeVoiceApiKey,
                voiceId = activeVoiceId,
                systemInstruction = buildCallSystemPrompt(req.contactName, req.instruction)
            )
        }
        val label = activeCallContext?.contactName ?: "Call"
        JarvisOverlayService.updateCallHud(
            context = context,
            status = if (next) "AI Muted • $label\nSpeakerphone AI Call Mode" else "AI Call Active • $label\nSpeakerphone AI Call Mode",
            isMuted = next
        )
    }

    fun takeOverCall() {
        _isAiMuted.value = true
        _callState.value = AiCallState.USER_TOOK_OVER
        speechController.stopLiveVoiceSession()
        speechController.stopSpeaking()
        val label = activeCallContext?.contactName ?: "Call"
        JarvisOverlayService.updateCallHud(
            context = context,
            status = "You took over • $label\nAI Paused",
            isMuted = true
        )
    }

    @Suppress("DEPRECATION")
    fun endCall() {
        val req = activeCallContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val canEndCall = ContextCompat.checkSelfPermission(
                context, Manifest.permission.ANSWER_PHONE_CALLS
            ) == PackageManager.PERMISSION_GRANTED
            if (canEndCall) {
                try {
                    val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
                    tm?.endCall()
                } catch (_: SecurityException) {
                    // Gracefully fall back to ending the AI Speakerphone session below
                }
            }
        }
        if (req != null && _callState.value != AiCallState.IDLE) {
            onTelephonyStateChanged(TelephonyManager.EXTRA_STATE_IDLE)
        } else {
            stopAiAudioAndRestoreRouting()
            JarvisOverlayService.stop(context)
            cleanupCallState()
        }
    }

    @Suppress("DEPRECATION")
    private fun enableSpeakerphoneRouting() {
        runCatching {
            previousAudioMode = audioManager.mode
            previousSpeakerState = audioManager.isSpeakerphoneOn
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = true
        }
    }

    @Suppress("DEPRECATION")
    private fun stopAiAudioAndRestoreRouting() {
        speechController.stopLiveVoiceSession()
        speechController.endSession(stopService = true)
        runCatching {
            audioManager.isSpeakerphoneOn = previousSpeakerState
            audioManager.mode = previousAudioMode
        }
    }

    private fun cleanupCallState() {
        unregisterCallStateObserver()
        activeCallContext = null
        activeVoiceProvider = null
        activeVoiceApiKey = null
        callStartedAtMs = 0L
        _activeContactLabel.value = ""
        _isAiMuted.value = false
        _callState.value = AiCallState.IDLE
        JarvisOverlayService.onMuteAiRequested = null
        JarvisOverlayService.onTakeOverCallRequested = null
        JarvisOverlayService.onEndCallRequested = null
    }

    private fun wireOverlayCallbacks() {
        JarvisOverlayService.onMuteAiRequested = { mainHandler.post { toggleMuteAi() } }
        JarvisOverlayService.onTakeOverCallRequested = { mainHandler.post { takeOverCall() } }
        JarvisOverlayService.onEndCallRequested = { mainHandler.post { endCall() } }
    }

    @SuppressLint("MissingPermission")
    private fun registerCallStateObserver() {
        val tm = telephonyManager ?: return
        val hasPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return

        unregisterCallStateObserver()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    val str = when (state) {
                        TelephonyManager.CALL_STATE_RINGING -> TelephonyManager.EXTRA_STATE_RINGING
                        TelephonyManager.CALL_STATE_OFFHOOK -> TelephonyManager.EXTRA_STATE_OFFHOOK
                        else -> TelephonyManager.EXTRA_STATE_IDLE
                    }
                    mainHandler.post { onTelephonyStateChanged(str) }
                }
            }
            telephonyCallback = cb
            runCatching { tm.registerTelephonyCallback(context.mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    val str = when (state) {
                        TelephonyManager.CALL_STATE_RINGING -> TelephonyManager.EXTRA_STATE_RINGING
                        TelephonyManager.CALL_STATE_OFFHOOK -> TelephonyManager.EXTRA_STATE_OFFHOOK
                        else -> TelephonyManager.EXTRA_STATE_IDLE
                    }
                    mainHandler.post { onTelephonyStateChanged(str) }
                }
            }
            legacyListener = listener
            @Suppress("DEPRECATION")
            runCatching { tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE) }
        }
    }

    private fun unregisterCallStateObserver() {
        val tm = telephonyManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                runCatching { tm.unregisterTelephonyCallback(cb) }
            }
            telephonyCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let { l ->
                runCatching { tm.listen(l, PhoneStateListener.LISTEN_NONE) }
            }
            legacyListener = null
        }
    }

    companion object {
        fun buildCallSystemPrompt(contactName: String, instruction: String): String = """
You are JARVIS 2.0 speaking on a live phone call in Speakerphone AI Call Mode on behalf of the user.
Person on the call: $contactName
User's exact instruction/goal: $instruction
Rules:
- Greet politely in natural Hindi/Hinglish/English matching the caller's language.
- Briefly say you are calling as the user's assistant on their behalf.
- Clearly ask or deliver the exact goal above.
- Keep each turn short, polite, and human-like (1–2 sentences).
- Listen carefully to the caller's answer and confirm it clearly before saying goodbye.
""".trimIndent()

        fun formatDuration(durationSec: Long): String {
            val mins = durationSec / 60L
            val secs = durationSec % 60L
            return if (mins > 0L) "${mins}m ${secs}s" else "${secs}s"
        }

        fun buildStructuredCallSummary(
            contactName: String,
            durationSec: Long,
            instruction: String,
            turns: List<CallTurn>,
            aiSummaryOverride: String? = null
        ): String {
            if (!aiSummaryOverride.isNullOrBlank()) {
                return aiSummaryOverride.trim()
            }
            val callerLines = turns.filter { it.speaker.equals("CALLER", ignoreCase = true) }
                .joinToString("\n") { "- ${it.text}" }
                .ifBlank { "- No caller response captured via microphone." }
            val jarvisLines = turns.filter { it.speaker.equals("JARVIS", ignoreCase = true) }
                .joinToString("\n") { "- ${it.text}" }
                .ifBlank { "- No AI speech turns logged." }
            val nextStep = if (turns.any { it.speaker.equals("CALLER", ignoreCase = true) }) {
                "Review caller reply above and follow up if needed."
            } else {
                "Call completed — check with $contactName directly if no answer was captured."
            }
            return """
### AI Call Summary (Speakerphone AI Call Mode)
- **Contact & Duration:** $contactName • ${formatDuration(durationSec)}
- **Call ka Maqsad (Purpose):** $instruction
- **Saamne wale ne kya kaha (What they said):**
$callerLines
- **JARVIS ne kya kaha (What JARVIS replied):**
$jarvisLines
- **Final Result / Next Step:** $nextStep
""".trimIndent()
        }
    }
}
