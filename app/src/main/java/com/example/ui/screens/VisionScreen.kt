package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.HudIconButton
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.theme.JarvisTheme

/**
 * Live Vision screen using real CameraX PreviewView with point-of-use CAMERA permission,
 * optional numbered stable tracking chips overlay, OCR preference note, and voice/text Q&A
 * dispatched into the shared conversation thread.
 */
@Composable
fun VisionScreen(
    settings: JarvisSettings,
    sessionState: SessionVisualState,
    onAskVision: (question: String, contextNote: String) -> Unit,
    onToggleVoice: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    var useFrontCamera by remember { mutableStateOf(false) }
    var visionQuestion by remember { mutableStateOf("") }
    var selectedChip by remember { mutableStateOf("01 Frame") }

    val chips = listOf("01 Frame", "02 Text/OCR", "03 Object")

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Live Vision", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Text(
                    if (hasCameraPermission) "CameraX active • ${if (settings.ocrEnabled) "OCR ready" else "OCR paused"}" else "Camera permission requested on demand",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary
                )
            }
            if (hasCameraPermission) {
                HudIconButton(
                    icon = Icons.Rounded.Cameraswitch,
                    contentDescription = "Switch camera",
                    onClick = { useFrontCamera = !useFrontCamera },
                    testTag = "vision_switch_camera"
                )
            }
        }

        // CameraX Viewport or Point-of-Use Permission Request Card
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(colors.surface)
                .border(1.dp, colors.border, RoundedCornerShape(18.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (hasCameraPermission) {
                CameraXPreview(
                    useFront = useFrontCamera,
                    lifecycleOwner = lifecycleOwner,
                    modifier = Modifier.fillMaxSize()
                )

                // HUD Overlay
                if (settings.stableObjectChips) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        chips.forEach { chip ->
                            val selected = selectedChip == chip
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) colors.accent.copy(alpha = 0.25f) else Color.Black.copy(alpha = 0.55f))
                                    .border(1.dp, if (selected) colors.accent else Color.White.copy(alpha = 0.3f), RoundedCornerShape(50))
                                    .clickable { selectedChip = chip }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = chip,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (selected) colors.accent else Color.White,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp)
                ) {
                    StatusPill(
                        label = if (sessionState == SessionVisualState.LISTENING) "LISTENING" else "TARGET: $selectedChip",
                        dotColor = colors.accent
                    )
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(24.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(colors.accent.copy(alpha = 0.14f))
                            .border(1.dp, colors.accent.copy(alpha = 0.55f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Rounded.Visibility, "Live Vision", tint = colors.accent, modifier = Modifier.size(30.dp))
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text("Enable Camera for Live Vision", style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "JARVIS requests camera access only when you use Vision. Questions route through your own configured API provider.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = { cameraPermLauncher.launch(Manifest.permission.CAMERA) },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.testTag("vision_enable_camera_btn")
                    ) {
                        Text("Allow Camera", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Vision Q&A Input Bar
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(16.dp),
            color = colors.surface,
            border = BorderStroke(1.dp, colors.border)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = visionQuestion,
                    onValueChange = { visionQuestion = it },
                    placeholder = { Text("Ask about $selectedChip...", style = MaterialTheme.typography.bodyMedium) },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("vision_prompt_input")
                )
                Spacer(modifier = Modifier.width(8.dp))
                HudIconButton(
                    icon = Icons.Rounded.Mic,
                    contentDescription = "Ask by voice",
                    onClick = onToggleVoice,
                    highlighted = sessionState == SessionVisualState.LISTENING,
                    testTag = "vision_voice_btn"
                )
                Spacer(modifier = Modifier.width(4.dp))
                HudIconButton(
                    icon = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = "Send vision query",
                    highlighted = visionQuestion.isNotBlank(),
                    onClick = {
                        val q = visionQuestion.trim().ifEmpty { "Analyze what is visible under $selectedChip." }
                        onAskVision(q, "CameraX ${if (useFrontCamera) "Front" else "Rear"} • Chip=$selectedChip • OCR=${settings.ocrEnabled}")
                        visionQuestion = ""
                    },
                    testTag = "vision_send_btn"
                )
            }
        }
    }
}

@Composable
private fun CameraXPreview(
    useFront: Boolean,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val previewView = remember { PreviewView(context) }

    DisposableEffect(useFront) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val executor = ContextCompat.getMainExecutor(context)
        providerFuture.addListener({
            runCatching {
                val cameraProvider = providerFuture.get()
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview)
            }
        }, executor)

        onDispose {
            runCatching {
                if (providerFuture.isDone) providerFuture.get().unbindAll()
            }
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}
