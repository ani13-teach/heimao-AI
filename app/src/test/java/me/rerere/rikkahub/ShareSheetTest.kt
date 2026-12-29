package me.rerere.rikkahub

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.ui.components.ui.decodeProviderSetting
import me.rerere.rikkahub.ui.components.ui.encodeForShare
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

class ShareSheetTest {
    @Test
    fun `share round trip should restore OpenAI settings without models`() {
        val originalId = Uuid.random()
        val original = ProviderSetting.OpenAI(
            id = originalId,
            enabled = true,
            name = "Test OpenAI",
            models = listOf(
                Model(
                    id = Uuid.random(),
                    displayName = "gpt-4",
                )
            ),
            apiKey = "sk-test-key",
            baseUrl = "https://api.openai.com/v1",
            chatCompletionsPath = "/chat/completions",
            useResponseApi = false
        )

        val encoded = original.encodeForShare()
        val decoded = decodeProviderSetting(encoded)

        assertTrue(decoded is ProviderSetting.OpenAI)
        val decodedOpenAI = decoded as ProviderSetting.OpenAI
        assertEquals(originalId, decodedOpenAI.id)
        assertEquals("Test OpenAI", decodedOpenAI.name)
        assertEquals("sk-test-key", decodedOpenAI.apiKey)
        assertEquals("https://api.openai.com/v1", decodedOpenAI.baseUrl)
        assertTrue(decodedOpenAI.models.isEmpty())
    }

    @Test
    fun `decode should restore Google provider correctly`() {
        val originalId = Uuid.random()
        val original = ProviderSetting.Google(
            id = originalId,
            enabled = true,
            name = "Test Google",
            models = emptyList(),
            apiKey = "test-google-key",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta",
            vertexAI = false
        )

        val encoded = original.encodeForShare()
        val decoded = decodeProviderSetting(encoded)

        assertTrue(decoded is ProviderSetting.Google)
        val decodedGoogle = decoded as ProviderSetting.Google
        assertEquals(originalId, decodedGoogle.id)
        assertEquals("Test Google", decodedGoogle.name)
        assertEquals("test-google-key", decodedGoogle.apiKey)
        assertEquals(false, decodedGoogle.vertexAI)
    }

    @Test
    fun `decode should restore Claude provider correctly`() {
        val originalId = Uuid.random()
        val original = ProviderSetting.Claude(
            id = originalId,
            enabled = false,
            name = "Test Claude",
            models = emptyList(),
            apiKey = "test-claude-key",
            baseUrl = "https://api.anthropic.com/v1"
        )

        val encoded = original.encodeForShare()
        val decoded = decodeProviderSetting(encoded)

        assertTrue(decoded is ProviderSetting.Claude)
        val decodedClaude = decoded as ProviderSetting.Claude
        assertEquals(originalId, decodedClaude.id)
        assertEquals("Test Claude", decodedClaude.name)
        assertEquals("test-claude-key", decodedClaude.apiKey)
        assertEquals(false, decodedClaude.enabled)
    }

    @Test
    fun `decode should ignore removed balance option in legacy shares`() {
        val originalId = Uuid.random()
        val legacyJson = """
            {
                "type": "openai",
                "id": "$originalId",
                "enabled": true,
                "name": "Legacy Provider",
                "apiKey": "test-key",
                "baseUrl": "https://api.test.com",
                "balanceOption": {
                    "enabled": true,
                    "apiPath": "/custom/credits",
                    "resultPath": "data.balance"
                }
            }
        """.trimIndent()
        val encoded = "ai-provider:v1:" + Base64.encode(legacyJson.encodeToByteArray())

        val decoded = decodeProviderSetting(encoded) as ProviderSetting.OpenAI

        assertEquals(originalId, decoded.id)
        assertEquals("Legacy Provider", decoded.name)
        assertEquals("test-key", decoded.apiKey)
        assertEquals("https://api.test.com", decoded.baseUrl)
        assertEquals(true, decoded.enabled)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `decode should throw exception for invalid prefix`() {
        decodeProviderSetting("invalid-string")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `decode should throw exception for wrong version`() {
        decodeProviderSetting("ai-provider:v2:somedata")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `decode should throw exception for invalid base64`() {
        decodeProviderSetting("ai-provider:v1:not-valid-base64!!!")
    }

    @Test
    fun `encode and decode should be reversible`() {
        val providers = listOf(
            ProviderSetting.OpenAI(
                name = "OpenAI Test",
                apiKey = "key1",
                baseUrl = "url1"
            ),
            ProviderSetting.Google(
                name = "Google Test",
                apiKey = "key2",
                vertexAI = true,
                projectId = "project-123"
            ),
            ProviderSetting.Claude(
                name = "Claude Test",
                apiKey = "key3"
            )
        )

        providers.forEach { original ->
            val encoded = original.encodeForShare()
            val decoded = decodeProviderSetting(encoded)

            assertEquals(original.id, decoded.id)
            assertEquals(original.name, decoded.name)
            assertEquals(original.enabled, decoded.enabled)
        }
    }
}
