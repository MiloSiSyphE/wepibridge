package com.wechatbot.local

import com.wechatbot.local.llm.LlmApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmApiClientTest {

    @Test
    fun normalizeEndpointUrlHandlesBareHostV1AndFullPath() {
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            LlmApiClient.normalizeEndpointUrl("https://api.example.com")
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            LlmApiClient.normalizeEndpointUrl("https://api.example.com/")
        )
        assertEquals(
            "https://relay.example.com/v1/chat/completions",
            LlmApiClient.normalizeEndpointUrl("https://relay.example.com/v1")
        )
        assertEquals(
            "https://relay.example.com/v1/chat/completions",
            LlmApiClient.normalizeEndpointUrl("https://relay.example.com/v1/")
        )
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            LlmApiClient.normalizeEndpointUrl("https://api.deepseek.com/v1/chat/completions")
        )
        assertEquals(
            "https://example.com/custom/openai",
            LlmApiClient.normalizeEndpointUrl("https://example.com/custom/openai")
        )
    }

    @Test
    fun deriveModelsUrlHandlesAllSupportedFormats() {
        assertEquals(
            "https://api.example.com/v1/models",
            LlmApiClient.deriveModelsUrl("https://api.example.com")
        )
        assertEquals(
            "https://api.example.com/v1/models",
            LlmApiClient.deriveModelsUrl("https://api.example.com/")
        )
        assertEquals(
            "https://relay.example.com/v1/models",
            LlmApiClient.deriveModelsUrl("https://relay.example.com/v1")
        )
        assertEquals(
            "https://api.deepseek.com/v1/models",
            LlmApiClient.deriveModelsUrl("https://api.deepseek.com/v1/chat/completions")
        )
        assertEquals(
            "https://relay.example.com/v1/models",
            LlmApiClient.deriveModelsUrl("https://relay.example.com/v1/models/")
        )
    }

    @Test
    fun classifiesRetryableHttpStatusCodesCorrectly() {
        assertTrue(LlmApiClient.isRetryableHttpCode(408))
        assertTrue(LlmApiClient.isRetryableHttpCode(429))
        assertTrue(LlmApiClient.isRetryableHttpCode(500))
        assertTrue(LlmApiClient.isRetryableHttpCode(502))
        assertTrue(LlmApiClient.isRetryableHttpCode(503))
        assertTrue(LlmApiClient.isRetryableHttpCode(504))

        assertFalse(LlmApiClient.isRetryableHttpCode(400))
        assertFalse(LlmApiClient.isRetryableHttpCode(401))
        assertFalse(LlmApiClient.isRetryableHttpCode(403))
        assertFalse(LlmApiClient.isRetryableHttpCode(404))
    }

    @Test
    fun parsesKvCacheUsageAcrossOpenAiDeepSeekAndAnthropicFormats() {
        val openAiJson = """
            {
              "choices": [{"message": {"content": "你好"}}],
              "usage": {
                "prompt_tokens": 1000,
                "completion_tokens": 50,
                "prompt_tokens_details": {"cached_tokens": 820}
              }
            }
        """.trimIndent()
        val openAiReply = LlmApiClient.parseReplyWithUsage(openAiJson).getOrThrow()
        assertEquals("你好", openAiReply.content)
        assertEquals(1000, openAiReply.usage.promptTokens)
        assertEquals(820, openAiReply.usage.cachedTokens)
        assertEquals(82, openAiReply.usage.cacheHitPercent)
        assertTrue(openAiReply.usage.formatLogSummary().contains("KV命中=820t(82%)"))

        val deepSeekJson = """
            {
              "choices": [{"message": {"content": "收到"}}],
              "usage": {
                "prompt_tokens": 500,
                "completion_tokens": 20,
                "prompt_cache_hit_tokens": 400
              }
            }
        """.trimIndent()
        val dsReply = LlmApiClient.parseReplyWithUsage(deepSeekJson).getOrThrow()
        assertEquals(400, dsReply.usage.cachedTokens)
        assertEquals(80, dsReply.usage.cacheHitPercent)

        val anthropicJson = """
            {
              "choices": [{"message": {"content": "OK"}}],
              "usage": {
                "prompt_tokens": 600,
                "completion_tokens": 30,
                "cache_read_input_tokens": 450
              }
            }
        """.trimIndent()
        val claudeReply = LlmApiClient.parseReplyWithUsage(anthropicJson).getOrThrow()
        assertEquals(450, claudeReply.usage.cachedTokens)
        assertEquals(75, claudeReply.usage.cacheHitPercent)
    }
}
