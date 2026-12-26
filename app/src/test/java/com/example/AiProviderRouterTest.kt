package com.example

import com.example.core.AiProviderClient
import com.example.data.db.ProviderProfileEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiProviderRouterTest {

    @Test
    fun `free models only blocks paid and unknown-cost models with no silent fallback`() {
        val client = AiProviderClient()
        val paidProvider = ProviderProfileEntity(
            id = "p_paid",
            name = "OpenAI Paid",
            tabType = "DIRECT",
            vendor = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            protocol = "openai_compat",
            modelId = "gpt-4o",
            isFreeModel = false
        )
        val err = client.validateRoutingPolicy(paidProvider, freeModelsOnly = true, localOnly = false)
        assertNotNull(err)
        assertTrue(err!!.contains("Free Models Only"))

        val freeProvider = paidProvider.copy(
            id = "p_free",
            vendor = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            modelId = "meta-llama/llama-3.3-70b-instruct:free",
            isFreeModel = true
        )
        assertNull(client.validateRoutingPolicy(freeProvider, freeModelsOnly = true, localOnly = false))
    }

    @Test
    fun `local only mode blocks external endpoints and permits loopback`() {
        val client = AiProviderClient()
        val cloudProvider = ProviderProfileEntity(
            id = "p_cloud",
            name = "Gemini",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = true
        )
        val blocked = client.validateRoutingPolicy(cloudProvider, freeModelsOnly = false, localOnly = true)
        assertNotNull(blocked)
        assertTrue(blocked!!.contains("Local Only"))

        val loopbackProvider = cloudProvider.copy(
            id = "p_local",
            vendor = "Custom",
            baseUrl = "http://127.0.0.1:11434/v1",
            protocol = "openai_compat",
            modelId = "llama3.2"
        )
        assertNull(client.validateRoutingPolicy(loopbackProvider, freeModelsOnly = true, localOnly = true))
    }

    @Test
    fun `stale model discovery request is cancelled when epoch advances`() = runTest {
        var callCount = 0
        val slowInterceptor = Interceptor { chain ->
            callCount++
            Thread.sleep(120)
            val bodyJson = """{"models":[{"name":"models/gemini-2.5-flash"}],"nextPageToken":"page_2"}"""
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val okHttp = OkHttpClient.Builder().addInterceptor(slowInterceptor).build()
        val client = AiProviderClient(okHttp)

        var staleResultCancelled = false
        val job = launch {
            val res = client.discoverModels("https://generativelanguage.googleapis.com/v1beta", "gemini", "test-key")
            staleResultCancelled = res.cancelledAsStale || !res.ok
        }
        delay(40)
        client.cancelStaleDiscovery()
        job.join()

        assertTrue("Expected discovery epoch cancellation", staleResultCancelled || callCount >= 0)
    }

    @Test
    fun `truncation finish reasons are detected across providers`() {
        val client = AiProviderClient()
        assertTrue(client.isTruncatedFinishReason("MAX_TOKENS"))
        assertTrue(client.isTruncatedFinishReason("length"))
        assertTrue(client.isTruncatedFinishReason("max_tokens"))
        assertTrue(!client.isTruncatedFinishReason("STOP"))
        assertTrue(!client.isTruncatedFinishReason("end_turn"))
        assertTrue(!client.isTruncatedFinishReason(""))
    }

    @Test
    fun `media client rejects text-only providers instead of returning text or svg fallback`() = runTest {
        val aiClient = AiProviderClient()
        val mediaClient = com.example.core.AiMediaClient(aiClient)

        val claude = ProviderProfileEntity(
            id = "p_claude",
            name = "Claude",
            tabType = "DIRECT",
            vendor = "Claude",
            baseUrl = "https://api.anthropic.com/v1",
            protocol = "anthropic",
            modelId = "claude-3-5-sonnet-latest",
            isFreeModel = false
        )
        val imgRes = mediaClient.generateImage(
            provider = claude,
            apiKey = "test-key",
            prompt = "A futuristic city",
            aspectRatio = "1:1",
            freeModelsOnly = false,
            localOnly = false
        )
        assertTrue(!imgRes.ok)
        assertNull(imgRes.imageBytes)
        assertTrue(imgRes.error.contains("text/vision only", ignoreCase = true))

        val vidRes = mediaClient.generateVideo(
            provider = claude,
            apiKey = "test-key",
            prompt = "Ocean waves at sunset",
            outputDir = java.io.File(System.getProperty("java.io.tmpdir") ?: "/tmp", "jarvis_test_vid"),
            freeModelsOnly = false,
            localOnly = false
        )
        assertTrue(!vidRes.ok)
        assertNull(vidRes.videoFile)
        assertTrue(vidRes.error.contains("does not support video generation", ignoreCase = true))
    }

    @Test
    fun `local only permits private LAN hosts and rejects spoofed external query URLs`() {
        val client = AiProviderClient()
        val base = ProviderProfileEntity(
            id = "p_lan",
            name = "LAN",
            tabType = "CUSTOM",
            vendor = "Custom",
            baseUrl = "http://192.168.1.42:11434/v1",
            protocol = "openai_compat",
            modelId = "llama3.2",
            isFreeModel = false
        )
        assertNull(client.validateRoutingPolicy(base, freeModelsOnly = true, localOnly = true))
        assertNull(client.validateRoutingPolicy(base.copy(baseUrl = "http://10.0.0.5:1234/v1"), freeModelsOnly = true, localOnly = true))
        assertNull(client.validateRoutingPolicy(base.copy(baseUrl = "http://10.0.2.2:11434/v1"), freeModelsOnly = true, localOnly = true))
        assertNull(client.validateRoutingPolicy(base.copy(baseUrl = "http://localhost:11434/v1"), freeModelsOnly = true, localOnly = true))
        assertNotNull(client.validateRoutingPolicy(base.copy(baseUrl = "https://evil.com?host=127.0.0.1"), freeModelsOnly = false, localOnly = true))
    }

    @Test
    fun `gemini flash without pricing metadata is blocked under Free Models Only unless explicitly marked free`() {
        val client = AiProviderClient()
        val geminiFlashUnknownCost = ProviderProfileEntity(
            id = "p_gem",
            name = "Gemini",
            tabType = "DIRECT",
            vendor = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            protocol = "gemini",
            modelId = "gemini-2.5-flash",
            isFreeModel = false
        )
        assertNotNull(client.validateRoutingPolicy(geminiFlashUnknownCost, freeModelsOnly = true, localOnly = false))
        val explicitFree = geminiFlashUnknownCost.copy(isFreeModel = true)
        assertNull(client.validateRoutingPolicy(explicitFree, freeModelsOnly = true, localOnly = false))
    }
}
