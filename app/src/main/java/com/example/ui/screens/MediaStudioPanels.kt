package com.example.ui.screens

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import com.example.core.ImageGenerationResult
import com.example.core.VideoGenerationResult
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun ImageStudioPanel(
    settings: JarvisSettings,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerateImage: suspend (prompt: String, aspectRatio: String) -> ImageGenerationResult,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) } // Generate / Edit
    var prompt by remember { mutableStateOf("") }
    var aspect by remember { mutableStateOf("1:1") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf("") }
    var blockedByLocalOnly by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var imageMime by remember { mutableStateOf("image/png") }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var caption by remember { mutableStateOf("") }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            SecondaryTabRow(selectedTabIndex = tab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Generate", maxLines = 1, softWrap = false) })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Edit", maxLines = 1, softWrap = false) })
            }
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text(if (tab == 0) "Image prompt & style" else "Describe image edit instructions") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("image_studio_prompt")
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("1:1", "16:9", "9:16", "4:3").forEach { ratio ->
                    val sel = aspect == ratio
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised)
                            .border(1.dp, if (sel) colors.accent else colors.border, RoundedCornerShape(50))
                            .clickable { aspect = ratio }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(ratio, style = MaterialTheme.typography.labelSmall, color = if (sel) colors.accent else colors.textSecondary, maxLines = 1, softWrap = false)
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    if (prompt.isNotBlank() && !busy) {
                        busy = true
                        errorMsg = ""
                        blockedByLocalOnly = false
                        statusMsg = ""
                        scope.launch {
                            val res = onGenerateImage(prompt, aspect)
                            busy = false
                            if (res.ok && res.imageBytes != null) {
                                val decoded = runCatching {
                                    BitmapFactory.decodeByteArray(res.imageBytes, 0, res.imageBytes.size)
                                }.getOrNull()
                                if (decoded != null) {
                                    imageBytes = res.imageBytes
                                    imageMime = res.mimeType
                                    bitmap = decoded
                                    caption = res.caption
                                    val mode = if (tab == 0) "Generate" else "Edit"
                                    statusMsg = "Generated via ${res.modelUsed}"
                                    onSaveArtifact("IMAGE", mode, prompt.take(30), prompt, "Image generated (${res.modelUsed}, ${res.imageBytes.size / 1024} KB)")
                                    onSaveProject(prompt.take(28), "IMAGE", "$mode ($aspect)", "", "Image asset generated with ${res.modelUsed}")
                                } else {
                                    errorMsg = "Provider returned bytes that could not be decoded as an image."
                                }
                            } else {
                                errorMsg = res.error.ifBlank { "Image generation failed." }
                                blockedByLocalOnly = res.blockedByLocalOnly
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth().testTag("image_studio_generate_btn")
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                } else {
                    Text(
                        if (tab == 0) "Generate Image" else "Apply Image Edit",
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (errorMsg.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.error.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (blockedByLocalOnly || settings.localOnly) {
                            Button(
                                onClick = {
                                    onDisableLocalOnly()
                                    errorMsg = ""
                                    blockedByLocalOnly = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                        OutlinedButton(onClick = onOpenProviders, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                            Text("Open AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            val currentBmp = bitmap
            if (currentBmp != null && imageBytes != null) {
                Spacer(modifier = Modifier.height(12.dp))
                val ratio = when (aspect) {
                    "16:9" -> 16f / 9f
                    "9:16" -> 9f / 16f
                    "4:3" -> 4f / 3f
                    else -> 1f
                }
                Image(
                    bitmap = currentBmp.asImageBitmap(),
                    contentDescription = prompt.ifBlank { "Generated image" },
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(ratio.coerceIn(0.6f, 2f))
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                )
                if (caption.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(caption, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
                if (statusMsg.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = colors.success)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            val bytes = imageBytes ?: return@OutlinedButton
                            statusMsg = saveImageToGallery(context, bytes, imageMime)
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Download, "Save image", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save to Gallery", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = {
                            val bytes = imageBytes ?: return@Button
                            shareBytesViaFileProvider(context, bytes, "jarvis_image_${System.currentTimeMillis()}.${extForMime(imageMime)}", imageMime, "Share Generated Image")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Share, "Share image", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
fun VideoStudioPanel(
    settings: JarvisSettings,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerateVideo: suspend (prompt: String, onStatus: (String) -> Unit) -> VideoGenerationResult,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onSaveArtifact: (String, String, String, String, String) -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var progressText by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf("") }
    var blockedByLocalOnly by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var videoFile by remember { mutableStateOf<File?>(null) }

    DisposableEffect(Unit) {
        onDispose { videoFile = null }
    }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("Video Generation", style = MaterialTheme.typography.titleSmall, color = colors.accent, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Generates real MP4 videos via Gemini Veo or an OpenAI-compatible video endpoint.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary
            )
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                label = { Text("Describe the video scene & motion") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().testTag("video_studio_prompt")
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    if (prompt.isNotBlank() && !busy) {
                        busy = true
                        errorMsg = ""
                        blockedByLocalOnly = false
                        statusMsg = ""
                        progressText = "Starting video job..."
                        scope.launch {
                            val res = onGenerateVideo(prompt) { st -> progressText = st }
                            busy = false
                            progressText = ""
                            if (res.ok && res.videoFile != null && res.videoFile.exists()) {
                                videoFile = res.videoFile
                                statusMsg = "Video ready (${res.modelUsed}, ${res.videoFile.length() / 1024} KB)"
                                onSaveArtifact("VIDEO", "Generate", prompt.take(30), prompt, "MP4 generated via ${res.modelUsed}")
                                onSaveProject(prompt.take(28), "VIDEO", "MP4 via ${res.modelUsed}", "", res.videoFile.absolutePath)
                            } else {
                                errorMsg = res.error.ifBlank { "Video generation failed." }
                                blockedByLocalOnly = res.blockedByLocalOnly
                            }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth().testTag("video_studio_generate_btn")
            ) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                } else {
                    Text("Generate Video (MP4)", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                }
            }

            if (busy && progressText.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(progressText, style = MaterialTheme.typography.bodySmall, color = colors.accent)
            }

            if (errorMsg.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.error.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (blockedByLocalOnly || settings.localOnly) {
                            Button(
                                onClick = {
                                    onDisableLocalOnly()
                                    errorMsg = ""
                                    blockedByLocalOnly = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                        OutlinedButton(onClick = onOpenProviders, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                            Text("Open AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            val currentVideo = videoFile
            if (currentVideo != null && currentVideo.exists()) {
                Spacer(modifier = Modifier.height(12.dp))
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            val controller = MediaController(ctx)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setVideoURI(Uri.fromFile(currentVideo))
                            setOnPreparedListener { mp ->
                                mp.isLooping = false
                                start()
                            }
                        }
                    },
                    update = { vv ->
                        if (vv.tag != currentVideo.absolutePath) {
                            vv.tag = currentVideo.absolutePath
                            vv.setVideoURI(Uri.fromFile(currentVideo))
                            vv.start()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                )
                if (statusMsg.isNotBlank()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = colors.success)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { statusMsg = saveVideoToGallery(context, currentVideo) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Download, "Save video", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save to Gallery", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = {
                            shareBytesViaFileProvider(context, currentVideo.readBytes(), currentVideo.name, "video/mp4", "Share Generated Video")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Share, "Share video", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Share", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

private fun extForMime(mime: String): String = when {
    mime.contains("jpeg", true) || mime.contains("jpg", true) -> "jpg"
    mime.contains("webp", true) -> "webp"
    else -> "png"
}

private fun saveImageToGallery(context: Context, bytes: ByteArray, mimeType: String): String {
    return runCatching {
        val ext = extForMime(mimeType)
        val name = "JARVIS_${System.currentTimeMillis()}.$ext"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/JARVIS")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return "Unable to create gallery entry."
        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        "Saved to Pictures/JARVIS/$name"
    }.getOrElse { e -> "Save failed: ${e.localizedMessage ?: "storage error"}" }
}

private fun saveVideoToGallery(context: Context, file: File): String {
    return runCatching {
        val name = "JARVIS_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/JARVIS")
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return "Unable to create video gallery entry."
        context.contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { it.copyTo(out) }
        }
        "Saved to Movies/JARVIS/$name"
    }.getOrElse { e -> "Save failed: ${e.localizedMessage ?: "storage error"}" }
}

private fun shareBytesViaFileProvider(
    context: Context,
    bytes: ByteArray,
    fileName: String,
    mimeType: String,
    chooserTitle: String
) {
    runCatching {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val outFile = File(dir, fileName).apply { writeBytes(bytes) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(share, chooserTitle))
    }
}
