package io.legado.app.ui.book.readaloud

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class UnifiedVoicePickerDataTest {
    private fun engine(
        id: String = "fish-new",
        apiKey: String = "key",
        enabled: Boolean = true,
    ) = CloudTtsEngine(
        id = id,
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = "https://gateway.example.com/v1",
        apiKey = apiKey,
        model = "s3-pro-free",
        enabled = enabled,
    )

    private fun selection(engineId: String, speakerId: String = "speaker-a") = GSON.toJson(
        mapOf(
            "engineType" to "cloud_tts",
            "engineId" to engineId,
            "speakerId" to speakerId,
        )
    )

    @Test
    fun `old non-null tts engine does not loop back when new fish gateway is configured`() {
        val newGateway = engine()
        val data = buildUnifiedVoicePickerData(
            bookUrl = "book://a",
            bookTtsEngine = GSON.toJson(mapOf("engineType" to "system", "engineId" to "system")),
            voices = emptyList(),
            bindings = emptyList(),
            settings = ReadAloudSettings(),
            engines = listOf(newGateway),
        )
        assertEquals(newGateway, data.fishEngine)
    }

    @Test
    fun `cleared empty key gateway is unavailable for online voice selection`() {
        val clearedKey = engine(apiKey = "")
        val data = buildUnifiedVoicePickerData(
            bookUrl = "book://a",
            bookTtsEngine = selection("deleted-engine"),
            voices = emptyList(),
            bindings = emptyList(),
            settings = ReadAloudSettings(),
            engines = listOf(clearedKey),
        )
        assertNull(data.fishEngine)
    }

    @Test
    fun `global default speaker id is exposed for neutral online badge`() {
        val voice = ReadAloudVoice(
            id = "voice-a",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish-new",
            speakerId = "speaker-a",
            displayName = "Qingsong",
        )
        val data = buildUnifiedVoicePickerData(
            bookUrl = "book://a",
            bookTtsEngine = null,
            voices = listOf(voice),
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = selection("fish-new")),
            engines = listOf(engine()),
        )
        assertEquals("voice-a", data.globalDefaultVoiceId)
        assertEquals("speaker-a", data.globalDefaultSpeakerId)
    }

    @Test
    fun `saved voice whose owning gateway key was cleared is disabled`() {
        val voice = ReadAloudVoice(
            id = "voice-cleared",
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = "fish-cleared",
            speakerId = "speaker-a",
            displayName = "Qingsong",
        )
        val data = buildUnifiedVoicePickerData(
            bookUrl = "book://a",
            bookTtsEngine = null,
            voices = listOf(voice),
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = selection("fish-cleared")),
            engines = listOf(engine(id = "fish-cleared", apiKey = "")),
        )
        assertFalse("fish-cleared" in data.configuredEngineIds)
        val option = voice.toUnifiedVoiceOption(
            selectedVoiceId = voice.id,
            globalDefaultVoiceId = null,
            engineConfigured = voice.engineId in data.configuredEngineIds,
        )
        assertFalse(option.engineConfigured)
        assertFalse(option.selectable)
    }
}
