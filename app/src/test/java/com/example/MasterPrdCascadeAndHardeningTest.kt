package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.example.core.AiProviderClient
import com.example.core.CapabilityType
import com.example.core.ProviderCascadeRouter
import com.example.core.SecretRedactor
import com.example.core.StepOutcome
import com.example.core.voice.OpenAiRealtimeWebSocketTransport
import com.example.core.voice.VoiceError
import com.example.core.voice.VoiceErrorParser
import com.example.core.voice.VoiceSanitizer
import com.example.core.voice.VoiceSlotType
import com.example.data.db.JarvisDatabase
import com.example.data.db.ProviderProfileEntity
import com.example.data.prefs.JarvisSettings
import com.example.data.prefs.RouterMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MasterPrdCascadeAndHardeningTest {

    private fun provider(
        id: String,
        name: String,
        vendor: String,
        protocol: String,
        baseUrl: String,
        modelId: String,
        pinOrder: Int? = null,
        isDefault: Boolean = false,
        isEnabled: Boolean = true,
        isFreeModel: Boolean = false,
        verifiedCsv: String = "",
        capabilitiesCsv: String = ""
    ) = ProviderProfileEntity(
        id = id,
        name = name,
        tabType = "DIRECT",
        vendor = vendor,
        baseUrl = baseUrl,
        protocol = protocol,
        modelId = modelId,
        isFreeModel = isFreeModel,
        isDefault = isDefault,
        keyAlias = "alias_$id",
        hasApiKey = true,
        isEnabled = isEnabled,
        pinOrder = pinOrder,
        capabilitiesCsv = capabilitiesCsv,
        verifiedModelsCsv = verifiedCsv
    )

    // -------------------------------------------------------------------------
    // 1. 4-Tier Sequential Waterfall Cascade (ZERO Parallel Broadcast) & Sticky
    // -------------------------------------------------------------------------

    @Test
    fun `cascade executes strictly sequentially across tiers and keeps sticky working model`() = runBlocking {
        val client = AiProviderClient()
        var clock = 1000L
        val router = ProviderCascadeRouter(client) { clock }

        val p1 = provider(
            id = "p1",
            name = "Gemini P1",
            vendor = "Gemini",
            protocol = "gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            modelId = "gemini-2.5-pro",
            pinOrder = 1,
            isDefault = true,
            verifiedCsv = "gemini-2.5-flash"
        )
        val p2 = provider(
            id = "p2",
            name = "OpenAI P2",
            vendor = "OpenAI",
            protocol = "openai_compat",
            baseUrl = "https://api.openai.com/v1",
            modelId = "gpt-4o-mini",
            pinOrder = 2
        )
        val pAvail = provider(
            id = "p3",
            name = "Groq Available",
            vendor = "Groq",
            protocol = "openai_compat",
            baseUrl = "https://api.groq.com/openai/v1",
            modelId = "llama-3.3-70b-versatile",
            pinOrder = null
        )

        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val callSequence = mutableListOf<String>()

        // Fail Tier 1 (p1/gemini-2.5-pro), Tier 2 (p1/gemini-2.5-flash), Tier 3 (p2/gpt-4o-mini), succeed Tier 4 (p3/llama-3.3-70b-versatile)
        val res1 = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(pAvail, p2, p1),
            settings = JarvisSettings(autoRoutingEnabled = true),
            keyLookup = { "key-${it.id}" }
        ) { target ->
            val current = inFlight.incrementAndGet()
            if (current > maxConcurrent.get()) maxConcurrent.set(current)
            delay(5)
            callSequence.add("T${target.tier}:${target.provider.id}/${target.modelId}")
            inFlight.decrementAndGet()

            if (target.provider.id == "p3") {
                StepOutcome(ok = true, value = "Hello from Groq")
            } else {
                StepOutcome(ok = false, httpCode = 503, errorCategory = "OVERLOADED", errorMessage = "Busy")
            }
        }

        assertTrue(res1.ok)
        assertEquals("Hello from Groq", res1.value)
        assertEquals("p3", res1.winningProvider?.id)
        assertEquals("Expected strict sequential execution with max 1 in-flight", 1, maxConcurrent.get())
        assertTrue(callSequence.first().startsWith("T1:p1/gemini-2.5-pro"))
        assertTrue(callSequence.any { it.startsWith("T2:p1/gemini-2.5-flash") })
        assertTrue(callSequence.any { it.startsWith("T3:p2/gpt-4o-mini") })
        assertTrue(callSequence.last().startsWith("T4:p3/"))

        // Second run on Priority 1 working with sticky retention
        router.clearStickyAndCooldowns()
        val resTier2Win = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(autoRoutingEnabled = true),
            keyLookup = { "key-${it.id}" }
        ) { target ->
            if (target.modelId == "gemini-2.5-flash") {
                StepOutcome(ok = true, value = "Flash works")
            } else {
                StepOutcome(ok = false, httpCode = 404, errorCategory = "NOT_FOUND", errorMessage = "Missing")
            }
        }
        assertTrue(resTier2Win.ok)
        assertEquals("p1" to "gemini-2.5-flash", router.currentStickyModel(CapabilityType.CHAT_BRAIN))

        // Next turn immediately starts with sticky model (1 attempt!)
        val turn2Calls = mutableListOf<String>()
        val resTurn2 = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(autoRoutingEnabled = true),
            keyLookup = { "key-${it.id}" }
        ) { target ->
            turn2Calls.add(target.modelId)
            StepOutcome(ok = true, value = "Sticky hit")
        }
        assertTrue(resTurn2.ok)
        assertEquals(listOf("gemini-2.5-flash"), turn2Calls)
    }

    @Test
    fun `manual lock with autoRoutingEnabled false stops after Tier 1 failure`() = runBlocking {
        val router = ProviderCascadeRouter(AiProviderClient())
        val p1 = provider("p1", "Gemini", "Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-pro", pinOrder = 1, verifiedCsv = "gemini-2.5-flash")
        val p2 = provider("p2", "OpenAI", "OpenAI", "openai_compat", "https://api.openai.com/v1", "gpt-4o", pinOrder = 2)

        val attempts = mutableListOf<String>()
        val res = router.executeSequential(
            capability = CapabilityType.CHAT_BRAIN,
            providers = listOf(p1, p2),
            settings = JarvisSettings(autoRoutingEnabled = false),
            keyLookup = { "key-${it.id}" }
        ) { target ->
            attempts.add("${target.provider.id}:${target.modelId}")
            StepOutcome<String>(ok = false, httpCode = 503, errorCategory = "OVERLOADED", errorMessage = "HTTP 503 overloaded")
        }

        assertFalse(res.ok)
        assertEquals(listOf("p1:gemini-2.5-pro"), attempts)
    }

    // -------------------------------------------------------------------------
    // 2. Room Pin Priority Transactions & Non-Destructive MIGRATION_2_3
    // -------------------------------------------------------------------------

    @Test
    fun `dao multi-pin toggle reorder and promote preserve priorities cleanly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, JarvisDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.jarvisDao()
            dao.upsertProvider(provider("a", "Gemini", "Gemini", "gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash", pinOrder = 1, isDefault = true))
            dao.upsertProvider(provider("b", "OpenAI", "OpenAI", "openai_compat", "https://api.openai.com/v1", "gpt-4o-mini", pinOrder = null, isDefault = false))
            dao.upsertProvider(provider("c", "Groq", "Groq", "openai_compat", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile", pinOrder = null, isDefault = false))

            // Pin B -> Priority 2
            dao.toggleProviderPin("b")
            var all = dao.getAllProvidersOnce()
            assertEquals(1, all.first { it.id == "a" }.pinOrder)
            assertEquals(2, all.first { it.id == "b" }.pinOrder)
            assertNull(all.first { it.id == "c" }.pinOrder)

            // Move B up (-1) -> Priority 1 (and B becomes isDefault=true)
            dao.moveProviderPriority("b", -1)
            all = dao.getAllProvidersOnce()
            assertEquals(1, all.first { it.id == "b" }.pinOrder)
            assertTrue(all.first { it.id == "b" }.isDefault)
            assertEquals(2, all.first { it.id == "a" }.pinOrder)
            assertFalse(all.first { it.id == "a" }.isDefault)

            // Promote C directly to Priority 1
            dao.promoteProviderToPrimary("c")
            all = dao.getAllProvidersOnce()
            assertEquals(1, all.first { it.id == "c" }.pinOrder)
            assertEquals(2, all.first { it.id == "b" }.pinOrder)
            assertEquals(3, all.first { it.id == "a" }.pinOrder)

            // Disable B keeps row intact
            dao.setProviderEnabled("b", false)
            all = dao.getAllProvidersOnce()
            assertFalse(all.first { it.id == "b" }.isEnabled)
        } finally {
            db.close()
        }
    }

    @Test
    fun `migration 2 to 3 preserves existing provider rows and maps isDefault to pinOrder 1`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_${System.currentTimeMillis()}.db"
        context.deleteDatabase(dbName)

        val callback = object : SupportSQLiteOpenHelper.Callback(2) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS provider_profiles (
                        id TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        tabType TEXT NOT NULL,
                        vendor TEXT NOT NULL,
                        baseUrl TEXT NOT NULL,
                        protocol TEXT NOT NULL,
                        modelId TEXT NOT NULL,
                        isFreeModel INTEGER NOT NULL,
                        isDefault INTEGER NOT NULL,
                        keyAlias TEXT NOT NULL,
                        hasApiKey INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO provider_profiles (id, name, tabType, vendor, baseUrl, protocol, modelId, isFreeModel, isDefault, keyAlias, hasApiKey, updatedAt)
                    VALUES ('legacy_1', 'Legacy Gemini', 'DIRECT', 'Gemini', 'https://generativelanguage.googleapis.com/v1beta', 'gemini', 'gemini-2.5-flash', 1, 1, 'alias_1', 1, 1000)
                    """.trimIndent()
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(callback)
                .build()
        )
        val v2Db = helper.writableDatabase
        JarvisDatabase.MIGRATION_2_3.migrate(v2Db)

        v2Db.query("SELECT id, isEnabled, pinOrder, capabilitiesCsv, verifiedModelsCsv, lastLatencyMs FROM provider_profiles WHERE id='legacy_1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("legacy_1", c.getString(0))
            assertEquals(1, c.getInt(1)) // isEnabled = true
            assertEquals(1, c.getInt(2)) // pinOrder = 1 for legacy isDefault=1
            assertEquals("", c.getString(3))
            assertEquals("", c.getString(4))
            assertEquals(0L, c.getLong(5))
        }
        helper.close()
        context.deleteDatabase(dbName)
    }

    // -------------------------------------------------------------------------
    // 3. Complete HTTP Error Matrix + Auto-Retry Recovery + HTTP 200 Rejections
    // -------------------------------------------------------------------------

    @Test
    fun `http 400 to 504 codes and retry recovery and http 200 embedded error rejection behave deterministically`() = runBlocking {
        var nextResponses = mutableListOf<Triple<Int, String, Map<String, String>>>()
        val interceptor = Interceptor { chain ->
            val next = if (nextResponses.isNotEmpty()) nextResponses.removeAt(0) else Triple(500, "{}", emptyMap())
            val b = Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(next.first)
                .message("Mock")
                .body(next.second.toResponseBody("application/json".toMediaType()))
            next.third.forEach { (k, v) -> b.addHeader(k, v) }
            b.build()
        }
        val client = AiProviderClient(OkHttpClient.Builder().addInterceptor(interceptor).build())
        val openAi = provider("oa", "OpenAI", "OpenAI", "openai_compat", "https://api.openai.com/v1", "gpt-4o-mini")
        val history = listOf(com.example.data.db.ChatMessageEntity("m1", "t1", "user", "hi"))

        // 402 credit cap retry -> succeeds on 2nd try with capped tokens
        nextResponses = mutableListOf(
            Triple(402, """{"error":{"message":"Insufficient credits"}}""", emptyMap()),
            Triple(200, """{"choices":[{"message":{"content":"Capped reply ok"},"finish_reason":"stop"}]}""", emptyMap())
        )
        val r402 = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertTrue(r402.ok)
        assertEquals("Capped reply ok", r402.text)

        // 413 payload too large -> trims history & succeeds
        nextResponses = mutableListOf(
            Triple(413, """{"error":{"message":"Request entity too large"}}""", emptyMap()),
            Triple(200, """{"choices":[{"message":{"content":"Trimmed reply ok"},"finish_reason":"stop"}]}""", emptyMap())
        )
        val r413 = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertTrue(r413.ok)
        assertEquals("Trimmed reply ok", r413.text)

        // 422 unsupported param -> omits temperature & succeeds
        nextResponses = mutableListOf(
            Triple(422, """{"error":{"message":"Unprocessable entity: temperature"}}""", emptyMap()),
            Triple(200, """{"choices":[{"message":{"content":"Temp omitted ok"},"finish_reason":"stop"}]}""", emptyMap())
        )
        val r422 = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertTrue(r422.ok)
        assertEquals("Temp omitted ok", r422.text)

        // 429 carries Retry-After seconds and exact httpStatus
        nextResponses = mutableListOf(
            Triple(429, """{"error":{"message":"Rate limit exceeded"}}""", mapOf("Retry-After" to "17"))
        )
        val r429 = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertFalse(r429.ok)
        assertEquals(429, r429.httpStatus)
        assertEquals(17, r429.retryAfterSeconds)

        // Non-success codes 400, 401, 403, 404, 405, 408, 415, 500, 502, 503, 504
        for (code in listOf(400, 401, 403, 404, 405, 408, 415, 500, 502, 503, 504)) {
            nextResponses = mutableListOf(
                Triple(code, """{"error":{"message":"Status $code"}}""", emptyMap())
            )
            val res = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
            assertFalse("Expected HTTP $code to fail", res.ok)
            assertEquals(code, res.httpStatus)
        }

        // HTTP 200 captive HTML page rejected
        nextResponses = mutableListOf(Triple(200, "<!DOCTYPE html><html><body>Login</body></html>", emptyMap()))
        val rHtml = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertFalse(rHtml.ok)

        // HTTP 200 embedded error JSON rejected
        nextResponses = mutableListOf(Triple(200, """{"error":{"message":"quota exhausted"}}""", emptyMap()))
        val rEmb = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertFalse(rEmb.ok)

        // HTTP 200 blank choices rejected
        nextResponses = mutableListOf(Triple(200, """{"choices":[{"message":{"content":""},"finish_reason":"stop"}]}""", emptyMap()))
        val rBlank = client.chat(openAi, "sk-test-12345678", "", history, RouterMode.AUTO, freeModelsOnly = false)
        assertFalse(rBlank.ok)
    }

    // -------------------------------------------------------------------------
    // 4. SecretRedactor, OpenRouter Free Pricing Cache, & Voice Sanitizer / WS
    // -------------------------------------------------------------------------

    @Test
    fun `secret redactor strips api keys and auth tokens from diagnostics`() {
        val raw = "Failed connecting https://generativelanguage.googleapis.com/v1beta?key=AIzaSyAbCdEf1234567890_xyz " +
            "Bearer sk-proj-998877665544332211 Token dg_secretkey_1234567890 gsk_abc1234567890 xai-secret987654321"
        val redacted = SecretRedactor.redactSecrets(raw)
        assertFalse(redacted.contains("AIzaSyAbCdEf"))
        assertFalse(redacted.contains("sk-proj-998877"))
        assertFalse(redacted.contains("dg_secretkey"))
        assertFalse(redacted.contains("gsk_abc1234"))
        assertFalse(redacted.contains("xai-secret"))
        assertTrue(redacted.contains("[REDACTED"))
    }

    @Test
    fun `openrouter pricing metadata marks zero-cost free models and rejects paid flash lookalike`() = runBlocking {
        val orJson = """
            {
              "data": [
                {"id": "google/gemini-2.5-flash", "pricing": {"prompt": "0.00000015", "completion": "0.0000006"}},
                {"id": "meta-llama/llama-3.3-70b-instruct:free", "pricing": {"prompt": "0", "completion": "0"}}
              ]
            }
        """.trimIndent()
        val okHttp = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(orJson.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val client = AiProviderClient(okHttp)
        val disc = client.discoverModels("https://openrouter.ai/api/v1", "openai_compat", "sk-or-test-key-1234")
        assertTrue(disc.ok)
        assertEquals(false, disc.freeModelMap["google/gemini-2.5-flash"])
        assertEquals(true, disc.freeModelMap["meta-llama/llama-3.3-70b-instruct:free"])

        // Enforce via cachedFreeStatus in JarvisSettings
        val pricingJson = org.json.JSONObject().apply {
            disc.freeModelMap.forEach { (k, v) -> put("or1::$k", v) }
        }.toString()
        val settings = JarvisSettings(freeModelsOnly = true, freePricingCacheJson = pricingJson)
        val paidFlash = provider("or1", "OpenRouter", "OpenRouter", "openai_compat", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash", isFreeModel = false)
        assertFalse(client.isModelFreeForPolicy(paidFlash, settings))
        val zeroFree = paidFlash.copy(modelId = "meta-llama/llama-3.3-70b-instruct:free")
        assertTrue(client.isModelFreeForPolicy(zeroFree, settings))
    }

    @Test
    fun `voice sanitizer prevents ws 1007 cross-vendor voice errors and normalizes realtime url`() {
        // Cross-vendor voice IDs must sanitize cleanly rather than triggering WS 1007
        assertEquals("Kore", VoiceSanitizer.sanitizeForProtocol("gemini", "nova"))
        assertEquals("Aoede", VoiceSanitizer.sanitizeForProtocol("gemini", "aoede"))
        assertEquals("alloy", VoiceSanitizer.sanitizeForProtocol("openai_compat", "Kore", forRealtime = true))
        assertEquals("21m00Tcm4TlvDq8ikWAM", VoiceSanitizer.sanitizeForProtocol("elevenlabs", "alloy"))
        assertEquals("EXAVITQu4vr4xnSDxMaL", VoiceSanitizer.sanitizeForProtocol("elevenlabs", "EXAVITQu4vr4xnSDxMaL"))
        assertEquals("aura-asteria-en", VoiceSanitizer.sanitizeForProtocol("deepgram", "Kore"))
        assertEquals("aura-orion-en", VoiceSanitizer.sanitizeForProtocol("deepgram", "aura-orion-en"))

        // Prevent /v1/v1 duplicate paths in OpenAI Realtime URL builder
        val url = OpenAiRealtimeWebSocketTransport.buildRealtimeUrl(
            baseUrl = "https://api.openai.com/v1/v1/realtime",
            modelId = "gpt-4o-realtime-preview"
        )
        assertFalse(url.contains("/v1/v1"))
        assertEquals("wss://api.openai.com/v1/realtime?model=gpt-4o-realtime-preview", url)

        // WS close codes 1006 / 1007 / 1008 map cleanly
        val err1007 = VoiceErrorParser.fromWebSocketClose(1007, "invalid voice argument", "Gemini", VoiceSlotType.LIVE_VOICE, "gemini-live")
        assertTrue(err1007 is VoiceError.EndpointIncompatible)
        val err1008 = VoiceErrorParser.fromWebSocketClose(1008, "model not found", "Gemini", VoiceSlotType.LIVE_VOICE, "gemini-live")
        assertTrue(err1008 is VoiceError.EndpointIncompatible)
        val err1006 = VoiceErrorParser.fromWebSocketClose(1006, "abnormal closure", "Gemini", VoiceSlotType.LIVE_VOICE, "gemini-live")
        assertTrue(err1006 is VoiceError.NetworkDisconnected)
        assertNotNull(err1006.userMessage)
    }
}
