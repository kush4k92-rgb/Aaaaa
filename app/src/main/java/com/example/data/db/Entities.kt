package com.example.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "chat_threads")
data class ChatThreadEntity(
    @PrimaryKey val id: String,
    val title: String,
    val lastMessagePreview: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatThreadEntity::class,
            parentColumns = ["id"],
            childColumns = ["threadId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("threadId")]
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val threadId: String,
    val role: String, // "user", "assistant", "system"
    val content: String,
    val sourceMode: String = "TEXT", // TEXT, VOICE, VISION
    val toolName: String? = null,
    val executionStatus: String? = null, // Dispatched, HandedOff, Completed, Blocked, Error
    val citation: String? = null,
    val attachmentLabel: String? = null,
    val attachmentUri: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String,
    val title: String,
    val studioType: String, // IMAGE, VIDEO, AUDIO, APP_WEB
    val description: String = "",
    val uiDesignCode: String = "",
    val completeSourceCode: String = "",
    val previewUri: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "tasks")
data class TaskEntity(
    @PrimaryKey val id: String,
    val title: String,
    val notes: String = "",
    val isCompleted: Boolean = false,
    val priority: String = "Normal", // Low, Normal, High
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "provider_profiles")
data class ProviderProfileEntity(
    @PrimaryKey val id: String,
    val name: String,
    val tabType: String, // DIRECT, CUSTOM
    val vendor: String, // Gemini, OpenAI, Claude, Grok, DeepSeek, OpenRouter, Groq, ElevenLabs, Deepgram, Custom
    val baseUrl: String,
    val protocol: String, // gemini, openai_compat, anthropic, elevenlabs, deepgram
    val modelId: String,
    val isFreeModel: Boolean = false,
    val isDefault: Boolean = false,
    val keyAlias: String = "",
    val hasApiKey: Boolean = false,
    val lastTestOk: Boolean? = null,
    val lastTestNote: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
    val isEnabled: Boolean = true,
    val pinOrder: Int? = null, // null = Available, 1..N = Pinned Priority 1..N
    val capabilitiesCsv: String = "",
    val verifiedModelsCsv: String = "",
    val lastLatencyMs: Long = 0L
)

@Entity(tableName = "memories")
data class MemoryItemEntity(
    @PrimaryKey val id: String,
    val label: String,
    val value: String,
    val category: String = "General",
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val category: String,
    val triggerExamples: String,
    val isEnabled: Boolean = true,
    val isBuiltIn: Boolean = true
)

@Entity(tableName = "knowledge_docs")
data class KnowledgeDocEntity(
    @PrimaryKey val id: String,
    val title: String,
    val mimeType: String,
    val sizeBytes: Long,
    val content: String,
    val chunkCount: Int,
    val addedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "studio_artifacts")
data class StudioArtifactEntity(
    @PrimaryKey val id: String,
    val studioType: String, // IMAGE, VIDEO, AUDIO, APP_WEB
    val mode: String, // Generate, Edit, TTS, Transcribe, App, Web
    val title: String,
    val prompt: String,
    val outputText: String,
    val mediaUri: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)
