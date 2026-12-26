package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AddComment
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.PendingLaunchAction
import com.example.data.db.ChatMessageEntity
import com.example.ui.PendingAttachment
import com.example.ui.components.HudIconButton
import com.example.ui.components.MarkdownText
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.PreservedPendingRequest

@Composable
fun ChatScreen(
    messages: List<ChatMessageEntity>,
    sessionState: SessionVisualState,
    partialTranscript: String,
    speechError: String? = null,
    voiceFallbackBanner: String? = null,
    voiceModelVerified: Boolean = false,
    streamingPreview: String,
    isGenerating: Boolean,
    isLocalOnly: Boolean,
    isTruncated: Boolean,
    isMuted: Boolean,
    isSpeakerOn: Boolean,
    pendingLaunch: PendingLaunchAction?,
    pendingSend: com.example.core.PendingSendConfirmation? = null,
    pendingCall: com.example.core.PendingCallConfirmation? = null,
    aiCallState: com.example.core.AiCallState = com.example.core.AiCallState.IDLE,
    activeCallLabel: String = "",
    isCallAiMuted: Boolean = false,
    pendingAttachment: PendingAttachment?,
    onSend: (String) -> Unit,
    onToggleVoice: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onPauseSession: () -> Unit,
    onEndSession: () -> Unit,
    onContinuePendingLaunch: () -> Unit,
    onDismissPendingLaunch: () -> Unit,
    onConfirmPendingSend: () -> Unit = {},
    onDismissPendingSend: () -> Unit = {},
    onConfirmPendingCall: () -> Unit = {},
    onDismissPendingCall: () -> Unit = {},
    onToggleCallAiMute: () -> Unit = {},
    onTakeOverCall: () -> Unit = {},
    onEndActiveCall: () -> Unit = {},
    onContinueTruncated: () -> Unit,
    onDisableLocalOnly: () -> Unit,
    onAutoVerifyVoiceModel: () -> Unit = {},
    onDismissVoiceFallback: () -> Unit = {},
    onOpenProviders: () -> Unit,
    onNewChat: () -> Unit,
    onOpenHistory: () -> Unit,
    onAttachPicked: (PendingAttachment?) -> Unit,
    resolveName: (Uri) -> String,
    preservedRequest: PreservedPendingRequest? = null,
    onRetryPreservedRequest: () -> Unit = {},
    onDismissPreservedRequest: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val context = LocalContext.current

    val docLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
            onAttachPicked(PendingAttachment(resolveName(uri), uri.toString(), mime))
        }
    }

    val isAtBottom by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()?.index ?: 0
            layout.totalItemsCount <= 1 || lastVisible >= layout.totalItemsCount - 2
        }
    }
    var lastMessageCount by remember { mutableIntStateOf(0) }

    // Scroll ONLY on new message addition (not every recomposition) and never fight user scroll
    LaunchedEffect(messages.size) {
        if (messages.size > lastMessageCount && (isAtBottom || lastMessageCount == 0)) {
            val total = messages.size + if (streamingPreview.isNotBlank() || isGenerating) 1 else 0
            if (total > 0) {
                listState.scrollToItem(total - 1)
            }
        }
        lastMessageCount = messages.size
    }

    LaunchedEffect(isGenerating) {
        if (isGenerating && isAtBottom) {
            val total = messages.size + 1
            if (total > 0) {
                listState.scrollToItem(total - 1)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(start = 6.dp)) {
                Text("Chat", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Text(
                    "Shared thread • Text, Voice & Vision",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            }
            HudIconButton(Icons.Outlined.History, "Recent chats", onOpenHistory, testTag = "chat_history_btn")
            HudIconButton(Icons.Rounded.AddComment, "New chat", onNewChat, testTag = "chat_new_btn")
        }

        // Live Session Bar when active (Mute, Speaker, Pause, End)
        AnimatedVisibility(visible = sessionState != SessionVisualState.IDLE && sessionState != SessionVisualState.ENDED) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        label = sessionState.statusPill,
                        dotColor = when (sessionState) {
                            SessionVisualState.ERROR -> colors.error
                            SessionVisualState.SPEAKING -> colors.success
                            SessionVisualState.THINKING, SessionVisualState.EXECUTING, SessionVisualState.UNDERSTANDING -> colors.warning
                            else -> colors.accent
                        }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = when {
                            sessionState == SessionVisualState.ERROR -> speechError?.ifBlank { "Voice stopped due to an error. Tap Mic to retry." }
                                ?: "Voice stopped due to an error. Tap Mic to retry."
                            partialTranscript.isNotBlank() -> partialTranscript
                            else -> "Active voice session"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (sessionState == SessionVisualState.ERROR) colors.error else colors.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_mute_btn")
                            .clickable(onClick = onToggleMute),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                            if (isMuted) "Unmute microphone" else "Mute microphone",
                            tint = if (isMuted) colors.warning else colors.textPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_speaker_btn")
                            .clickable(onClick = onToggleSpeaker),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (isSpeakerOn) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                            if (isSpeakerOn) "Speakerphone on" else "Speakerphone off",
                            tint = if (isSpeakerOn) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_pause_btn")
                            .clickable(onClick = onPauseSession),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Pause, "Pause session", tint = colors.warning, modifier = Modifier.size(20.dp))
                    }
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("chat_end_btn")
                            .clickable(onClick = onEndSession),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Stop, "End session", tint = colors.error, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }

        // Android 12+ background launch continuation banner
        AnimatedVisibility(visible = pendingLaunch != null) {
            pendingLaunch?.let { pending ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.warning.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Pending App Launch: ${pending.label}",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.warning
                        )
                        Text(
                            pending.reason,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = onContinuePendingLaunch,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Open", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = onDismissPendingLaunch) {
                        Text("Dismiss", color = colors.textSecondary, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Pending automated send safety confirmation banner
        AnimatedVisibility(visible = pendingSend != null) {
            pendingSend?.let { ps ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.accent.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Confirm Send (${ps.appLabel})",
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.accent
                        )
                        Text(
                            "To ${ps.contactName}: \"${ps.messageText}\"",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = onConfirmPendingSend,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("chat_confirm_send_btn")
                    ) {
                        Text("Send", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = onDismissPendingSend) {
                        Text("Cancel", color = colors.textSecondary, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // 1-tap Confirm Call prompt for AI Call Assistant (Speakerphone AI Call Mode)
        AnimatedVisibility(visible = pendingCall != null) {
            pendingCall?.let { pc ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.accent.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .testTag("chat_confirm_call_card"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "Confirm Call • Speakerphone AI Call Mode",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.accent,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "To ${pc.contactName} (${pc.phoneNumber})\nGoal: \"${pc.instruction}\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textPrimary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onConfirmPendingCall,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("chat_confirm_call_btn")
                        ) {
                            Text("Confirm Call", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                        TextButton(onClick = onDismissPendingCall) {
                            Text("Cancel", color = colors.textSecondary, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Active Speakerphone AI Call Mode live HUD controls
        AnimatedVisibility(
            visible = aiCallState == com.example.core.AiCallState.DIALING ||
                aiCallState == com.example.core.AiCallState.ACTIVE_SPEAKERPHONE ||
                aiCallState == com.example.core.AiCallState.USER_TOOK_OVER ||
                aiCallState == com.example.core.AiCallState.SUMMARIZING
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.success.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .testTag("chat_active_call_hud"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "${aiCallState.label}${if (activeCallLabel.isNotBlank()) " • $activeCallLabel" else ""}",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.success,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onToggleCallAiMute,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).testTag("call_mute_ai_btn")
                    ) {
                        Text(if (isCallAiMuted) "Unmute AI" else "Mute AI", maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onTakeOverCall,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).testTag("call_take_over_btn")
                    ) {
                        Text("Take Over", maxLines = 1, softWrap = false)
                    }
                    Button(
                        onClick = onEndActiveCall,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f).testTag("call_end_btn")
                    ) {
                        Text("End Call", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Voice API Fallback Banner (Tier B) — hides immediately once voice model is verified
        AnimatedVisibility(visible = !voiceFallbackBanner.isNullOrBlank() && !voiceModelVerified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.raised)
                    .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    voiceFallbackBanner.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textPrimary
                )
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Button(
                        onClick = onAutoVerifyVoiceModel,
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("chat_auto_verify_voice_btn")
                    ) {
                        Text("Auto-Verify Voice Model", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                    OutlinedButton(
                        onClick = onOpenProviders,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                    }
                    TextButton(onClick = onDismissVoiceFallback) {
                        Text("Dismiss", color = colors.textSecondary, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        // Local Only warning banner
        AnimatedVisibility(visible = isLocalOnly) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.raised)
                    .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Local Only Mode Active",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "External AI endpoints are blocked until turned off.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onDisableLocalOnly,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.testTag("chat_turn_off_local_only_btn")
                ) {
                    Text(
                        "Turn Off Local Only",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Messages list
        if (messages.isEmpty() && !isGenerating && streamingPreview.isBlank()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "Ready for instructions",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.textPrimary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "Try English, Hindi, Hinglish, or Bhojpuri.\nExamples: \"Open YouTube\", \"YouTube mat kholo\", \"Torch on\", \"24 * 15\", or configure your API key in Settings → AI Providers.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(messages, key = { it.id }, contentType = { it.role }) { msg ->
                    val isLastAssistant = msg.role == "assistant" && msg.id == messages.lastOrNull()?.id
                    ChatBubble(
                        message = msg,
                        isTruncated = isLastAssistant && (isTruncated || msg.executionStatus == "Truncated"),
                        onContinueTruncated = onContinueTruncated,
                        onDisableLocalOnly = onDisableLocalOnly,
                        onOpenProviders = onOpenProviders
                    )
                }
                if (streamingPreview.isNotBlank()) {
                    item(key = "streaming_preview", contentType = { "assistant" }) {
                        ChatBubble(
                            message = ChatMessageEntity(
                                id = "streaming",
                                threadId = "streaming",
                                role = "assistant",
                                content = streamingPreview,
                                toolName = "Streaming",
                                executionStatus = "Thinking"
                            ),
                            isTruncated = false,
                            onContinueTruncated = {},
                            onDisableLocalOnly = onDisableLocalOnly,
                            onOpenProviders = onOpenProviders
                        )
                    }
                } else if (isGenerating) {
                    item(key = "thinking_indicator", contentType = { "assistant" }) {
                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            Row(
                                modifier = Modifier
                                    .widthIn(max = 260.dp)
                                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 4.dp, bottomEnd = 16.dp))
                                    .background(colors.surface)
                                    .border(1.dp, colors.accent.copy(alpha = 0.45f), RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 4.dp, bottomEnd = 16.dp))
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = colors.accent,
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = "Thinking...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.accent,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }

        // Preserved failed request recovery banner (1-tap retry without losing user prompt)
        AnimatedVisibility(visible = preservedRequest != null) {
            preservedRequest?.let { req ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("chat_preserved_request_banner"),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Preserved Request: \"${req.userText}\"",
                                style = MaterialTheme.typography.labelLarge,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = req.failureReason,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.warning,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("chat_dismiss_preserved_btn")
                                .clickable(onClick = onDismissPreservedRequest),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Dismiss preserved request",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onRetryPreservedRequest,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("chat_retry_preserved_btn")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Retry", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = onOpenProviders,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("chat_preserved_providers_btn")
                        ) {
                            Text("AI Providers", color = colors.accent, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Pending attachment chip
        AnimatedVisibility(visible = pendingAttachment != null) {
            pendingAttachment?.let { att ->
                Row(
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(colors.raised)
                        .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(50))
                        .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(att.label, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onAttachPicked(null) }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Close, "Remove attachment", tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }

        // Composer bar
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            shape = RoundedCornerShape(16.dp),
            color = colors.surface,
            border = BorderStroke(1.dp, colors.border)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .clickable { docLauncher.launch(arrayOf("*/*")) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Add, "Attach file", tint = colors.textPrimary, modifier = Modifier.size(22.dp))
                }

                Box(modifier = Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                    if (input.isEmpty()) {
                        Text("Message JARVIS...", style = MaterialTheme.typography.bodyLarge, color = colors.textSecondary)
                    }
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.textPrimary),
                        cursorBrush = SolidColor(colors.accent),
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (input.isNotBlank() || pendingAttachment != null) {
                                onSend(input)
                                input = ""
                            }
                        }),
                        modifier = Modifier.fillMaxWidth().testTag("chat_input")
                    )
                }

                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .size(48.dp)
                        .testTag("chat_voice_or_send")
                        .clickable {
                            if (input.isNotBlank() || pendingAttachment != null) {
                                onSend(input)
                                input = ""
                            } else {
                                onToggleVoice()
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(if (input.isNotBlank() || pendingAttachment != null) colors.accent else colors.raised)
                            .border(1.dp, if (sessionState == SessionVisualState.LISTENING) colors.accent else colors.border, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (input.isNotBlank() || pendingAttachment != null) {
                            Icon(Icons.AutoMirrored.Rounded.Send, "Send", tint = colors.background, modifier = Modifier.size(18.dp))
                        } else {
                            Icon(
                                Icons.Rounded.Mic,
                                "Voice input",
                                tint = if (sessionState == SessionVisualState.LISTENING) colors.accent else colors.textPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatBubble(
    message: ChatMessageEntity,
    isTruncated: Boolean,
    onContinueTruncated: () -> Unit,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit
) {
    val colors = JarvisTheme.colors
    val isUser = message.role == "user"
    val isCallSummary = !isUser && message.toolName == "AI Call Summary"
    val alignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
    val bubbleBg = when {
        isUser -> colors.accent.copy(alpha = 0.16f)
        isCallSummary -> colors.raised
        else -> colors.surface
    }
    val borderColor = when {
        isUser -> colors.accent.copy(alpha = 0.5f)
        isCallSummary -> colors.success.copy(alpha = 0.7f)
        else -> colors.border
    }
    val showContinue = !isUser && (isTruncated || message.executionStatus == "Truncated")
    val showLocalOnlyFix = !isUser &&
        (message.executionStatus == "Blocked" || message.executionStatus == "Error") &&
        (message.content.contains("Local Only", ignoreCase = true) || message.toolName == "Local Policy")
    val showProvidersFix = !isUser &&
        (message.executionStatus == "Error" || message.executionStatus == "Blocked") &&
        (message.content.contains("AI Providers", ignoreCase = true) ||
            message.content.contains("No AI provider", ignoreCase = true) ||
            message.content.contains("API key", ignoreCase = true) ||
            message.content.contains("401") ||
            message.content.contains("403"))

    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = alignment) {
        Column(
            modifier = Modifier
                .widthIn(max = 310.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (isUser) 16.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 16.dp
                    )
                )
                .background(bubbleBg)
                .border(
                    1.dp,
                    borderColor,
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (isUser) 16.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 16.dp
                    )
                )
                .padding(12.dp)
        ) {
            if (!isUser && (message.toolName != null || message.executionStatus != null)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(bottom = 6.dp)
                ) {
                    message.toolName?.let { tool ->
                        Text(
                            text = tool,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    message.executionStatus?.let { st ->
                        val stColor = when (st) {
                            "Completed" -> colors.success
                            "Dispatched", "HandedOff", "Thinking" -> colors.accent
                            "Blocked", "PendingLaunch", "NeedsChoice", "Truncated" -> colors.warning
                            else -> colors.error
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(stColor.copy(alpha = 0.16f))
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = st,
                                style = MaterialTheme.typography.labelSmall,
                                color = stColor,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
            if (isUser) {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textPrimary
                )
            } else {
                MarkdownText(
                    markdown = message.content,
                    color = colors.textPrimary
                )
            }
            if (showContinue) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onContinueTruncated,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("chat_continue_btn")
                ) {
                    Text(
                        "Continue",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.accent,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
            if (showLocalOnlyFix || showProvidersFix) {
                Spacer(modifier = Modifier.height(8.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (showLocalOnlyFix) {
                        Button(
                            onClick = onDisableLocalOnly,
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                "Turn Off Local Only",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (showProvidersFix) {
                        OutlinedButton(
                            onClick = onOpenProviders,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                "Open AI Providers",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.accent,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            if (message.attachmentLabel != null || message.sourceMode != "TEXT" || message.citation != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (message.sourceMode != "TEXT") {
                        Text(message.sourceMode, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                    }
                    message.attachmentLabel?.let {
                        Text("📎 $it", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    message.citation?.let {
                        Text("Source: $it", style = MaterialTheme.typography.labelSmall, color = colors.success, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
