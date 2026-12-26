package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.SpeechSessionController
import com.example.core.voice.SentenceChunker
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceSessionOrchestrator
import com.example.core.voice.VoiceSessionState
import com.example.data.db.ChatMessageEntity
import com.example.data.db.ChatThreadEntity
import com.example.data.db.JarvisDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSpeedAndRaceGuardTest {

    @Test
    fun `sentence chunker preserves URLs versions and decimals without false splits`() {
        val chunker = SentenceChunker()
        val out = mutableListOf<String>()
        out += chunker.append("Open google.com or v1.2 for pi=3.14 ")
        assertTrue("Must NOT split inside URL, version, or decimal: $out", out.isEmpty())

        out += chunker.append("today. Next step!")
        out += chunker.flush()
        assertEquals(
            listOf(
                "Open google.com or v1.2 for pi=3.14 today.",
                "Next step!"
            ),
            out
        )
    }

    @Test
    fun `orchestrator monotonic sessionId rejects stale errors from prior stopped session`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val orchestrator = VoiceSessionOrchestrator(
            ownScope = scope,
            connectingTimeoutMs = 0L,
            transcribingTimeoutMs = 0L,
            thinkingTimeoutMs = 0L,
            delayFn = { }
        )

        orchestrator.startSession(starter = {}, stopper = {})
        val firstSessionId = orchestrator.currentSessionId()
        orchestrator.onStateUpdate(VoiceSessionState.LISTENING, sessionId = firstSessionId)
        assertEquals(VoiceSessionState.LISTENING, orchestrator.state.value)

        // User stops and immediately restarts a fresh session
        orchestrator.stop()
        orchestrator.startSession(starter = {}, stopper = {})
        val secondSessionId = orchestrator.currentSessionId()
        assertTrue(secondSessionId > firstSessionId)
        orchestrator.onStateUpdate(VoiceSessionState.LISTENING, sessionId = secondSessionId)

        // Delayed error arrives carrying firstSessionId -> MUST be ignored!
        orchestrator.onError(
            VoiceError.NetworkDisconnected("late close", "Live", "gemini-2.5"),
            sessionId = firstSessionId
        )
        assertEquals(VoiceSessionState.LISTENING, orchestrator.state.value)
        assertTrue(orchestrator.isUserVoiceSessionActive.value)
        scope.cancel()
    }

    @Test
    fun `jarvis dao getRecentMessagesForThread returns bounded newest messages in O(limit)`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.jarvisDao()
            dao.upsertThread(ChatThreadEntity(id = "t1", title = "Test Thread"))
            for (i in 1..30) {
                dao.insertMessage(
                    ChatMessageEntity(
                        id = "m_$i",
                        threadId = "t1",
                        role = if (i % 2 == 0) "assistant" else "user",
                        content = "msg $i",
                        timestamp = i * 1000L
                    )
                )
            }
            val recent = dao.getRecentMessagesForThread("t1", 14).asReversed()
            assertEquals(14, recent.size)
            assertEquals("msg 17", recent.first().content)
            assertEquals("msg 30", recent.last().content)
        } finally {
            db.close()
        }
    }

    @Test
    fun `default voice system instruction includes short spoken response policy`() {
        val prompt = SpeechSessionController.DEFAULT_SYSTEM_INSTRUCTION
        assertTrue(prompt.contains("2 to 5 natural words"))
        assertTrue(prompt.contains("Khol raha hoon"))
    }
}
