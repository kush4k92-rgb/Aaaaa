package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import com.example.ui.components.MarkdownText
import com.example.ui.components.SessionVisualState
import com.example.ui.components.StatusPill
import com.example.ui.theme.JarvisTheme
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Live Vision screen using real CameraX PreviewView + ImageCapture.
 * Captures real JPEG frames, sends multimodal requests to the active AI provider,
 * and shows the answer as a translucent scrollable overlay directly on top of the camera feed
 * without navigating away to ChatScreen.
 */
@Composable
fun VisionScreen(
    settings: JarvisSettings,
    sessionState: SessionVisualState,
    onAskVision: (question: String, imageBytes: ByteArray?, onResult: (ok: Boolean, answer: String) -> Unit) -> Unit,
    onToggleVoice: () -> Unit,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val captureExecutor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { captureExecutor.shutdown() }
    }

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
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }

    var isAnalyzing by remember { mutableStateOf(false) }
    var lastQuestion by remember { mutableStateOf("") }
    var answerText by remember { mutableStateOf("") }
    var answerIsError by remember { mutableStateOf(false) }

    val chips = listOf("01 Frame", "02 Text/OCR", "03 Object")

    fun submitVisionCapture(promptOverride: String? = null) {
        if (isAnalyzing) return
        val defaultQ = when (selectedChip) {
            "02 Text/OCR" -> "Read any visible text in this image and summarize it briefly."
            "03 Object" -> "What is the main object in front of the camera and what is it used for?"
            else -> "What is in front of the camera and what is it used for?"
        }
        val q = (promptOverride ?: visionQuestion).trim().ifEmpty { defaultQ }
        visionQuestion = ""
        lastQuestion = q
        answerText = ""
        answerIsError = false

        val cap = imageCapture
        if (!hasCameraPermission || cap == null) {
            answerIsError = true
            answerText = "Enable camera permission first so JARVIS can capture a live frame."
            return
        }

        val mainExecutor = ContextCompat.getMainExecutor(context)
        isAnalyzing = true
        captureJpegBytes(
            imageCapture = cap,
            executor = captureExecutor,
            onCaptured = { bytes ->
                mainExecutor.execute {
                    onAskVision(q, bytes) { ok, reply ->
                        mainExecutor.execute {
                            isAnalyzing = false
                            answerIsError = !ok
                            answerText = reply
                        }
                    }
                }
            },
            onError = { errMsg ->
                mainExecutor.execute {
                    isAnalyzing = false
                    answerIsError = true
                    answerText = errMsg
                }
            }
        )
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
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Live Vision", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                Text(
                    if (hasCameraPermission) "CameraX active • Real frame analysis" else "Camera permission requested on demand",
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

        // CameraX Viewport with translucent answer overlay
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
                    onImageCaptureReady = { imageCapture = it },
                    modifier = Modifier.fillMaxSize()
                )

                // HUD Overlay Chips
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
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }

                // Status pill when no answer overlay is visible
                if (!isAnalyzing && answerText.isBlank()) {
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
                }

                // Translucent Bottom Answer Overlay (keeps user on VisionScreen)
                androidx.compose.animation.AnimatedVisibility(
                    visible = isAnalyzing || answerText.isNotBlank(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.background.copy(alpha = 0.88f),
                        border = BorderStroke(
                            1.dp,
                            if (answerIsError) colors.error.copy(alpha = 0.7f) else colors.accent.copy(alpha = 0.65f)
                        ),
                        modifier = Modifier.fillMaxWidth().testTag("vision_answer_overlay")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 260.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (isAnalyzing) "Analyzing frame..." else lastQuestion.take(64),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (answerIsError) colors.error else colors.accent,
                                    modifier = Modifier.weight(1f)
                                )
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(36.dp)
                                        .clickable {
                                            isAnalyzing = false
                                            answerText = ""
                                            answerIsError = false
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Close, "Dismiss answer", tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                                }
                            }

                            if (isAnalyzing) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        color = colors.accent,
                                        strokeWidth = 2.dp
                                    )
                                    Text(
                                        "Capturing & inspecting image with your AI provider...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary
                                    )
                                }
                            } else {
                                if (answerIsError) {
                                    Text(answerText, style = MaterialTheme.typography.bodySmall, color = colors.error)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (settings.localOnly || answerText.contains("Local Only", ignoreCase = true)) {
                                            Button(
                                                onClick = {
                                                    onDisableLocalOnly()
                                                    answerText = ""
                                                    answerIsError = false
                                                },
                                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                                            }
                                        }
                                        if (answerText.contains("provider", ignoreCase = true) ||
                                            answerText.contains("API key", ignoreCase = true) ||
                                            answerText.contains("401") ||
                                            answerText.contains("403")
                                        ) {
                                            OutlinedButton(
                                                onClick = onOpenProviders,
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                            ) {
                                                Text("Open AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                                            }
                                        }
                                    }
                                } else {
                                    MarkdownText(markdown = answerText, color = colors.textPrimary)
                                }
                            }
                        }
                    }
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
                        "JARVIS requests camera access only when you use Vision. Live JPEG frames route through your own configured multimodal API provider.",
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
                    contentDescription = "Capture and ask",
                    highlighted = !isAnalyzing,
                    onClick = { submitVisionCapture() },
                    testTag = "vision_send_btn"
                )
            }
        }
    }
}

private fun captureJpegBytes(
    imageCapture: ImageCapture,
    executor: java.util.concurrent.Executor,
    onCaptured: (ByteArray) -> Unit,
    onError: (String) -> Unit
) {
    runCatching {
        imageCapture.takePicture(
            executor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val jpegBytes = runCatching {
                        val buffer = image.planes[0].buffer
                        val rawBytes = ByteArray(buffer.remaining())
                        buffer.get(rawBytes)
                        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                            ?: return@runCatching rawBytes
                        val rotation = image.imageInfo.rotationDegrees.toFloat()
                        val rotated = if (rotation != 0f) {
                            val m = Matrix().apply { postRotate(rotation) }
                            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                                if (it != decoded) decoded.recycle()
                            }
                        } else decoded
                        val maxDim = 1024
                        val scale = minOf(1f, maxDim.toFloat() / maxOf(rotated.width, rotated.height).toFloat())
                        val scaled = if (scale < 1f) {
                            Bitmap.createScaledBitmap(
                                rotated,
                                (rotated.width * scale).toInt().coerceAtLeast(1),
                                (rotated.height * scale).toInt().coerceAtLeast(1),
                                true
                            ).also { if (it != rotated) rotated.recycle() }
                        } else rotated
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
                        scaled.recycle()
                        out.toByteArray()
                    }.getOrNull()
                    image.close()
                    if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                        onCaptured(jpegBytes)
                    } else {
                        onError("Failed to encode captured frame.")
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    onError("Camera capture failed: ${exception.localizedMessage ?: "unknown error"}")
                }
            }
        )
    }.onFailure { e ->
        onError("Camera capture unavailable: ${e.localizedMessage ?: "unknown error"}")
    }
}

@Composable
private fun CameraXPreview(
    useFront: Boolean,
    lifecycleOwner: androidx.lifecycle.LifecycleOwner,
    onImageCaptureReady: (ImageCapture) -> Unit,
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
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
                onImageCaptureReady(capture)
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
