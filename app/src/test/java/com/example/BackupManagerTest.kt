package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.BackupManager
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.JarvisDatabase
import com.example.data.db.MemoryItemEntity
import com.example.data.db.ProjectEntity
import com.example.data.db.ProviderProfileEntity
import com.example.data.db.TaskEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupManagerTest {
    private lateinit var context: Context
    private lateinit var db: JarvisDatabase
    private lateinit var backupManager: BackupManager

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        backupManager = BackupManager(context, db.jarvisDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `zip export round-trip restores records and excludes secrets and temp threads`() = runTest {
        val dao = db.jarvisDao()
        dao.upsertThread(ChatThreadEntity(id = "t_main", title = "Work Thread", lastMessagePreview = "Hello"))
        dao.insertMessage(ChatMessageEntity(id = "m1", threadId = "t_main", role = "user", content = "Hello JARVIS"))
        dao.upsertThread(ChatThreadEntity(id = "temp_ephemeral", title = "Temp", lastMessagePreview = "Ping"))
        dao.upsertProject(ProjectEntity(id = "proj1", title = "JARVIS UI", studioType = "APP_WEB", description = "Compose"))
        dao.upsertTask(TaskEntity(id = "task1", title = "Ship release", isCompleted = false))
        dao.upsertMemory(MemoryItemEntity(id = "mem1", label = "Language", value = "Hinglish"))
        dao.upsertProvider(
            ProviderProfileEntity(
                id = "prov1",
                name = "OpenAI",
                tabType = "DIRECT",
                vendor = "OpenAI",
                baseUrl = "https://api.openai.com/v1",
                protocol = "openai_compat",
                modelId = "gpt-4o-mini",
                keyAlias = "provider_key_prov1",
                hasApiKey = true
            )
        )
        context.getSharedPreferences("jarvis_secure_vault", Context.MODE_PRIVATE)
            .edit().putString("provider_key_prov1", "sk-secret-value-must-never-export").commit()

        val zipFile = backupManager.exportArchiveToPrivateFile().getOrThrow()
        assertTrue(zipFile.exists())
        val zipBytes = zipFile.readBytes()

        val staged = backupManager.stageImportFromBytes(zipBytes).getOrThrow()
        assertEquals(1, staged.threadCount) // temp_ephemeral excluded
        assertEquals(1, staged.messageCount)
        assertEquals(1, staged.projectCount)
        assertEquals(1, staged.taskCount)
        assertEquals(1, staged.memoryCount)
        assertFalse(staged.rawJson.contains("sk-secret-value-must-never-export"))
        assertFalse(staged.rawJson.contains("provider_key_prov1"))
        assertFalse(staged.rawJson.contains("temp_ephemeral"))

        // Clear records and restore from verified staged import
        dao.deleteThread("t_main")
        dao.deleteProject("proj1")
        dao.deleteTask("task1")
        dao.clearMemories()
        assertEquals(0, dao.getAllProjectsOnce().size)

        backupManager.applyStagedImport(staged).getOrThrow()
        assertEquals(1, dao.getAllProjectsOnce().size)
        assertEquals("JARVIS UI", dao.getAllProjectsOnce().first().title)
        assertEquals(1, dao.getAllTasksOnce().size)
        assertEquals(1, dao.getAllMemoriesOnce().size)
    }

    @Test
    fun `corrupt archive import is rejected without wiping existing room data`() = runTest {
        val dao = db.jarvisDao()
        dao.upsertTask(TaskEntity(id = "keep_task", title = "Must survive corrupt import"))

        val corruptZip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x01, 0x02)
        val res = backupManager.stageImportFromBytes(corruptZip)
        assertTrue(res.isFailure)

        val tamperedJson = """{"format":"jarvis_2_portable_backup","sha256":"deadbeef","data":{"threads":[]}}"""
        val tamperedRes = backupManager.stageImportFromBytes(tamperedJson.toByteArray(Charsets.UTF_8))
        assertTrue(tamperedRes.isFailure)

        assertEquals(1, dao.getAllTasksOnce().size)
        assertEquals("Must survive corrupt import", dao.getAllTasksOnce().first().title)
    }

    @Test
    fun `restored attachment paths remap to current device filesDir and reject traversal`() {
        val remapped = backupManager.remapRestoredAttachmentUri("file:///data/user/0/com.old.pkg/files/attachments/photo.png")
        assertEquals("file://${context.filesDir.absolutePath}/attachments/photo.png", remapped)

        val remappedPlain = backupManager.remapRestoredAttachmentUri("/data/user/0/com.old.pkg/files/audio/clip.mp3")
        assertEquals("${context.filesDir.absolutePath}/audio/clip.mp3", remappedPlain)

        assertEquals(null, backupManager.remapRestoredAttachmentUri("file:///data/user/0/com.old.pkg/files/../../etc/passwd"))
        assertEquals("https://example.com/image.png", backupManager.remapRestoredAttachmentUri("https://example.com/image.png"))
    }
}
