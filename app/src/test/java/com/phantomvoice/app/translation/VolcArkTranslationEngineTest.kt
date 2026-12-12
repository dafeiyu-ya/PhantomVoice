package com.phantomvoice.app.translation

import com.phantomvoice.app.data.ArkTranslationConfig
import com.phantomvoice.app.data.PhantomSettings
import com.phantomvoice.app.data.SceneMode
import com.phantomvoice.app.data.isLiveStreaming
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VolcArkTranslationEngineTest {

    @Test
    fun parseResponsesPayload_supportsStandardOutputArrayAndDirectText() {
        val standardJson = """
            {
              "id": "resp-123",
              "output": [
                {
                  "type": "message",
                  "role": "assistant",
                  "content": [
                    {"type": "output_text", "text": "Two enemies on B site, need backup!"}
                  ]
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            "Two enemies on B site, need backup!",
            VolcArkTranslationEngine.parseResponsesPayload(standardJson),
        )

        val directJson = """{"output_text": "Push mid now!"}"""
        assertEquals("Push mid now!", VolcArkTranslationEngine.parseResponsesPayload(directJson))
    }

    @Test
    fun parseChatCompletionsPayload_handlesStringAndArrayContent() {
        val chatJson = """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": "Watch out behind you!"
                  }
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            "Watch out behind you!",
            VolcArkTranslationEngine.parseChatCompletionsPayload(chatJson),
        )
        assertEquals(
            "Hello team",
            VolcArkTranslationEngine.cleanTranslatedOutput("“Hello team”"),
        )
        assertEquals(
            "Nice shot!",
            VolcArkTranslationEngine.cleanTranslatedOutput("\"Nice shot!\""),
        )
    }

    @Test
    fun translationLanguages_swapPairAndLabelsBehaveSafely() {
        assertEquals("en" to "zh", TranslationLanguages.swapPair("zh", "en"))
        assertEquals("en" to "zh", TranslationLanguages.swapPair(TranslationLanguages.AUTO, "en"))
        assertEquals("zh" to "en", TranslationLanguages.swapPair(TranslationLanguages.AUTO, "zh"))
        assertEquals("中→英", TranslationLanguages.shortPairLabel("zh", "en"))
        assertEquals("自动→日", TranslationLanguages.shortPairLabel("auto", "ja"))
        assertEquals("en", TranslationLanguages.normalizeTarget("auto"))
    }

    @Test
    fun settingsBackwardCompatibility_andArkRedaction() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"sceneMode":"REALTIME_CHAT","endpointSilenceMs":400}"""
        val decoded = json.decodeFromString<PhantomSettings>(legacyJson)
        assertEquals(SceneMode.REALTIME_CHAT, decoded.sceneMode)
        assertEquals(TranslationEngineType.ARK_SEED_TRANSLATION, decoded.translationEngine)
        assertEquals("zh", decoded.translationSourceLang)
        assertEquals("en", decoded.translationTargetLang)
        assertFalse(decoded.arkTranslation.isConfigured())

        assertTrue(SceneMode.REALTIME_CHAT.isLiveStreaming())
        assertTrue(SceneMode.TRANSLATE.isLiveStreaming())
        assertFalse(SceneMode.RECORD_SEND.isLiveStreaming())

        val cfg = ArkTranslationConfig(apiKey = "secret-ark-key-999")
        assertTrue(cfg.isConfigured())
        assertFalse(cfg.toString().contains("secret-ark-key-999"))
    }

    @Test
    fun protocolPreferenceCacheRespectsShortTtlAndDefaultsToResponses() {
        VolcArkTranslationEngine.clearProtocolCache()
        val key = "https://ark.cn-beijing.volces.com|doubao-seed-translation-250915"
        assertTrue(VolcArkTranslationEngine.shouldPreferResponses(key, nowMs = 1_000L))

        VolcArkTranslationEngine.recordProtocolPreference(key, preferResponses = false, nowMs = 1_000L)
        assertFalse(VolcArkTranslationEngine.shouldPreferResponses(key, nowMs = 60_000L))
        // 超过 10 分钟 TTL 后自动恢复优先尝试 Responses，避免永久缓存污染
        assertTrue(VolcArkTranslationEngine.shouldPreferResponses(key, nowMs = 1_000L + 10 * 60 * 1000L + 1L))
        VolcArkTranslationEngine.clearProtocolCache()
    }
}
