package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.db.KnowledgeDocEntity
import com.example.data.db.MemoryItemEntity
import com.example.data.db.SkillEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.components.JarvisCard
import com.example.ui.theme.JarvisTheme
import kotlinx.coroutines.delay

@Composable
fun IntelligenceSettingsScreen(
    settings: JarvisSettings,
    memories: List<MemoryItemEntity>,
    skills: List<SkillEntity>,
    docs: List<KnowledgeDocEntity>,
    onUpdateSettings: ((JarvisSettings) -> JarvisSettings) -> Unit,
    onSaveMemory: (label: String, value: String) -> Unit,
    onUpdateMemory: (id: String, label: String, value: String) -> Unit = { _, l, v -> onSaveMemory(l, v) },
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
    var instructionsSavedFlash by remember { mutableStateOf(false) }

    var instructionsExpanded by remember { mutableStateOf(true) }
    var skillsExpanded by remember { mutableStateOf(false) }
    var memoryExpanded by remember { mutableStateOf(false) }
    var knowledgeExpanded by remember { mutableStateOf(false) }

    var memLabel by remember { mutableStateOf("") }
    var memValue by remember { mutableStateOf("") }
    var memSearch by remember { mutableStateOf("") }
    var editingMemoryId by remember { mutableStateOf<String?>(null) }

    var skillName by remember { mutableStateOf("") }
    var skillDesc by remember { mutableStateOf("") }

    val instrScroll = rememberScrollState()
    val docLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onImportDocUri(uri)
    }

    LaunchedEffect(instructionsSavedFlash) {
        if (instructionsSavedFlash) {
            delay(1600)
            instructionsSavedFlash = false
        }
    }

    val activeSkillCount = remember(skills) { skills.count { it.isEnabled } }
    val memoryBadgeText = remember(memories.size) {
        if (memories.size == 1) "1 Memory" else "${memories.size} Memories"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .verticalScroll(rememberScrollState())
    ) {
        SubScreenHeader("Intelligence & Mind", "Instructions, Memory, Skills & Knowledge", onBack)
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Card 1: Custom Instructions (Collapsible, expanded by default, fixed-height scrollable box)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AccordionHeaderRow(
                        title = "Custom Instructions",
                        expanded = instructionsExpanded,
                        badge = null,
                        testTag = "accordion_custom_instructions",
                        onToggle = { instructionsExpanded = !instructionsExpanded }
                    )
                    AnimatedVisibility(
                        visible = instructionsExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(170.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(colors.raised.copy(alpha = 0.6f))
                                    .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                                    .verticalScrollbar(
                                        state = instrScroll,
                                        color = colors.textSecondary.copy(alpha = 0.45f)
                                    )
                            ) {
                                BasicTextField(
                                    value = instr,
                                    onValueChange = { instr = it },
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = colors.textPrimary,
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp
                                    ),
                                    cursorBrush = SolidColor(colors.accent),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(instrScroll)
                                        .padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 16.dp)
                                        .testTag("custom_instructions_input"),
                                    decorationBox = { innerTextField ->
                                        if (instr.isEmpty()) {
                                            Text(
                                                "Tone, formatting, multilingual NLU rules, domain behavior...",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = colors.textSecondary.copy(alpha = 0.7f),
                                                fontSize = 13.sp
                                            )
                                        }
                                        innerTextField()
                                    }
                                )
                            }

                            Button(
                                onClick = {
                                    onUpdateSettings { it.copy(customInstructions = instr.trim()) }
                                    instructionsSavedFlash = true
                                },
                                shape = RoundedCornerShape(50),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.background
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp)
                                    .testTag("save_instructions_btn")
                            ) {
                                Text(
                                    text = if (instructionsSavedFlash) "Saved" else "Save Instructions",
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            }

            // Card 2: Automatic Skill Registry (Collapsible Accordion, collapsed by default)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AccordionHeaderRow(
                        title = "Automatic Skill Registry",
                        expanded = skillsExpanded,
                        badge = {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.accent)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "$activeSkillCount Active",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.background,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        },
                        testTag = "accordion_skill_registry",
                        onToggle = { skillsExpanded = !skillsExpanded }
                    )
                    AnimatedVisibility(
                        visible = skillsExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HorizontalDivider(thickness = 1.dp, color = colors.border)
                            OutlinedTextField(
                                value = skillName,
                                onValueChange = { skillName = it },
                                label = { Text("Import custom skill name") },
                                singleLine = true,
                                colors = compactFieldColors(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = skillDesc,
                                onValueChange = { skillDesc = it },
                                label = { Text("Description / behavior") },
                                singleLine = true,
                                colors = compactFieldColors(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedButton(
                                onClick = {
                                    if (skillName.isNotBlank()) {
                                        onImportCustomSkill(skillName, skillDesc, "")
                                        skillName = ""
                                        skillDesc = ""
                                    }
                                },
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, colors.accent),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                            ) {
                                Icon(Icons.Rounded.Add, null, tint = colors.accent, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Import Skill", color = colors.accent, fontWeight = FontWeight.SemiBold)
                            }
                            skills.forEach { s ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(colors.raised)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            s.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            s.description,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.textSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (!s.isBuiltIn) {
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { onDeleteCustomSkill(s.id) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                "Remove custom skill",
                                                tint = colors.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                    Switch(
                                        checked = s.isEnabled,
                                        onCheckedChange = { onToggleSkill(s.id, it) },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = colors.background,
                                            checkedTrackColor = colors.accent,
                                            checkedBorderColor = colors.accent,
                                            uncheckedThumbColor = colors.textSecondary,
                                            uncheckedTrackColor = colors.surface,
                                            uncheckedBorderColor = colors.border
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Card 3: Memory Management (Collapsible Accordion, collapsed by default)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AccordionHeaderRow(
                        title = "Memory Management",
                        expanded = memoryExpanded,
                        badge = { OutlinedAccordionBadge(memoryBadgeText) },
                        testTag = "accordion_memory_management",
                        onToggle = { memoryExpanded = !memoryExpanded }
                    )
                    AnimatedVisibility(
                        visible = memoryExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HorizontalDivider(thickness = 1.dp, color = colors.border)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (editingMemoryId != null) "Editing Memory" else "Saved Memories (${memories.size})",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (editingMemoryId != null) colors.accent else colors.textSecondary,
                                    modifier = Modifier.weight(1f)
                                )
                                if (memories.isNotEmpty()) {
                                    TextButton(onClick = {
                                        editingMemoryId = null
                                        memLabel = ""
                                        memValue = ""
                                        onClearMemories()
                                    }) {
                                        Text("Clear All", color = colors.error, style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = memSearch,
                                onValueChange = { memSearch = it },
                                placeholder = { Text("Search memory...") },
                                singleLine = true,
                                colors = compactFieldColors(),
                                modifier = Modifier.fillMaxWidth().testTag("memory_search_input")
                            )
                            OutlinedTextField(
                                value = memLabel,
                                onValueChange = { memLabel = it },
                                label = { Text("Key / Label") },
                                singleLine = true,
                                colors = compactFieldColors(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = memValue,
                                onValueChange = { memValue = it },
                                label = { Text("Fact / Preference") },
                                singleLine = true,
                                colors = compactFieldColors(),
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = {
                                        if (memLabel.isNotBlank() && memValue.isNotBlank()) {
                                            val editId = editingMemoryId
                                            if (editId != null) {
                                                onUpdateMemory(editId, memLabel, memValue)
                                            } else {
                                                onSaveMemory(memLabel, memValue)
                                            }
                                            editingMemoryId = null
                                            memLabel = ""
                                            memValue = ""
                                        }
                                    },
                                    shape = RoundedCornerShape(50),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accent,
                                        contentColor = colors.background
                                    ),
                                    modifier = Modifier.weight(1f).heightIn(min = 42.dp)
                                ) {
                                    Text(
                                        if (editingMemoryId != null) "Update Memory" else "Save Memory",
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                if (editingMemoryId != null) {
                                    OutlinedButton(
                                        onClick = {
                                            editingMemoryId = null
                                            memLabel = ""
                                            memValue = ""
                                        },
                                        shape = RoundedCornerShape(50),
                                        border = BorderStroke(1.dp, colors.border),
                                        modifier = Modifier.heightIn(min = 42.dp)
                                    ) {
                                        Text("Cancel", color = colors.textSecondary)
                                    }
                                }
                            }
                            val filtered = remember(memories, memSearch) {
                                memories.filter {
                                    memSearch.isBlank() ||
                                        it.label.contains(memSearch, true) ||
                                        it.value.contains(memSearch, true)
                                }
                            }
                            if (filtered.isEmpty()) {
                                Text(
                                    text = if (memories.isEmpty()) "No memories stored yet." else "No matches for \"$memSearch\".",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            } else {
                                filtered.forEach { m ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.raised)
                                            .border(
                                                1.dp,
                                                if (editingMemoryId == m.id) colors.accent else colors.border,
                                                RoundedCornerShape(10.dp)
                                            )
                                            .padding(start = 12.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(m.label, style = MaterialTheme.typography.labelLarge, color = colors.accent)
                                            Text(m.value, style = MaterialTheme.typography.bodySmall, color = colors.textPrimary)
                                        }
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable {
                                                    editingMemoryId = m.id
                                                    memLabel = m.label
                                                    memValue = m.value
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.Edit,
                                                "Edit memory",
                                                tint = colors.accent,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable {
                                                    if (editingMemoryId == m.id) {
                                                        editingMemoryId = null
                                                        memLabel = ""
                                                        memValue = ""
                                                    }
                                                    onDeleteMemory(m.id)
                                                },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                "Delete memory",
                                                tint = colors.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card 4: Knowledge Base (Collapsible Accordion, collapsed by default)
            JarvisCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    AccordionHeaderRow(
                        title = "Knowledge Base",
                        expanded = knowledgeExpanded,
                        badge = { OutlinedAccordionBadge("TXT, MD, PDF, ZIP") },
                        testTag = "accordion_knowledge_base",
                        onToggle = { knowledgeExpanded = !knowledgeExpanded }
                    )
                    AnimatedVisibility(
                        visible = knowledgeExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            HorizontalDivider(thickness = 1.dp, color = colors.border)
                            Text(
                                "${docs.size} indexed document(s)",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary
                            )
                            OutlinedButton(
                                onClick = {
                                    docLauncher.launch(
                                        arrayOf("text/plain", "text/markdown", "application/pdf", "application/zip", "*/*")
                                    )
                                },
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, colors.accent),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)
                            ) {
                                Icon(Icons.Rounded.UploadFile, null, tint = colors.accent, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Import TXT / MD / PDF / ZIP", color = colors.accent, fontWeight = FontWeight.SemiBold)
                            }
                            if (docs.isEmpty()) {
                                Text(
                                    "No documents imported yet.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                    modifier = Modifier.padding(vertical = 4.dp)
                                )
                            } else {
                                docs.forEach { d ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(colors.raised)
                                            .border(1.dp, colors.border, RoundedCornerShape(10.dp))
                                            .padding(start = 12.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                d.title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                "${d.chunkCount} chunk(s) • ${d.sizeBytes} bytes",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.textSecondary
                                            )
                                        }
                                        Box(
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { onDeleteDoc(d.id) },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Rounded.DeleteOutline,
                                                "Remove document",
                                                tint = colors.error,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun AccordionHeaderRow(
    title: String,
    expanded: Boolean,
    badge: (@Composable () -> Unit)?,
    testTag: String,
    onToggle: () -> Unit
) {
    val colors = JarvisTheme.colors
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "accordion_chevron_$testTag"
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .heightIn(min = 52.dp)
            .testTag(testTag)
            .clickable { onToggle() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = colors.textPrimary,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        badge?.invoke()
        Icon(
            imageVector = Icons.Rounded.KeyboardArrowDown,
            contentDescription = if (expanded) "Collapse $title" else "Expand $title",
            tint = colors.textSecondary,
            modifier = Modifier
                .size(20.dp)
                .rotate(rotation)
        )
    }
}

@Composable
private fun OutlinedAccordionBadge(text: String) {
    val colors = JarvisTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(colors.accent.copy(alpha = 0.08f))
            .border(1.dp, colors.accent.copy(alpha = 0.4f), RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = colors.accent,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun compactFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = JarvisTheme.colors.accent,
    unfocusedBorderColor = JarvisTheme.colors.border,
    focusedTextColor = JarvisTheme.colors.textPrimary,
    unfocusedTextColor = JarvisTheme.colors.textPrimary,
    cursorColor = JarvisTheme.colors.accent,
    focusedLabelColor = JarvisTheme.colors.accent,
    unfocusedLabelColor = JarvisTheme.colors.textSecondary
)

private fun Modifier.verticalScrollbar(
    state: ScrollState,
    color: Color,
    width: Dp = 3.5.dp,
    endPadding: Dp = 5.dp,
    verticalPadding: Dp = 8.dp
): Modifier = drawWithContent {
    drawContent()
    val maxScroll = state.maxValue
    if (maxScroll > 0) {
        val vPadPx = verticalPadding.toPx()
        val endPadPx = endPadding.toPx()
        val barWidthPx = width.toPx()
        val trackHeight = (size.height - vPadPx * 2f).coerceAtLeast(1f)
        val totalHeight = trackHeight + maxScroll
        val thumbHeight = (trackHeight * (trackHeight / totalHeight)).coerceIn(28.dp.toPx(), trackHeight)
        val scrollFraction = state.value.toFloat() / maxScroll.toFloat()
        val thumbTop = vPadPx + scrollFraction * (trackHeight - thumbHeight)
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width - endPadPx - barWidthPx, thumbTop),
            size = Size(barWidthPx, thumbHeight),
            cornerRadius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)
        )
    }
}
