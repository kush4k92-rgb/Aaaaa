package com.example.core.tools

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.AlarmClock
import androidx.core.content.FileProvider
import com.example.core.BackupManager
import com.example.data.db.JarvisDao
import com.example.data.db.ProjectEntity
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Registers file, vision, document export, handoff, backup, and project tools.
 * Uses scoped FileProvider content:// URIs for safe exports and sharing.
 */
object AgentDocumentTools {
    fun buildAll(
        context: Context,
        dao: JarvisDao,
        backupManager: BackupManager
    ): List<ToolHandler> = listOf(
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "vision.ocr",
                name = "Vision OCR",
                category = "Vision",
                description = "Extracts or prepares OCR text context from the active CameraX frame.",
                effect = ToolEffect.READ_ONLY,
                approval = ApprovalRequirement.POINT_OF_USE_PERMISSION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val frameNote = args["frameContext"].orEmpty().ifBlank { "No frame text captured yet." }
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Vision OCR context ready: $frameNote")
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "vision.describe",
                name = "Vision Describe",
                category = "Vision",
                description = "Packages CameraX frame metadata & tracking chip target for user-API multimodal Q&A.",
                effect = ToolEffect.NETWORK_AI,
                approval = ApprovalRequirement.POINT_OF_USE_PERMISSION,
                requiresApiKey = true
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val chip = args["chip"].orEmpty().ifBlank { "01 Frame" }
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Prepared vision target [$chip] for provider analysis.")
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "file.read",
                name = "Read Scoped File",
                category = "Files",
                description = "Reads text from a user-selected SAF URI or app-private export file.",
                effect = ToolEffect.READ_ONLY,
                params = listOf(ToolParamSpec("uri", "string", true, "content:// or private file path"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val uriStr = args["uri"].orEmpty()
                if (uriStr.isBlank()) return ToolResult(spec.id, false, ExecutionStatus.ERROR, "Missing file URI.")
                return runCatching {
                    val text = if (uriStr.startsWith("content://")) {
                        context.contentResolver.openInputStream(Uri.parse(uriStr))?.bufferedReader()?.use { it.readText() }.orEmpty()
                    } else {
                        val f = File(uriStr)
                        if (!f.exists()) error("File not found")
                        f.readText()
                    }
                    ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Read ${text.length} chars.", mapOf("content" to text.take(4000)))
                }.getOrElse { e ->
                    ToolResult(spec.id, false, ExecutionStatus.ERROR, "File read failed: ${e.localizedMessage}")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "file.write",
                name = "Write Scoped Export File",
                category = "Files",
                description = "Writes a file inside app-private exports/ and returns a FileProvider content:// URI.",
                effect = ToolEffect.LOCAL_MUTATION,
                params = listOf(
                    ToolParamSpec("filename", "string", true, "Target filename"),
                    ToolParamSpec("content", "string", true, "Text payload")
                )
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val safeName = sanitizeFilename(args["filename"].orEmpty().ifBlank { "jarvis_note_${System.currentTimeMillis()}.txt" })
                val content = args["content"].orEmpty()
                val file = File(ensureExportsDir(context), safeName)
                file.writeText(content, Charsets.UTF_8)
                val uri = getFileProviderUri(context, file)
                return ToolResult(spec.id, file.exists() && file.length() > 0, ExecutionStatus.COMPLETED, "Wrote ${file.name} (${file.length()} bytes).", contentUri = uri.toString())
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "document.export",
                name = "Export Readable Document",
                category = "Research",
                description = "Creates a real PDF, TXT, or MD document in exports/, verifies readability, and exposes a FileProvider URI.",
                effect = ToolEffect.LOCAL_MUTATION,
                params = listOf(
                    ToolParamSpec("title", "string", true, "Document title"),
                    ToolParamSpec("body", "string", true, "Document text"),
                    ToolParamSpec("format", "string", false, "pdf, txt, or md")
                )
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val title = args["title"].orEmpty().ifBlank { "JARVIS Document" }
                val body = args["body"].orEmpty().ifBlank { "Generated by JARVIS 2.0." }
                val format = args["format"].orEmpty().lowercase().ifBlank { "pdf" }
                val baseName = sanitizeFilename(title.lowercase().replace(" ", "_"))
                val outDir = ensureExportsDir(context)

                return runCatching {
                    val file = when (format) {
                        "txt", "md" -> {
                            val f = File(outDir, "${baseName}_${System.currentTimeMillis()}.$format")
                            f.writeText("# $title\n\n$body", Charsets.UTF_8)
                            check(f.exists() && f.readText().isNotBlank()) { "Exported text file failed reopen verification." }
                            f
                        }
                        else -> {
                            val f = File(outDir, "${baseName}_${System.currentTimeMillis()}.pdf")
                            writeVerifiedPdf(f, title, body)
                            f
                        }
                    }
                    val uri = getFileProviderUri(context, file)
                    ToolResult(
                        spec.id, true, ExecutionStatus.COMPLETED,
                        "Verified ${file.extension.uppercase()} export: ${file.name} (${file.length()} bytes).",
                        mapOf("filePath" to file.absolutePath),
                        contentUri = uri.toString()
                    )
                }.getOrElse { e ->
                    ToolResult(spec.id, false, ExecutionStatus.ERROR, "Document export failed: ${e.localizedMessage}")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "message.compose",
                name = "Compose Message",
                category = "Device",
                description = "Opens SMS/messaging composer with prefilled recipient & body (HandedOff, never auto-sent).",
                effect = ToolEffect.EXTERNAL_HANDOFF,
                approval = ApprovalRequirement.USER_CONFIRMATION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val to = args["to"].orEmpty()
                val body = args["body"].orEmpty()
                return runCatching {
                    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(to)}")).apply {
                        putExtra("sms_body", body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    ToolResult(spec.id, true, ExecutionStatus.HANDED_OFF, "Handed off message draft to messaging app (not auto-sent).")
                }.getOrElse { e ->
                    ToolResult(spec.id, false, ExecutionStatus.ERROR, "No messaging app available: ${e.localizedMessage}")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "share.prepare",
                name = "Prepare Share Sheet",
                category = "Files",
                description = "Creates a scoped Android Share Sheet intent with FileProvider URI or text.",
                effect = ToolEffect.EXTERNAL_HANDOFF
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val uriStr = args["uri"].orEmpty()
                val text = args["text"].orEmpty()
                return runCatching {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        if (uriStr.isNotBlank()) {
                            val uri = Uri.parse(uriStr)
                            type = context.contentResolver.getType(uri) ?: "*/*"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } else {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                    }
                    val chooser = Intent.createChooser(sendIntent, "Share via JARVIS 2.0").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (uriStr.isNotBlank()) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(chooser)
                    ToolResult(spec.id, true, ExecutionStatus.HANDED_OFF, "Share sheet handed off with scoped permissions.")
                }.getOrElse { e ->
                    ToolResult(spec.id, false, ExecutionStatus.ERROR, "Share handoff failed: ${e.localizedMessage}")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "timer.prepare",
                name = "Prepare Timer",
                category = "Device",
                description = "Hands off timer creation to Android Clock app.",
                effect = ToolEffect.EXTERNAL_HANDOFF,
                params = listOf(ToolParamSpec("seconds", "int", true, "Duration in seconds"))
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val seconds = args["seconds"]?.toIntOrNull()?.coerceAtLeast(1) ?: 60
                val label = args["label"].orEmpty().ifBlank { "JARVIS Timer" }
                return runCatching {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                        putExtra(AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    ToolResult(spec.id, true, ExecutionStatus.HANDED_OFF, "Handed off ${seconds}s timer \"$label\" to Clock app.")
                }.getOrElse { e ->
                    ToolResult(spec.id, false, ExecutionStatus.ERROR, "Unable to hand off timer: ${e.localizedMessage}")
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "backup.export",
                name = "Export Portable Backup",
                category = "Backup",
                description = "Exports portable Room archive (excluding API keys) via FileProvider or SAF folder.",
                effect = ToolEffect.LOCAL_MUTATION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val folderUri = args["folderUri"].orEmpty()
                return if (folderUri.isNotBlank()) {
                    val res = backupManager.exportArchiveToFolder(folderUri)
                    res.fold(
                        onSuccess = { ToolResult(spec.id, true, ExecutionStatus.COMPLETED, it) },
                        onFailure = { ToolResult(spec.id, false, ExecutionStatus.ERROR, it.localizedMessage ?: "Export failed") }
                    )
                } else {
                    val res = backupManager.exportArchiveToPrivateFile()
                    res.fold(
                        onSuccess = { file ->
                            val uri = getFileProviderUri(context, file)
                            ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Verified portable archive ${file.name} (${file.length()} bytes).", contentUri = uri.toString())
                        },
                        onFailure = { ToolResult(spec.id, false, ExecutionStatus.ERROR, it.localizedMessage ?: "Export failed") }
                    )
                }
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "project.generate",
                name = "Generate Studio Project",
                category = "Studios",
                description = "Persists generated App & Web Studio UI Design Code and Complete Source Code into Room DB.",
                effect = ToolEffect.LOCAL_MUTATION,
                requiresApiKey = true
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val title = args["title"].orEmpty().ifBlank { "Studio Project" }
                val studioType = args["studioType"].orEmpty().ifBlank { "APP_WEB" }
                val uiCode = args["uiDesignCode"].orEmpty()
                val fullCode = args["completeSourceCode"].orEmpty()
                val entity = ProjectEntity(
                    id = UUID.randomUUID().toString(),
                    title = title,
                    studioType = studioType,
                    description = args["description"].orEmpty(),
                    uiDesignCode = uiCode,
                    completeSourceCode = fullCode
                )
                dao.upsertProject(entity)
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Saved project \"$title\".", mapOf("projectId" to entity.id))
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "project.patch",
                name = "Patch Studio Project",
                category = "Studios",
                description = "Updates UI Design Code or Complete Source Code on an existing saved project.",
                effect = ToolEffect.LOCAL_MUTATION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val id = args["projectId"].orEmpty()
                val existing = dao.getAllProjectsOnce().firstOrNull { it.id == id }
                    ?: return ToolResult(spec.id, false, ExecutionStatus.ERROR, "Project $id not found.")
                val updated = existing.copy(
                    uiDesignCode = args["uiDesignCode"]?.ifBlank { existing.uiDesignCode } ?: existing.uiDesignCode,
                    completeSourceCode = args["completeSourceCode"]?.ifBlank { existing.completeSourceCode } ?: existing.completeSourceCode,
                    updatedAt = System.currentTimeMillis()
                )
                dao.upsertProject(updated)
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Patched project \"${updated.title}\".")
            }
        },
        object : ToolHandler {
            override val spec = ToolSpec(
                id = "project.export",
                name = "Export Project ZIP",
                category = "Studios",
                description = "Packages project UI Design Code and Complete Source Code into a verified ZIP via FileProvider.",
                effect = ToolEffect.LOCAL_MUTATION
            )
            override suspend fun execute(args: Map<String, String>): ToolResult {
                val title = sanitizeFilename(args["title"].orEmpty().ifBlank { "jarvis_project" })
                val uiCode = args["uiDesignCode"].orEmpty()
                val fullCode = args["completeSourceCode"].orEmpty()
                val zipFile = File(ensureExportsDir(context), "${title}_${System.currentTimeMillis()}.zip")
                ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                    zos.putNextEntry(ZipEntry("ui_design_code.txt"))
                    zos.write(uiCode.ifBlank { "// Empty UI design code" }.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("complete_source_code.txt"))
                    zos.write(fullCode.ifBlank { "// Empty complete source code" }.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                }
                check(zipFile.exists() && zipFile.length() > 0) { "ZIP verification failed." }
                val uri = getFileProviderUri(context, zipFile)
                return ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "Exported ${zipFile.name} (${zipFile.length()} bytes).", contentUri = uri.toString())
            }
        }
    )

    fun ensureExportsDir(context: Context): File =
        File(context.cacheDir, "exports").apply { if (!exists()) mkdirs() }

    fun getFileProviderUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    private fun sanitizeFilename(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "jarvis_export" }

    private fun writeVerifiedPdf(file: File, title: String, body: String) {
        val nativeOk = runCatching {
            val pdf = PdfDocument()
            try {
                val pageInfo = PdfDocument.PageInfo.Builder(595, 842, 1).create()
                val page = pdf.startPage(pageInfo)
                val canvas = page.canvas
                val titlePaint = Paint().apply { textSize = 18f; isFakeBoldText = true }
                val bodyPaint = Paint().apply { textSize = 12f }
                canvas.drawText(title, 40f, 56f, titlePaint)
                var y = 88f
                body.lines().forEach { line ->
                    if (y < 800f) {
                        canvas.drawText(line.take(90), 40f, y, bodyPaint)
                        y += 18f
                    }
                }
                pdf.finishPage(page)
                FileOutputStream(file).use { pdf.writeTo(it) }
            } finally {
                runCatching { pdf.close() }
            }
        }.isSuccess

        if (!nativeOk || !file.exists() || file.length() <= 20) {
            writeMinimalValidPdf(file, title, body)
        }

        // Reopen and verify PDF signature & non-empty size
        val header = file.inputStream().use { ins ->
            val buf = ByteArray(5)
            val n = ins.read(buf)
            if (n == 5) String(buf, Charsets.US_ASCII) else ""
        }
        check(file.exists() && file.length() > 20 && header == "%PDF-") {
            "PDF reopen verification failed."
        }
    }

    private fun writeMinimalValidPdf(file: File, title: String, body: String) {
        fun esc(s: String): String = s
            .replace("\\", "\\\\")
            .replace("(", "\\(")
            .replace(")", "\\)")
            .replace(Regex("[^\\x20-\\x7E]"), " ")

        val contentOps = buildString {
            append("BT\n/F1 16 Tf\n40 780 Td\n(").append(esc(title.take(80))).append(") Tj\n")
            append("/F1 11 Tf\n0 -24 Td\n")
            body.lines().take(36).forEach { line ->
                append("(").append(esc(line.take(90))).append(") Tj\n0 -16 Td\n")
            }
            append("ET\n")
        }
        val streamBytes = contentOps.toByteArray(Charsets.US_ASCII)
        val objs = listOf(
            "1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n",
            "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n",
            "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>\nendobj\n",
            "4 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n",
            "5 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n${contentOps}endstream\nendobj\n"
        )
        val sb = StringBuilder("%PDF-1.4\n")
        val offsets = mutableListOf<Int>()
        for (o in objs) {
            offsets.add(sb.length)
            sb.append(o)
        }
        val xrefPos = sb.length
        sb.append("xref\n0 ${objs.size + 1}\n0000000000 65535 f \n")
        for (off in offsets) {
            sb.append(String.format(java.util.Locale.US, "%010d 00000 n \n", off))
        }
        sb.append("trailer\n<< /Size ${objs.size + 1} /Root 1 0 R >>\nstartxref\n$xrefPos\n%%EOF\n")
        file.writeBytes(sb.toString().toByteArray(Charsets.US_ASCII))
    }
}
