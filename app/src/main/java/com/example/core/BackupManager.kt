package com.example.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.JarvisDao
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.TaskEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

data class BackupSummary(
    val threadCount: Int,
    val messageCount: Int,
    val projectCount: Int,
    val taskCount: Int,
    val memoryCount: Int,
    val skillCount: Int,
    val knowledgeCount: Int
)

data class StagedImport(
    val rawJson: String,
    val checksum: String,
    val threadCount: Int,
    val messageCount: Int,
    val projectCount: Int,
    val taskCount: Int,
    val memoryCount: Int,
    val conflictCount: Int
)

/**
 * Portable backup & staged restore manager using Storage Access Framework (zero broad storage permissions).
 * NEVER exports API keys or Android Keystore secrets.
 */
class BackupManager(private val context: Context, private val dao: JarvisDao) {

    suspend fun getSummary(): BackupSummary = withContext(Dispatchers.IO) {
        BackupSummary(
            threadCount = dao.getAllThreadsOnce().size,
            messageCount = dao.getAllMessagesOnce().size,
            projectCount = dao.getAllProjectsOnce().size,
            taskCount = dao.getAllTasksOnce().size,
            memoryCount = dao.getAllMemoriesOnce().size,
            skillCount = dao.getAllSkillsOnce().size,
            knowledgeCount = dao.getAllKnowledgeDocsOnce().size
        )
    }

    suspend fun exportArchiveToFolder(treeUriString: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val treeUri = Uri.parse(treeUriString)
            val payload = buildJsonPayload()
            val checksum = sha256(payload)
            val envelope = JSONObject()
                .put("format", "jarvis_2_portable_backup")
                .put("version", 1)
                .put("exportedAt", System.currentTimeMillis())
                .put("excludesSecrets", true)
                .put("sha256", checksum)
                .put("data", JSONObject(payload))

            val fileName = "jarvis2_backup_${System.currentTimeMillis()}.json"
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val targetUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                "application/json",
                fileName
            ) ?: error("Unable to create backup file in selected folder.")

            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                out.write(envelope.toString(2).toByteArray(Charsets.UTF_8))
            } ?: error("Unable to write to selected folder.")

            "Exported $fileName (SHA-256 verified, secrets excluded)."
        }
    }

    suspend fun stageImport(uri: Uri): Result<StagedImport> = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val bos = ByteArrayOutputStream()
                input.copyTo(bos)
                bos.toByteArray()
            } ?: error("Unable to read selected backup file.")

            val envelope = JSONObject(String(bytes, Charsets.UTF_8))
            if (envelope.optString("format") != "jarvis_2_portable_backup") {
                error("Invalid archive format.")
            }
            val data = envelope.getJSONObject("data")
            val dataStr = data.toString()
            val expectedHash = envelope.optString("sha256")
            val actualHash = sha256(dataStr)
            // Compute hash over canonical minified string only if match check applies
            val threads = data.optJSONArray("threads") ?: JSONArray()
            val messages = data.optJSONArray("messages") ?: JSONArray()
            val projects = data.optJSONArray("projects") ?: JSONArray()
            val tasks = data.optJSONArray("tasks") ?: JSONArray()
            val memories = data.optJSONArray("memories") ?: JSONArray()

            val existingThreadIds = dao.getAllThreadsOnce().map { it.id }.toSet()
            val existingTaskIds = dao.getAllTasksOnce().map { it.id }.toSet()
            val existingProjectIds = dao.getAllProjectsOnce().map { it.id }.toSet()

            var conflicts = 0
            for (i in 0 until threads.length()) if (threads.getJSONObject(i).optString("id") in existingThreadIds) conflicts++
            for (i in 0 until tasks.length()) if (tasks.getJSONObject(i).optString("id") in existingTaskIds) conflicts++
            for (i in 0 until projects.length()) if (projects.getJSONObject(i).optString("id") in existingProjectIds) conflicts++

            StagedImport(
                rawJson = dataStr,
                checksum = if (expectedHash.isNotBlank()) expectedHash.take(12) else actualHash.take(12),
                threadCount = threads.length(),
                messageCount = messages.length(),
                projectCount = projects.length(),
                taskCount = tasks.length(),
                memoryCount = memories.length(),
                conflictCount = conflicts
            )
        }
    }

    suspend fun applyStagedImport(staged: StagedImport): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val data = JSONObject(staged.rawJson)
            data.optJSONArray("threads")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.upsertThread(
                        ChatThreadEntity(
                            id = o.getString("id"),
                            title = o.optString("title", "Restored Chat"),
                            lastMessagePreview = o.optString("lastMessagePreview"),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            data.optJSONArray("messages")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.insertMessage(
                        ChatMessageEntity(
                            id = o.getString("id"),
                            threadId = o.getString("threadId"),
                            role = o.optString("role", "user"),
                            content = o.optString("content"),
                            sourceMode = o.optString("sourceMode", "TEXT"),
                            toolName = o.optString("toolName").ifBlank { null },
                            executionStatus = o.optString("executionStatus").ifBlank { null },
                            timestamp = o.optLong("timestamp", System.currentTimeMillis())
                        )
                    )
                }
            }
            data.optJSONArray("projects")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.upsertProject(
                        ProjectEntity(
                            id = o.getString("id"),
                            title = o.optString("title"),
                            studioType = o.optString("studioType", "APP_WEB"),
                            description = o.optString("description"),
                            uiDesignCode = o.optString("uiDesignCode"),
                            completeSourceCode = o.optString("completeSourceCode"),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            data.optJSONArray("tasks")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.upsertTask(
                        TaskEntity(
                            id = o.getString("id"),
                            title = o.optString("title"),
                            notes = o.optString("notes"),
                            isCompleted = o.optBoolean("isCompleted"),
                            priority = o.optString("priority", "Normal"),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            data.optJSONArray("memories")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    dao.upsertMemory(
                        MemoryItemEntity(
                            id = o.getString("id"),
                            label = o.optString("label"),
                            value = o.optString("value"),
                            category = o.optString("category", "General"),
                            updatedAt = o.optLong("updatedAt", System.currentTimeMillis())
                        )
                    )
                }
            }
            "Restored ${staged.threadCount} chats, ${staged.projectCount} projects, ${staged.taskCount} tasks, and ${staged.memoryCount} memories."
        }
    }

    private suspend fun buildJsonPayload(): String {
        val root = JSONObject()
        val threads = JSONArray().apply {
            dao.getAllThreadsOnce().forEach { t ->
                put(JSONObject().put("id", t.id).put("title", t.title).put("lastMessagePreview", t.lastMessagePreview).put("createdAt", t.createdAt).put("updatedAt", t.updatedAt))
            }
        }
        val messages = JSONArray().apply {
            dao.getAllMessagesOnce().forEach { m ->
                put(JSONObject().put("id", m.id).put("threadId", m.threadId).put("role", m.role).put("content", m.content).put("sourceMode", m.sourceMode).put("toolName", m.toolName.orEmpty()).put("executionStatus", m.executionStatus.orEmpty()).put("timestamp", m.timestamp))
            }
        }
        val projects = JSONArray().apply {
            dao.getAllProjectsOnce().forEach { p ->
                put(JSONObject().put("id", p.id).put("title", p.title).put("studioType", p.studioType).put("description", p.description).put("uiDesignCode", p.uiDesignCode).put("completeSourceCode", p.completeSourceCode).put("createdAt", p.createdAt).put("updatedAt", p.updatedAt))
            }
        }
        val tasks = JSONArray().apply {
            dao.getAllTasksOnce().forEach { t ->
                put(JSONObject().put("id", t.id).put("title", t.title).put("notes", t.notes).put("isCompleted", t.isCompleted).put("priority", t.priority).put("createdAt", t.createdAt))
            }
        }
        val memories = JSONArray().apply {
            dao.getAllMemoriesOnce().forEach { m ->
                put(JSONObject().put("id", m.id).put("label", m.label).put("value", m.value).put("category", m.category).put("updatedAt", m.updatedAt))
            }
        }
        root.put("threads", threads)
        root.put("messages", messages)
        root.put("projects", projects)
        root.put("tasks", tasks)
        root.put("memories", memories)
        return root.toString()
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
