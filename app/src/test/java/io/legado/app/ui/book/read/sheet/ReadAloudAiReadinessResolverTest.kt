package io.legado.app.ui.book.read.sheet

import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.FishAudioConnectionRecord
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudAiReadinessResolverTest {

    private fun cloudEngine(
        id: String = "fish-engine",
        apiKey: String = "sk-test",
        model: String = CloudTtsFishAudio.FREE_MODEL,
        baseUrl: String = CloudTtsFishAudio.GATEWAY_BASE_URL_PLACEHOLDER,
    ) = CloudTtsEngine(
        id = id,
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    )

    private fun cloudVoice(
        id: String,
        engineId: String,
        speakerId: String,
        name: String,
    ) = ReadAloudVoice(
        id = id,
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = engineId,
        speakerId = speakerId,
        displayName = name,
    )

    private fun engineSelection(
        engineId: String,
        speakerId: String,
        displayName: String,
    ): String = GSON.toJson(
        ReadAloudEngineSelection(
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = engineId,
            speakerId = speakerId,
            displayName = displayName,
        )
    )

    @Test
    fun `per-book ttsEngine override takes precedence over global default`() {
        val globalEngine = engineSelection("fish-engine", "sp-global", "全局旁白")
        val bookEngine = engineSelection("fish-engine", "sp-book", "本书旁白")
        val voices = listOf(
            cloudVoice("v-global", "fish-engine", "sp-global", "全局旁白"),
            cloudVoice("v-book", "fish-engine", "sp-book", "本书旁白"),
        )

        val readiness = resolveReadAloudAiReadiness(
            engines = listOf(cloudEngine()),
            connectionRecord = null,
            voices = voices,
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = globalEngine),
            bookTtsEngine = bookEngine,
        )

        assertEquals("本书旁白", readiness.narratorVoiceName)
    }

    @Test
    fun `falls back to global default when book override is absent or blank`() {
        val globalEngine = engineSelection("fish-engine", "sp-global", "全局旁白")
        val voices = listOf(cloudVoice("v-global", "fish-engine", "sp-global", "全局旁白"))

        val readiness = resolveReadAloudAiReadiness(
            engines = listOf(cloudEngine()),
            connectionRecord = null,
            voices = voices,
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = globalEngine),
            bookTtsEngine = "   ",
        )

        assertEquals("全局旁白", readiness.narratorVoiceName)
    }

    @Test
    fun `explicit book narrator binding wins over both engine selections`() {
        val voices = listOf(
            cloudVoice("v-global", "fish-engine", "sp-global", "全局旁白"),
            cloudVoice("v-book", "fish-engine", "sp-book", "本书旁白"),
            cloudVoice("v-bound", "fish-engine", "sp-bound", "绑定旁白"),
        )
        val bindings = listOf(
            BookVoiceBinding(
                bookUrl = "book-1",
                subjectType = BookVoiceBinding.SUBJECT_NARRATOR,
                subjectId = BookVoiceBinding.SUBJECT_NARRATOR,
                voiceId = "v-bound",
            ),
        )

        val readiness = resolveReadAloudAiReadiness(
            engines = listOf(cloudEngine()),
            connectionRecord = null,
            voices = voices,
            bindings = bindings,
            settings = ReadAloudSettings(
                ttsEngine = engineSelection("fish-engine", "sp-global", "全局旁白"),
            ),
            bookTtsEngine = engineSelection("fish-engine", "sp-book", "本书旁白"),
        )

        assertEquals("绑定旁白", readiness.narratorVoiceName)
    }

    @Test
    fun `deleted per-book engine override does not borrow another gateway readiness`() {
        val validEngine = cloudEngine(id = "fish-engine")
        val settings = ReadAloudSettings(
            ttsEngine = engineSelection("fish-engine", "sp-global", "全局旁白"),
        )
        val readiness = resolveReadAloudAiReadiness(
            engines = listOf(validEngine),
            connectionRecord = null,
            voices = listOf(cloudVoice("v-global", "fish-engine", "sp-global", "全局旁白")),
            bindings = emptyList(),
            settings = settings,
            bookTtsEngine = engineSelection("deleted-engine", "sp-book", "已删旁白"),
        )

        assertFalse(readiness.fishReady)
        assertEquals("", readiness.fishModelName)
        assertEquals("", readiness.narratorVoiceName)
    }

    @Test
    fun `ai model display falls back to chat preset when analyze preset is missing`() {
        val readiness = resolveReadAloudAiReadiness(
            engines = emptyList(),
            connectionRecord = null,
            voices = emptyList(),
            bindings = emptyList(),
            settings = ReadAloudSettings(),
            presets = listOf(
                AiTaskPreset(
                    id = "default_chat",
                    taskType = AiTaskType.CHAT,
                    name = "Chat",
                    modelProfileId = "model-chat",
                    promptTemplate = "",
                    enabled = true,
                    isDefault = true,
                )
            ),
            models = listOf(
                AiModelProfile(
                    id = "model-chat",
                    providerId = "provider-1",
                    displayName = "Chat Model",
                    modelId = "gpt-4o-mini",
                )
            ),
            providers = listOf(
                AiProviderProfile(
                    id = "provider-1",
                    name = "Provider",
                    protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                    baseUrl = "https://api.example.com/v1",
                )
            ),
        )

        assertTrue(readiness.aiConfigured)
        assertEquals("Chat Model", readiness.aiModelName)
    }

    @Test
    fun `fish readiness and key invalid state follow connection fingerprint`() {
        val engine = cloudEngine(apiKey = "sk-bad")
        val record = FishAudioConnectionRecord(
            engineId = engine.id,
            fingerprint = FishAudioConnectionStatusHolder.configFingerprint(
                engine.apiKey,
                engine.model,
                engine.baseUrl,
            ),
            state = FishAudioConnectionState.AuthError,
            updatedAt = 1L,
        )

        val selection = engineSelection(engine.id, "sp-1", "旁白")
        val invalid = resolveReadAloudAiReadiness(
            engines = listOf(engine),
            connectionRecord = record,
            voices = emptyList(),
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = selection),
        )
        assertTrue(invalid.fishReady)
        assertTrue(invalid.fishKeyInvalid)
        assertEquals(CloudTtsFishAudio.FREE_MODEL, invalid.fishModelName)

        val changed = resolveReadAloudAiReadiness(
            engines = listOf(engine.copy(apiKey = "sk-other")),
            connectionRecord = record,
            voices = emptyList(),
            bindings = emptyList(),
            settings = ReadAloudSettings(ttsEngine = selection),
        )
        assertTrue(changed.fishReady)
        assertFalse(changed.fishKeyInvalid)
    }
}
