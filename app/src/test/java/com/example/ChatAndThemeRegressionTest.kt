package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.ui.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.AiProviderClient
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.JarvisDatabase
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.ui.theme.JarvisBgDark
import com.example.ui.theme.JarvisCyan
import com.example.ui.theme.JarvisSurfaceDark
import com.example.ui.theme.ThemeMode
import com.example.ui.vm.ChatSessionViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.robolectric.Shadows
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatAndThemeRegressionTest {
    private lateinit var context: Context
    private lateinit var db: JarvisDatabase

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `settings default to dark navy theme and localOnly OFF`() {
        val defaults = JarvisSettings()
        assertFalse(defaults.localOnly)
        assertFalse(defaults.localOnlyMode)
        assertEquals("DARK", defaults.themeMode)
        assertEquals(ThemeMode.DARK, ThemeMode.fromName(defaults.themeMode))

        assertEquals(Color(0xFF080E1A), JarvisBgDark)
        assertEquals(Color(0xFF101C2D), JarvisSurfaceDark)
        assertEquals(Color(0xFF32DFF5), JarvisCyan)
    }

    @Test
    fun `upserting existing chat thread preserves child messages without cascade delete`() = runTest {
        val dao = db.jarvisDao()
        val tid = "thread_preserve"
        dao.upsertThread(ChatThreadEntity(id = tid, title = "Initial"))
        dao.insertMessage(ChatMessageEntity(id = "u1", threadId = tid, role = "user", content = "Hello JARVIS", timestamp = 100L))
        dao.upsertThread(ChatThreadEntity(id = tid, title = "Hello JARVIS", lastMessagePreview = "Hello JARVIS", updatedAt = 101L))
        dao.insertMessage(ChatMessageEntity(id = "a1", threadId = tid, role = "assistant", content = "Online.", timestamp = 102L))
        dao.upsertThread(ChatThreadEntity(id = tid, title = "Hello JARVIS", lastMessagePreview = "Online.", updatedAt = 103L))

        val msgs = dao.observeMessages(tid).first()
        assertEquals(2, msgs.size)
        assertEquals("Hello JARVIS", msgs[0].content)
        assertEquals("Online.", msgs[1].content)
    }

    @Test
    fun `submitUserInput emits user message and assistant error bubble when no provider is configured`() = runBlocking {
        val app = context.applicationContext as Application
        val jarvisApp = app as JarvisApp
        jarvisApp.settingsStore.update { it.copy(localOnly = false) }
        val vm = ChatSessionViewModel(app)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        vm.startNewChat()
        repeat(5) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }

        vm.submitUserInput("Explain quantum entanglement simply", sourceMode = "TEXT")

        var collected: List<ChatMessageEntity> = emptyList()
        repeat(30) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            collected = vm.activeMessages.value
            if (collected.size >= 2) return@repeat
            Thread.sleep(30)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        collected = vm.activeMessages.value

        assertTrue("Expected user message to appear immediately, got=$collected", collected.any { it.role == "user" && it.content.contains("quantum entanglement") })
        assertTrue("Expected assistant guidance bubble when no provider is configured, got=$collected", collected.any { it.role == "assistant" && it.content.contains("AI Providers") })
    }

    @Test
    fun `normalizeBaseUrl strips endpoint suffixes and localOnly OFF permits external provider`() = runTest {
        val client = AiProviderClient()
        assertEquals("https://api.openai.com/v1", client.normalizeBaseUrl("https://api.openai.com/v1/chat/completions"))
        assertEquals("https://api.anthropic.com/v1", client.normalizeBaseUrl("https://api.anthropic.com/v1/messages"))

        val cloud = ProviderProfileEntity(
            id = "p1",
            name = "OpenAI",
            tabType = "DIRECT",
            vendor = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            protocol = "openai_compat",
            modelId = "gpt-4o-mini",
            isFreeModel = false
        )
        assertNull(client.validateRoutingPolicy(cloud, freeModelsOnly = false, localOnly = false))
        assertNotNull(client.validateRoutingPolicy(cloud, freeModelsOnly = false, localOnly = true))
    }
}
