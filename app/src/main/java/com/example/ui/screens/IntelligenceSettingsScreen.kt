package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.db.KnowledgeDocEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.SkillEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme

@Composable
fun IntelligenceSettingsScreen(
    settings: JarvisSettings,
    memories: List<MemoryItemEntity>,
    skills: List<SkillEntity>,
    docs: List<KnowledgeDocEntity>,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSaveMemory: (label: String, value: String) -> Unit,
    onDeleteMemory: (String) -> Unit,
    onClearMemories: () -> Unit,
    onToggleSkill: (String, Boolean) -> Unit,
    onImportCustomSkill: (name: String, desc: String, hint: String) -> Unit,
    onDeleteCustomSkill: (String) -> Unit,
    onImportDocUri: (Uri) -> Unit,
    onDeleteDoc: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = JarvisTheme.colors
    var instr by remember(settings.customInstructions) { mutableStateOf(settings.customInstructions) }
    var memLabel by remember { mutableStateOf("") }
    var memValue by remember { mutableStateOf("") }
    var memSearch by remember { mutableStateOf("") }
    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }

    val docLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDocUri(uri)
    }

    Column(modifier = Modifier.fillMaxSize().background(colors.background).verticalScroll(rememberScrollState())) {
        SubScreenHeader("Intelligence & Mind", "Instructions, Memory, Skills & Knowledge", onBack)
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Custom Instructions", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedTextField(value = instr, onValueChange = { instr = it }, minLines = 3, placeholder = { Text("Tone, formatting, domain rules...") }, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { onUpdateSettings { it.copy(customInstructions = instr.trim()) } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save Instructions", fontWeight = FontWeight.Bold) }
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Memory (${memories.size})", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                        if (memories.isNotEmpty()) TextButton(onClick = onClearMemories) { Text("Clear All", color = colors.error) }
                    }
                    OutlinedTextField(value = memSearch, onValueChange = { memSearch = it }, placeholder = { Text("Search memory...") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = memLabel, onValueChange = { memLabel = it }, label = { Text("Key / Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = memValue, onValueChange = { memValue = it }, label = { Text("Fact / Preference") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
                        onClick = { if (memLabel.isNotBlank() && memValue.isNotBlank()) { onSaveMemory(memLabel, memValue); memLabel = ""; memValue = "" } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.background),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Save Memory", fontWeight = FontWeight.Bold) }
                    memories.filter { memSearch.isBlank() || it.label.contains(memSearch, true) || it.value.contains(memSearch, true) }.forEach { m ->
                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.raised).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(m.label, style = MaterialTheme.typography.labelLarge, color = colors.accent)
                                Text(m.value, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteMemory(m.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Delete memory", tint = colors.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Automatic Skill Registry (${skills.count { it.isEnabled }}/${skills.size} active)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedTextField(value = skillName, onValueChange = { skillName = it }, label = { Text("Import custom skill name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = skillDesc, onValueChange = { skillDesc = it }, label = { Text("Description / behavior") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { if (skillName.isNotBlank()) { onImportCustomSkill(skillName, skillDesc, ""); skillName = ""; skillDesc = "" } }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import Skill")
                    }
                    skills.forEach { s ->
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(s.name, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                                Text(s.description, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (!s.isBuiltIn) {
                                Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteCustomSkill(s.id) }, contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.DeleteOutline, "Remove custom skill", tint = colors.error, modifier = Modifier.size(18.dp))
                                }
                            }
                            Switch(
                                checked = s.isEnabled,
                                onCheckedChange = { onToggleSkill(s.id, it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = colors.background, checkedTrackColor = colors.accent)
                            )
                        }
                    }
                }
            }

            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Knowledge Base (${docs.size} indexed)", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                    OutlinedButton(
                        onClick = { docLauncher.launch(arrayOf("text/plain", "text/markdown", "application/pdf", "application/zip", "*/*")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.UploadFile, null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Import TXT / MD / PDF / ZIP")
                    }
                    docs.forEach { d ->
                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(colors.raised).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(d.title, style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${d.chunkCount} chunk(s) • ${d.sizeBytes} bytes", style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                            }
                            Box(modifier = Modifier.minimumInteractiveComponentSize().clickable { onDeleteDoc(d.id) }, contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.DeleteOutline, "Remove document", tint = colors.error, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
