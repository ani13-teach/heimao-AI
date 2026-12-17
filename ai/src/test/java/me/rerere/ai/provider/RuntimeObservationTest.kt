package me.rerere.ai.provider

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import me.rerere.ai.core.merge
import org.junit.Assert.*
import org.junit.Test

class RuntimeObservationTest {
    @Test fun observationKeepsDropsEvenOutsideRetainedEventWindow() {
        val evidence = CacheUsageEvidence(PromptCacheApi.GEMINI, emptyList())
        evidence.wire("""{"usageMetadata":{"promptTokenCount":15964,"cachedContentTokenCount":0}}""", null)
        evidence.wire("""{"usageMetadata":{"promptTokenCount":710}}""", null)
        repeat(80) { evidence.wire("""{"usageMetadata":{"promptTokenCount":710}}""", null) }
        val observation = evidence.observation()
        assertEquals(1, observation.inputDecreaseCount)
        assertEquals(15964, observation.firstInputTokens)
        assertEquals(710, observation.lastInputTokens)
        assertEquals(15964, observation.maxInputTokens)
        assertEquals(82, observation.eventCount)
        assertEquals(64, evidence.events().size)
        assertTrue(observation.cacheReadReported)
        assertFalse(observation.cacheWriteReported)
    }

    @Test fun absentReadAndWriteAreSeparateFromExplicitZeroAndMergeDoesNotChangeAccounting() {
        val first = UsageNormalizer.normalize(totalInputTokens = 15964, cacheReadTokens = 0)
        assertEquals(true, first.cacheReadReported)
        assertEquals(false, first.cacheWriteReported)
        val merged = first.merge(UsageNormalizer.normalize(totalInputTokens = 710))
        assertEquals(710, merged.promptTokens)
        assertEquals(true, merged.cacheReadReported)
        assertEquals(false, merged.cacheWriteReported)
        val write = UsageNormalizer.normalize(totalInputTokens = 10, cacheWriteTokens = 0)
        assertEquals(false, write.cacheReadReported)
        assertEquals(true, write.cacheWriteReported)
    }

    @Test fun wireToolEvidenceIsBoundedAndContainsNoPayloadOrServiceId() {
        val evidence = CacheToolWireEvidence { "anonymous" }
        repeat(140) {
            evidence.wire("""{"candidates":[{"content":{"parts":[{"functionCall":{"id":"private-id","name":"private-name","args":{"query":"private-query"},"willContinue":true},"thoughtSignature":"private-signature"}]}}]}""")
        }
        assertEquals(140, evidence.count)
        assertEquals(128, evidence.events().size)
        val stored = Json.encodeToString(ListSerializer(CacheToolWireEvent.serializer()), evidence.events())
        for (secret in listOf("private-id", "private-name", "private-query", "private-signature")) assertFalse(stored.contains(secret))
        assertTrue(evidence.events().first().namePresent)
        assertTrue(evidence.events().first().argumentsPresent)
        assertTrue(evidence.events().first().thoughtSignaturePresent)
    }


    @Test fun parameterSummaryShowsRequiredTypesWithoutDescriptionsDefaultsOrEnumValues() {
        var result: CacheRequestRecord? = null
        val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "s") { result = it }
        val body = Json.parseToJsonElement("""{"tools":[{"type":"function","function":{"name":"search","description":"private-description","parameters":{"type":"object","properties":{"query":{"type":"string","description":"private-field-description","default":"private-default"},"depth":{"type":"string","enum":["private-basic","private-advanced"]}},"required":["query"]}}}]}""").jsonObject
        val call = diagnostics.begin(okhttp3.Request.Builder().url("https://relay.example").build(), body,
            ProviderSetting.OpenAI(), PromptCacheApi.CHAT_COMPLETIONS, TextGenerationParams(Model()))!!
        call.finish(CacheRequestOutcome.SUCCESS)
        val record = result!!
        val schema = record.tools!!.definitions.single().parameterSchema!!
        assertEquals(2, schema.parameterCount)
        assertEquals(1, schema.requiredCount)
        assertEquals(0, schema.undefinedRequiredCount)
        assertTrue(schema.parameters.first().required)
        assertTrue(schema.parameters.first().descriptionPresent)
        assertEquals("string", schema.parameters.first().type)
        assertEquals(2, schema.parameters.last().allowedValueCount)
        val stored = Json.encodeToString(CacheRequestRecord.serializer(), record)
        for (secret in listOf("private-description", "private-field-description", "private-default", "private-basic", "private-advanced")) assertFalse(stored.contains(secret))
    }

}
