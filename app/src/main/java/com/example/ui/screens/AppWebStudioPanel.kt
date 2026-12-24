package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.SecondaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.core.tools.ToolResult
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.AppWebGenerationResult
import kotlinx.coroutines.launch

@Composable
fun AppWebStudioPanel(
    settings: JarvisSettings,
    onDisableLocalOnly: () -> Unit,
    onOpenProviders: () -> Unit,
    onGenerateAppWeb: suspend (isWebBuilder: Boolean, prompt: String) -> AppWebGenerationResult,
    onSaveProject: (String, String, String, String, String) -> Unit,
    onExportZip: suspend (String, String, String) -> ToolResult
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var platformTab by remember { mutableIntStateOf(0) } // 0=App, 1=Web
    var viewTab by remember { mutableIntStateOf(0) } // 0=Design Chat, 1=Preview, 2=Code
    var codeOutputTab by remember { mutableIntStateOf(0) } // 0=UI Design Code, 1=Complete Source Code
    var projectTitle by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var uiDesignCode by remember { mutableStateOf("") }
    var completeSourceCode by remember { mutableStateOf("") }
    var previewHtml by remember { mutableStateOf("") }
    var previewError by remember { mutableStateOf("") }
    var webViewError by remember { mutableStateOf("") }
    var generationError by remember { mutableStateOf("") }
    var blockedByLocalOnly by remember { mutableStateOf(false) }
    var missingProvider by remember { mutableStateOf(false) }
    var copyFeedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Column(modifier = Modifier.padding(14.dp)) {
            SecondaryTabRow(selectedTabIndex = platformTab, containerColor = colors.surface, contentColor = colors.accent) {
                Tab(
                    selected = platformTab == 0,
                    onClick = { platformTab = 0 },
                    text = { Text("App Builder", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                )
                Tab(
                    selected = platformTab == 1,
                    onClick = { platformTab = 1 },
                    text = { Text("Web Builder", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            SecondaryScrollableTabRow(
                selectedTabIndex = viewTab,
                containerColor = colors.raised,
                contentColor = colors.accent,
                edgePadding = 8.dp
            ) {
                Tab(
                    selected = viewTab == 0,
                    onClick = { viewTab = 0 },
                    text = { Text("Design Chat", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                )
                Tab(
                    selected = viewTab == 1,
                    onClick = { viewTab = 1 },
                    text = { Text("Preview", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                )
                Tab(
                    selected = viewTab == 2,
                    onClick = { viewTab = 2 },
                    text = { Text("Code", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                )
            }
            Spacer(modifier = Modifier.height(12.dp))

            AnimatedVisibility(visible = generationError.isNotBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 10.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.raised)
                        .border(1.dp, colors.error.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(generationError, style = MaterialTheme.typography.bodySmall, color = colors.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (blockedByLocalOnly || settings.localOnly) {
                            Button(
                                onClick = {
                                    onDisableLocalOnly()
                                    generationError = ""
                                    blockedByLocalOnly = false
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Turn Off Local Only", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                        if (missingProvider || generationError.contains("provider", ignoreCase = true) || generationError.contains("API key", ignoreCase = true)) {
                            OutlinedButton(
                                onClick = onOpenProviders,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Open AI Providers", style = MaterialTheme.typography.labelSmall, color = colors.accent, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            when (viewTab) {
                0 -> {
                    OutlinedTextField(
                        value = projectTitle,
                        onValueChange = { projectTitle = it },
                        label = { Text("Project name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text(if (platformTab == 0) "Describe your Compose Android app UI & logic" else "Describe your responsive web app") },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (prompt.isNotBlank() && !busy) {
                                busy = true
                                generationError = ""
                                blockedByLocalOnly = false
                                missingProvider = false
                                scope.launch {
                                    val res = onGenerateAppWeb(platformTab == 1, prompt)
                                    busy = false
                                    if (res.ok) {
                                        uiDesignCode = res.uiDesignCode
                                        completeSourceCode = res.completeSourceCode
                                        previewHtml = res.previewHtml
                                        previewError = res.previewError
                                        webViewError = ""
                                        viewTab = 1
                                    } else {
                                        generationError = res.error
                                        blockedByLocalOnly = res.blockedByLocalOnly
                                        missingProvider = res.missingProvider
                                    }
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        modifier = Modifier.fillMaxWidth().testTag("studio_generate_app_web_btn")
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = colors.background, strokeWidth = 2.dp)
                        } else {
                            Text(
                                "Generate App/Web Code",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                1 -> {
                    if (previewHtml.isBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 240.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.background)
                                .border(
                                    1.dp,
                                    if (previewError.isNotBlank()) colors.error.copy(alpha = 0.6f) else colors.accent.copy(alpha = 0.4f),
                                    RoundedCornerShape(12.dp)
                                )
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = if (previewError.isNotBlank()) "Preview Unavailable" else projectTitle.ifBlank { if (platformTab == 0) "App Preview" else "Web Preview" },
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (previewError.isNotBlank()) colors.error else colors.accent
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = previewError.ifBlank { "Run Design Chat first to render a live interactive preview here." },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (previewError.isNotBlank()) colors.error else colors.textSecondary
                                )
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (webViewError.isNotBlank()) {
                                Text("Preview warning: $webViewError", style = MaterialTheme.typography.labelSmall, color = colors.error)
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 420.dp)
                                    .height(460.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.background)
                                    .border(1.dp, colors.accent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            ) {
                                AndroidView(
                                    factory = { ctx ->
                                        WebView(ctx).apply {
                                            webChromeClient = WebChromeClient()
                                            webViewClient = object : WebViewClient() {
                                                override fun onReceivedError(
                                                    view: WebView?,
                                                    request: WebResourceRequest?,
                                                    error: WebResourceError?
                                                ) {
                                                    if (request?.isForMainFrame == true) {
                                                        webViewError = error?.description?.toString() ?: "Failed to render HTML preview."
                                                    }
                                                }
                                            }
                                            this.settings.javaScriptEnabled = true
                                            this.settings.domStorageEnabled = true
                                            this.settings.allowFileAccess = false
                                            this.settings.allowContentAccess = false
                                        }
                                    },
                                    update = { webView ->
                                        if (webView.tag != previewHtml) {
                                            webView.tag = previewHtml
                                            webViewError = ""
                                            webView.loadDataWithBaseURL(
                                                "https://localhost/",
                                                previewHtml,
                                                "text/html",
                                                "UTF-8",
                                                null
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().height(460.dp).testTag("studio_preview_webview")
                                )
                            }
                        }
                    }
                }

                2 -> {
                    SecondaryScrollableTabRow(
                        selectedTabIndex = codeOutputTab,
                        containerColor = colors.surface,
                        contentColor = colors.accent,
                        edgePadding = 8.dp
                    ) {
                        Tab(
                            selected = codeOutputTab == 0,
                            onClick = { codeOutputTab = 0 },
                            text = { Text("UI Design Code", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                        Tab(
                            selected = codeOutputTab == 1,
                            onClick = { codeOutputTab = 1 },
                            text = { Text("Complete Source Code", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    val codeText = if (codeOutputTab == 0) uiDesignCode else completeSourceCode
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(colors.background)
                            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        Text(
                            text = codeText.ifBlank { "// No code generated yet. Use Design Chat to generate." },
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = colors.textPrimary
                        )
                    }
                    if (copyFeedback.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(copyFeedback, style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                if (codeText.isNotBlank()) {
                                    val cm = context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("JARVIS Studio Code", codeText))
                                    copyFeedback = "Copied to clipboard."
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.ContentCopy, "Copy code", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Copy", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        Button(
                            onClick = {
                                val title = projectTitle.ifBlank { if (platformTab == 0) "App Blueprint" else "Web Blueprint" }
                                onSaveProject(title, "APP_WEB", prompt.take(80), uiDesignCode, completeSourceCode)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Rounded.Save, "Save project", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Save", fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val title = projectTitle.ifBlank { if (platformTab == 0) "JarvisApp" else "JarvisWeb" }
                                    val res = onExportZip(
                                        title,
                                        uiDesignCode.ifBlank { "// No UI Design Code generated yet." },
                                        completeSourceCode.ifBlank { "// No Complete Source Code generated yet." }
                                    )
                                    val contentUriStr = res.contentUri
                                    if (res.ok && !contentUriStr.isNullOrBlank()) {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/zip"
                                            putExtra(Intent.EXTRA_SUBJECT, "$title Project Archive (.zip)")
                                            putExtra(Intent.EXTRA_STREAM, Uri.parse(contentUriStr))
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Export Project ZIP"))
                                    } else {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "$title Source")
                                            putExtra(Intent.EXTRA_TEXT, codeText.ifBlank { res.summary })
                                        }
                                        context.startActivity(Intent.createChooser(share, "Export Source Code"))
                                    }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                            modifier = Modifier.weight(1f).testTag("studio_export_zip_btn")
                        ) {
                            Icon(Icons.Rounded.Share, "Export ZIP", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Export", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
