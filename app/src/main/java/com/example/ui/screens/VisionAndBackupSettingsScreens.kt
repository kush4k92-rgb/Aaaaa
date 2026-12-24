package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.core.BackupSummary
import com.example.core.StagedImport
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import java.text.SimpleDateFormat
import java.util.Date

@Composable
fun VisionSettingsScreen(
    settings: JarvisSettings,
    onUpdate: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Vision & Attachments", "Camera, OCR & retention preferences", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingSwitchRow("Enable OCR Tagging", settings.ocrEnabled) { v -> onUpdate { it.copy(ocrEnabled = v) } }
                    SettingSwitchRow("Numbered Object Tracking Chips", settings.stableObjectChips) { v -> onUpdate { it.copy(stableObjectChips = v) } }
                    SettingSwitchRow("Attach Voice Context in Vision", settings.autoAttachVoiceContext) { v -> onUpdate { it.copy(autoAttachVoiceContext = v) } }
                }
            }
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Supported Formats", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Text("Images (PNG, JPG, WebP), Documents (TXT, MD, PDF, JSON, CSV), Archives (ZIP).", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Attachment Retention", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(7, 30, 90, 365).forEach { days ->
                            val sel = settings.attachmentRetentionDays == days
                            Surface(
                                onClick = { onUpdate { it.copy(attachmentRetentionDays = days) } },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                color = if (sel) colors.accent.copy(alpha = 0.16f) else colors.raised,
                                border = BorderStroke(1.dp, if (sel) colors.accent else colors.border)
                            ) {
                                Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                                    Text("${days}d", style = MaterialTheme.typography.labelLarge, color = if (sel) colors.accent else colors.textPrimary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun BackupSettingsScreen(
    settings: JarvisSettings,
    summary: BackupSummary?,
    stagedImport: StagedImport?,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onFolderPicked: (Uri) -> Unit,
    onExportAll: () -> Unit,
    onStageImport: (Uri) -> Unit,
    onConfirmImport: () -> Unit,
    onDismissImport: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val context = LocalContext.current

    val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            onFolderPicked(uri)
        }
    }

    val importFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onStageImport(uri)
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Folder Sync & Backup", "WorkManager + SAF archive (secrets excluded)", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingSwitchRow("Auto Backup (WorkManager)", settings.autoBackupEnabled) { v -> onUpdateSettings { it.copy(autoBackupEnabled = v) } }
                    Text("Local Room DB saves remain always active regardless of this toggle.", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Remembered Backup Folder (SAF)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    Text(
                        settings.backupFolderLabel.ifBlank { "No folder linked yet" },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (settings.backupFolderLabel.isBlank()) colors.textSecondary else colors.accent
                    )
                    OutlinedButton(onClick = { folderLauncher.launch(null) }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.FolderOpen, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (settings.backupFolderUri.isBlank()) "Select Backup Folder" else "Change Folder")
                    }
                    if (settings.lastBackupAt > 0L) {
                        val locale = LocalLocale.current.platformLocale
                        val dateStr = SimpleDateFormat("MMM dd, HH:mm", locale).format(Date(settings.lastBackupAt))
                        Text("Last verified export: $dateStr", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Included Data Summary", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    if (summary != null) {
                        Text("• ${summary.threadCount} chat threads (${summary.messageCount} messages)", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• ${summary.projectCount} projects • ${summary.taskCount} tasks", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• ${summary.memoryCount} memories • ${summary.skillCount} skills • ${summary.knowledgeCount} knowledge docs", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        Text("• API keys, Keystore secrets & temp chats are NEVER exported.", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onExportAll,
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    modifier = Modifier.weight(1f)
                ) { Text("Export All", fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    onClick = { importFileLauncher.launch(arrayOf("application/json", "application/zip", "*/*")) },
                    modifier = Modifier.weight(1f)
                ) { Text("Import All") }
            }
        }
    }

    stagedImport?.let { staged ->
        AlertDialog(
            onDismissRequest = onDismissImport,
            containerColor = colors.surface,
            title = { Text("Confirm Staged Restore", color = colors.textPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Archive verified (SHA-256: ${staged.checksum}...)", style = MaterialTheme.typography.labelSmall, color = colors.success)
                    Text("Chats: ${staged.threadCount} (${staged.messageCount} msgs)", color = colors.textPrimary)
                    Text("Projects: ${staged.projectCount} • Tasks: ${staged.taskCount}", color = colors.textPrimary)
                    Text("Memories: ${staged.memoryCount}", color = colors.textPrimary)
                    Text("Detected ID conflicts to merge: ${staged.conflictCount}", color = if (staged.conflictCount > 0) colors.warning else colors.textSecondary)
                }
            },
            confirmButton = {
                Button(onClick = onConfirmImport, colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background)) {
                    Text("Merge & Restore")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissImport) { Text("Cancel", color = colors.textSecondary) }
            }
        )
    }
}
