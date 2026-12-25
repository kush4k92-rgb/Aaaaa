package com.example.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.core.tools.CapabilityState
import com.example.data.db.ChatThreadEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.TaskEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.CircularProgressRing
import com.example.ui.components.HudIconButton
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import com.example.ui.vm.CapabilityStatusItem

@Composable
fun SubScreenHeader(title: String, subtitle: String? = null, onBack: () -> Unit) {
    val colors = JarvisTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        HudIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack)
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
            }
        }
    }
}

@Composable
fun RecentChatsScreen(
    threads: List<ChatThreadEntity>,
    activeThreadId: String,
    onSelect: (String) -> Unit,
    onNewChat: () -> Unit,
    onDelete: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(colors.background)) {
        SubScreenHeader("Recent Chats", "${threads.size} conversation(s)", onBack)
        Button(
            onClick = onNewChat,
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Start New Chat", fontWeight = FontWeight.Bold)
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(threads, key = { it.id }) { t ->
                val isActive = t.id == activeThreadId
                JarvisCard(onClick = { onSelect(t.id) }, modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                t.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (isActive) colors.accent else colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                t.lastMessagePreview.ifBlank { "No messages yet" },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            modifier = Modifier.minimumInteractiveComponentSize().clickable { onDelete(t.id) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, "Delete chat", tint = colors.error, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ProjectsScreen(
    projects: List<ProjectEntity>,
    onAddProject: (title: String, studioType: String, desc: String) -> Unit,
    onDeleteProject: (String) -> Unit,
    onOpenStudios: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var title by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().background(colors.background)) {
        SubScreenHeader("Recent Projects", "${projects.size} saved locally", onBack)
        JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("New project name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("Short description") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { if (title.isNotBlank()) { onAddProject(title, "APP_WEB", desc); title = ""; desc = "" } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.weight(1f)
                    ) { Text("Create Project", fontWeight = FontWeight.Bold) }
                    OutlinedButton(onClick = onOpenStudios, modifier = Modifier.weight(1f)) { Text("Open Studios") }
                }
            }
        }
        if (projects.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No projects yet. Create one above or save from AI Studios.", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(projects, key = { it.id }) { p ->
                    JarvisCard(modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.studioType, style = MaterialTheme.typography.labelSmall, color = colors.accent)
                                Text(p.title, style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                if (p.description.isNotBlank()) {
                                    Text(p.description, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 2)
                                }
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteProject(p.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete project", tint = colors.error, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TasksScreen(
    tasks: List<TaskEntity>,
    onAddTask: (String) -> Unit,
    onToggleTask: (TaskEntity) -> Unit,
    onDeleteTask: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var title by remember { mutableStateOf("") }
    val done = tasks.count { it.isCompleted }
    val pct = if (tasks.isEmpty()) 0f else done.toFloat() / tasks.size.toFloat()

    Column(modifier = Modifier.fillMaxSize().background(colors.background)) {
        SubScreenHeader("Active Tasks", "${tasks.size - done} pending • $done completed", onBack)
        JarvisCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressRing(progress = pct, size = 56.dp, strokeWidth = 5.dp, centerLabel = "${(pct * 100).toInt()}%")
                Spacer(modifier = Modifier.width(12.dp))
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text("Add task...") },
                    singleLine = true,
                    modifier = Modifier.weight(1f).testTag("tasks_input")
                )
                Spacer(modifier = Modifier.width(8.dp))
                HudIconButton(
                    icon = Icons.Rounded.Add,
                    contentDescription = "Add task",
                    highlighted = title.isNotBlank(),
                    onClick = { if (title.isNotBlank()) { onAddTask(title); title = "" } },
                    testTag = "tasks_add_btn"
                )
            }
        }
        if (tasks.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Text("No tasks yet. Add one above or say \"Add task: Buy milk\".", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(tasks, key = { it.id }) { t ->
                    JarvisCard(onClick = { onToggleTask(t) }, modifier = Modifier.fillMaxWidth()) {
                        Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (t.isCompleted) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                                contentDescription = if (t.isCompleted) "Completed" else "Pending",
                                tint = if (t.isCompleted) colors.success else colors.accent,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                t.title,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    textDecoration = if (t.isCompleted) TextDecoration.LineThrough else TextDecoration.None
                                ),
                                color = if (t.isCompleted) colors.textSecondary else colors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteTask(t.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete task", tint = colors.error, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PermissionsScreen(
    capabilities: List<CapabilityStatusItem>,
    onRefreshCapabilities: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenBackupSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current

    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                onRefreshCapabilities()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onRefreshCapabilities() }
    val camLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onRefreshCapabilities() }
    val contactsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onRefreshCapabilities() }
    val phoneSmsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onRefreshCapabilities() }

    fun launchSpecialSettings(action: String, withPackageUri: Boolean = false) {
        runCatching {
            val intent = android.content.Intent(action).apply {
                if (withPackageUri) {
                    data = android.net.Uri.parse("package:${context.packageName}")
                }
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure { onOpenAppSettings() }
    }

    val missingCaps = capabilities.filter {
        it.state == CapabilityState.PERMISSION_NEEDED && it.actionKey.isNotBlank()
    }

    fun triggerCapAction(actionKey: String) {
        when (actionKey) {
            "accessibility" -> launchSpecialSettings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "overlay" -> launchSpecialSettings(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, withPackageUri = true)
            "notifications" -> launchSpecialSettings(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "write_settings" -> launchSpecialSettings(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, withPackageUri = true)
            "battery" -> launchSpecialSettings(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "contacts" -> contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
            "phone_sms" -> phoneSmsLauncher.launch(
                buildList {
                    add(Manifest.permission.CALL_PHONE)
                    add(Manifest.permission.READ_PHONE_STATE)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        add(Manifest.permission.ANSWER_PHONE_CALLS)
                    }
                    add(Manifest.permission.SEND_SMS)
                    add(Manifest.permission.READ_SMS)
                }.toTypedArray()
            )
            "mic" -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            "camera" -> camLauncher.launch(Manifest.permission.CAMERA)
            "providers" -> onOpenProviders()
            "backup" -> onOpenBackupSettings()
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Permission Control Center", "Live OS status • Requested only on demand", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (missingCaps.isNotEmpty()) {
                JarvisCard(modifier = Modifier.fillMaxWidth().testTag("missing_permissions_banner")) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.warning.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "One-Tap Setup Missing Permissions (${missingCaps.size})",
                            style = MaterialTheme.typography.titleSmall,
                            color = colors.warning,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Not granted: ${missingCaps.joinToString(", ") { it.title }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary
                        )
                        Button(
                            onClick = { triggerCapAction(missingCaps.first().actionKey) },
                            colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                            modifier = Modifier.fillMaxWidth().testTag("one_tap_setup_permissions_btn")
                        ) {
                            Text(
                                "Set Up Next: ${missingCaps.first().title}",
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
            capabilities.forEach { cap ->
                val badgeColor = when (cap.state) {
                    CapabilityState.READY -> colors.success
                    CapabilityState.PERMISSION_NEEDED, CapabilityState.SETUP_REQUIRED -> colors.warning
                    CapabilityState.SESSION_REQUIRED -> colors.accent
                    CapabilityState.RESTRICTED -> colors.warning
                    CapabilityState.UNSUPPORTED -> colors.error
                }
                val badgeText = when (cap.state) {
                    CapabilityState.READY -> "Granted"
                    CapabilityState.PERMISSION_NEEDED -> "Not Granted"
                    else -> cap.state.label
                }
                JarvisCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                cap.title,
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(badgeColor.copy(alpha = 0.16f))
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(badgeText, style = MaterialTheme.typography.labelSmall, color = badgeColor, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
                            }
                        }
                        Text(cap.detail, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        if (cap.state != CapabilityState.READY && cap.state != CapabilityState.UNSUPPORTED && cap.actionKey.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    when (cap.actionKey) {
                                        "accessibility" -> launchSpecialSettings(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        "overlay" -> launchSpecialSettings(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, withPackageUri = true)
                                        "notifications" -> launchSpecialSettings(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                        "write_settings" -> launchSpecialSettings(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, withPackageUri = true)
                                        "battery" -> launchSpecialSettings(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        "contacts" -> contactsLauncher.launch(Manifest.permission.READ_CONTACTS)
                                        "phone_sms" -> phoneSmsLauncher.launch(
                                            buildList {
                                                add(Manifest.permission.CALL_PHONE)
                                                add(Manifest.permission.READ_PHONE_STATE)
                                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                                    add(Manifest.permission.ANSWER_PHONE_CALLS)
                                                }
                                                add(Manifest.permission.SEND_SMS)
                                                add(Manifest.permission.READ_SMS)
                                            }.toTypedArray()
                                        )
                                        "mic" -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        "camera" -> camLauncher.launch(Manifest.permission.CAMERA)
                                        "providers" -> onOpenProviders()
                                        "backup" -> onOpenBackupSettings()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    when (cap.actionKey) {
                                        "accessibility", "overlay", "notifications", "write_settings", "battery" -> "Open Settings"
                                        "providers", "backup" -> "Setup"
                                        else -> "Grant Permission"
                                    },
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(onClick = onRefreshCapabilities, modifier = Modifier.fillMaxWidth()) {
                Text("Refresh Status")
            }
            OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Security, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Open Android App Info")
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
fun ProfileScreen(
    settings: JarvisSettings,
    projectCount: Int,
    taskCount: Int,
    providerCount: Int,
    memoryCount: Int,
    onUpdateName: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit
) {
    val colors = JarvisTheme.colors
    var nameDraft by remember(settings.userDisplayName) { mutableStateOf(settings.userDisplayName) }

    Column(
        modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Profile", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
        JarvisCard(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(56.dp).clip(CircleShape).background(colors.accent.copy(alpha = 0.14f)).border(1.dp, colors.accent, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Person, "Operator avatar", tint = colors.accent, modifier = Modifier.size(30.dp))
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(settings.userDisplayName, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary)
                    Text("Local-first • No forced login", style = MaterialTheme.typography.bodySmall, color = colors.success)
                }
            }
        }
        JarvisCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = nameDraft, onValueChange = { nameDraft = it }, label = { Text("Display Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(
                    onClick = { onUpdateName(nameDraft.trim().ifEmpty { "Operator" }) },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Save Name", fontWeight = FontWeight.Bold) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            StatMiniCard("Projects", "$projectCount", Modifier.weight(1f))
            StatMiniCard("Tasks", "$taskCount", Modifier.weight(1f))
            StatMiniCard("Providers", "$providerCount", Modifier.weight(1f))
            StatMiniCard("Memories", "$memoryCount", Modifier.weight(1f))
        }
        JarvisCard(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Settings, null, tint = colors.accent)
                Spacer(modifier = Modifier.width(12.dp))
                Text("Settings Hub (6 Destinations)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.textSecondary)
            }
        }
        JarvisCard(onClick = onOpenPermissions, modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Security, null, tint = colors.accent)
                Spacer(modifier = Modifier.width(12.dp))
                Text("Permission Control Center", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.textSecondary)
            }
        }
    }
}

@Composable
private fun StatMiniCard(label: String, value: String, modifier: Modifier = Modifier) {
    val colors = JarvisTheme.colors
    JarvisCard(modifier = modifier) {
        Column(modifier = Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = MaterialTheme.typography.titleMedium, color = colors.accent, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
        }
    }
}

@Composable
fun HelpAboutScreen(onBack: () -> Unit) {
    val colors = JarvisTheme.colors
    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Help & About", "JARVIS 2.0 • Android Native", onBack)
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Architecture Guarantees", style = MaterialTheme.typography.titleSmall, color = colors.accent)
                    Text("• User-supplied Direct/Custom API keys encrypted in Android Keystore (AES-256-GCM).", style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                    Text("• Local multilingual NLU handles Hindi, Hinglish, Roman Hindi, Bhojpuri & English interruptions/negations before tool execution.", style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                    Text("• Truthful execution badges distinguish Dispatched, HandedOff, Completed, Blocked, and Error states.", style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                    Text("• Portable SAF backup archives exclude all API keys and secrets.", style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                }
            }
        }
    }
}
