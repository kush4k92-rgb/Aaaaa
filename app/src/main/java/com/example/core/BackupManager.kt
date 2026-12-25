package com.example.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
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
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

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
 * Portable backup & staged restore manager using Storage Access Framework and FileProvider.
 * - Normal Room DB saves always stay active independently of Auto Backup.
 * - Never exports API keys, Android Keystore secrets, or temporary/ephemeral threads.
 * - Stages exports and verifies SHA-256 checksum & readability before promoting/keeping previous archive.
 * - Rejects corrupt ZIP/JSON imports cleanly without wiping existing Room data.
 */
class BackupManager(private val context: Context, private val dao: JarvisDao) {

    suspend fun getSummary(): BackupSummary = withContext(Dispatchers.IO) {
        val threads = dao.getAllThreadsOnce().filterNot { isTemporaryThread(it) }
        val validIds = threads.map { it.id }.toSet()
        val messages = dao.getAllMessagesOnce().filter { it.threadId in validIds }
        BackupSummary(
            threadCount = threads.size,
            messageCount = messages.size,
            projectCount = dao.getAllProjectsOnce().size,
            taskCount = dao.getAllTasksOnce().size,
            memoryCount = dao.getAllMemoriesOnce().size,
            skillCount = dao.getAllSkillsOnce().size,
            knowledgeCount = dao.getAllKnowledgeDocsOnce().size
        )
    }

    suspend fun buildVerifiedArchiveBytes(): Pair<ByteArray, String> = withContext(Dispatchers.IO) {
        val payload = buildJsonPayload()
        val checksum = sha256(payload)
        val envelope = JSONObject()
            .put("format", "jarvis_2_portable_backup")
            .put("version", 2)
            .put("exportedAt", System.currentTimeMillis())
            .put("excludesSecrets", true)
            .put("sha256", checksum)
            .put("data", JSONObject(payload))
        envelope.toString(2).toByteArray(Charsets.UTF_8) to checksum
    }

    suspend fun exportArchiveToPrivateFile(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val backupDir = File(context.filesDir, "backups").apply { if (!exists()) mkdirs() }
            val (bytes, checksum) = buildVerifiedArchiveBytes()
            val stagingFile = File(backupDir, "jarvis2_backup.staging.zip")
            val verifiedFile = File(backupDir, "jarvis2_backup_latest.zip")

            ZipOutputStream(FileOutputStream(stagingFile)).use { zos ->
                zos.putNextEntry(ZipEntry("backup.json"))
                zos.write(bytes)
                zos.closeEntry()
            }

            // Verify staged ZIP readability & checksum before promotion
            val readBack = readBackupJsonFromZipBytes(stagingFile.readBytes())
                ?: error("Staged ZIP archive readability check failed.")
            val root = JSONObject(readBack)
            val actualHash = sha256(root.getJSONObject("data").toString())
            check(root.optString("sha256") == checksum && actualHash == checksum) {
                "Staged archive checksum mismatch."
            }

            if (verifiedFile.exists()) {
                val previous = File(backupDir, "jarvis2_backup_previous.zip")
                verifiedFile.copyTo(previous, overwrite = true)
            }
            check(stagingFile.renameTo(verifiedFile)) { "Failed to promote staged backup." }
            verifiedFile
        }
    }

    fun getExportFileProviderUri(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    suspend fun exportArchiveToFolder(treeUriString: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val treeUri = Uri.parse(treeUriString)
            val (bytes, checksum) = buildVerifiedArchiveBytes()
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

            val stagingName = "jarvis2_backup_${System.currentTimeMillis()}.staging.json"
            val stagingUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                "application/json",
                stagingName
            ) ?: error("Unable to create staging file in selected SAF folder.")

            context.contentResolver.openOutputStream(stagingUri)?.use { out ->
                out.write(bytes)
            } ?: error("Unable to write staging archive to selected SAF folder.")

            // Reopen and verify readability + SHA-256 before renaming to verified archive
            val readBack = context.contentResolver.openInputStream(stagingUri)?.use {
                String(it.readBytes(), Charsets.UTF_8)
            } ?: error("Unable to reopen staged SAF backup for verification.")
            val parsed = JSONObject(readBack)
            val actualHash = sha256(parsed.getJSONObject("data").toString())
            check(parsed.optString("sha256") == checksum && actualHash == checksum) {
                "SAF staged backup checksum verification failed."
            }

            val finalName = "jarvis2_backup_${System.currentTimeMillis()}.json"
            runCatching {
                DocumentsContract.renameDocument(context.contentResolver, stagingUri, finalName)
            }

            "Exported $finalName (SHA-256 ${checksum.take(10)} verified, secrets excluded)."
        }
    }

    suspend fun stageImport(uri: Uri): Result<StagedImport> = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val bos = ByteArrayOutputStream()
                input.copyTo(bos)
                bos.toByteArray()
            } ?: error("Unable to read selected backup file.")
            stageImportFromBytes(bytes).getOrThrow()
        }
    }

    suspend fun stageImportFromBytes(bytes: ByteArray): Result<StagedImport> = withContext(Dispatchers.IO) {
        runCatching {
            val rawText = if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte()) {
                readBackupJsonFromZipBytes(bytes) ?: error("Corrupt ZIP archive: missing or unreadable backup.json.")
            } else {
                String(bytes, Charsets.UTF_8)
            }

            val envelope = JSONObject(rawText)
            if (envelope.optString("format") != "jarvis_2_portable_backup") {
                error("Invalid archive format.")
            }
            val data = envelope.getJSONObject("data")
            val dataStr = data.toString()
            val expectedHash = envelope.optString("sha256")
            val actualHash = sha256(dataStr)
            if (expectedHash.isNotBlank() && expectedHash != actualHash) {
                error("Archive integrity check failed (checksum mismatch). Existing data untouched.")
            }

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
                checksum = actualHash.take(12),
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
                            attachmentLabel = o.optString("attachmentLabel").ifBlank { null },
                            attachmentUri = remapRestoredAttachmentUri(o.optString("attachmentUri")),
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
                            previewUri = remapRestoredAttachmentUri(o.optString("previewUri")),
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

    private fun readBackupJsonFromZipBytes(zipBytes: ByteArray): String? = runCatching {
        ZipInputStream(zipBytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name == "backup.json") {
                    return@runCatching zis.readBytes().toString(Charsets.UTF_8)
                }
                entry = zis.nextEntry
            }
            null
        }
    }.getOrNull()

    private fun isTemporaryThread(thread: ChatThreadEntity): Boolean =
        thread.id.startsWith("temp_") || thread.id == "ping" || thread.lastMessagePreview.isBlank()

    private suspend fun buildJsonPayload(): String {
        val root = JSONObject()
        val persistedThreads = dao.getAllThreadsOnce().filterNot { isTemporaryThread(it) }
        val validThreadIds = persistedThreads.map { it.id }.toSet()

        val threads = JSONArray().apply {
            persistedThreads.forEach { t ->
                put(JSONObject().put("id", t.id).put("title", t.title).put("lastMessagePreview", t.lastMessagePreview).put("createdAt", t.createdAt).put("updatedAt", t.updatedAt))
            }
        }
        val messages = JSONArray().apply {
            dao.getAllMessagesOnce().filter { it.threadId in validThreadIds }.forEach { m ->
                put(
                    JSONObject()
                        .put("id", m.id)
                        .put("threadId", m.threadId)
                        .put("role", m.role)
                        .put("content", m.content)
                        .put("sourceMode", m.sourceMode)
                        .put("toolName", m.toolName.orEmpty())
                        .put("executionStatus", m.executionStatus.orEmpty())
                        .put("attachmentLabel", m.attachmentLabel.orEmpty())
                        .put("attachmentUri", m.attachmentUri.orEmpty())
                        .put("timestamp", m.timestamp)
                )
            }
        }
        val projects = JSONArray().apply {
            dao.getAllProjectsOnce().forEach { p ->
                put(
                    JSONObject()
                        .put("id", p.id)
                        .put("title", p.title)
                        .put("studioType", p.studioType)
                        .put("description", p.description)
                        .put("uiDesignCode", p.uiDesignCode)
                        .put("completeSourceCode", p.completeSourceCode)
                        .put("previewUri", p.previewUri.orEmpty())
                        .put("createdAt", p.createdAt)
                        .put("updatedAt", p.updatedAt)
                )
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

    internal fun remapRestoredAttachmentUri(raw: String?): String? {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return null
        val isFileScheme = clean.startsWith("file://")
        val path = if (isFileScheme) clean.removePrefix("file://") else clean
        val marker = "/files/"
        val idx = path.indexOf(marker)
        return if (idx >= 0 && (isFileScheme || path.startsWith("/data/") || path.startsWith("/storage/"))) {
            val relative = path.substring(idx + marker.length).trimStart('/')
            if (relative.isEmpty() || relative.contains("..")) return null
            val remapped = File(context.filesDir, relative)
            if (isFileScheme) "file://${remapped.absolutePath}" else remapped.absolutePath
        } else {
            clean
        }
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
