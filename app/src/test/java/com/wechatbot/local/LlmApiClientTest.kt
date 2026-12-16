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
}
