package com.example

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.BackupManager
import com.example.core.NativeDeviceController
import com.example.core.ToolRegistry
import com.example.core.tools.ExecutionStatus
import com.example.core.tools.PlanStep
import com.example.data.db.JarvisDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ToolRegistryTest {
    private lateinit var context: Context
    private lateinit var db: JarvisDatabase
    private lateinit var registry: ToolRegistry

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = db.jarvisDao()
        val deviceController = NativeDeviceController(context)
        val backupManager = BackupManager(context, dao)
        registry = ToolRegistry.createDefault(context, deviceController, dao, backupManager) {}
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `registry loads all 32 unique tools and rejects duplicate ids`() {
        val specs = registry.allSpecs()
        assertEquals(32, specs.size)
        assertEquals(specs.size, specs.map { it.id }.distinct().size)
        val ids = specs.map { it.id }.toSet()
        assertTrue(ids.contains("ui.read_screen"))
        assertTrue(ids.contains("ui.click_text"))
        assertTrue(ids.contains("ui.type_text"))
        assertTrue(ids.contains("phone.call"))
        assertTrue(ids.contains("sms.send"))
        assertTrue(ids.contains("device.write_brightness"))

        val duplicate = object : com.example.core.tools.ToolHandler {
            override val spec = specs.first()
            override suspend fun execute(args: Map<String, String>) =
                com.example.core.tools.ToolResult(spec.id, true, ExecutionStatus.COMPLETED, "dup")
        }
        var threw = false
        try {
            registry.register(duplicate)
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected duplicate tool registration to throw", threw)
    }

    @Test
    fun `missing required parameters return validation error`() = runTest {
        val res = registry.execute(PlanStep("s1", "math.evaluate", emptyMap()))
        assertFalse(res.ok)
        assertEquals(ExecutionStatus.ERROR, res.status)
        assertTrue(res.summary.contains("Missing required parameter"))
    }

    @Test
    fun `user confirmation policy blocks external handoff without approval`() = runTest {
        val blocked = registry.execute(PlanStep("s1", "message.compose", mapOf("body" to "Hello"), approvalGranted = false))
        assertFalse(blocked.ok)
        assertEquals(ExecutionStatus.BLOCKED, blocked.status)
    }

    @Test
    fun `math evaluate executes offline without any api key`() = runTest {
        val res = registry.execute(PlanStep("s1", "math.evaluate", mapOf("expression" to "₹2,500 - 20% + 18% GST")))
        assertTrue(res.ok)
        assertEquals(ExecutionStatus.COMPLETED, res.status)
        assertEquals("2,360", res.data["value"])
    }

    @Test
    fun `document export writes verified pdf and exposes readable FileProvider uri`() = runTest {
        val res = registry.execute(
            PlanStep(
                stepId = "doc1",
                toolId = "document.export",
                args = mapOf(
                    "title" to "Jarvis Verification Report",
                    "body" to "Offline PDF generation check line 1.\nLine 2.",
                    "format" to "pdf"
                )
            )
        )
        assertTrue(res.summary, res.ok)
        assertEquals(ExecutionStatus.COMPLETED, res.status)
        assertNotNull(res.contentUri)
        assertTrue(res.contentUri!!.startsWith("content://"))

        val bytes = context.contentResolver.openInputStream(Uri.parse(res.contentUri))?.use { it.readBytes() }
        assertNotNull(bytes)
        val header = String(bytes!!.copyOfRange(0, minOf(5, bytes.size)), Charsets.US_ASCII)
        assertEquals("%PDF-", header)
    }
}
