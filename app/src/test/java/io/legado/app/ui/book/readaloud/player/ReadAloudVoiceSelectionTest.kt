package io.legado.app.ui.book.readaloud.player

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudVoiceSelectionTest {

    private fun cloudVoice(speakerId: String) = ReadAloudVoice(
        id = "cloud-${speakerId.ifBlank { "default" }}",
        engineType = ReadAloudVoice.ENGINE_CLOUD,
        engineId = "engine-1",
        speakerId = speakerId,
        displayName = "云端音色$speakerId",
    )

    @Test
    fun `legacy http and system voices never highlight`() {
        val httpVoice = ReadAloudVoice(
            id = "http-default",
            engineType = ReadAloudVoice.ENGINE_HTTP,
            engineId = "42",
            speakerId = "",
            displayName = "旧源",
        )
        val systemVoice = ReadAloudVoice(
            id = "system-default",
            engineType = ReadAloudVoice.ENGINE_SYSTEM,
            engineId = "",
            speakerId = "",
            displayName = "旧系统",
        )
        assertFalse(isReadAloudVoiceSelected(httpVoice, null, "42"))
        assertFalse(isReadAloudVoiceSelected(systemVoice, null, null))
    }

    @Test
    fun `narrator binding wins over the engine value`() {
        val engineRow = cloudVoice("")
        val speaker = cloudVoice("speaker-a")

        assertFalse(isReadAloudVoiceSelected(engineRow, speaker.id, null))
        assertTrue(isReadAloudVoiceSelected(speaker, speaker.id, null))
    }

    @Test
    fun `cloud engine default selection does not highlight every speaker`() {
        val defaultSelection = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = "engine-1",
                speakerId = "",
                displayName = "默认",
            )
        )

        assertTrue(isReadAloudVoiceSelected(cloudVoice(""), null, defaultSelection))
        assertFalse(isReadAloudVoiceSelected(cloudVoice("speaker-a"), null, defaultSelection))
        assertFalse(isReadAloudVoiceSelected(cloudVoice("speaker-b"), null, defaultSelection))
    }

    @Test
    fun `cloud speaker selection matches only that speaker`() {
        val selection = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = "engine-1",
                speakerId = "speaker-a",
                displayName = "音色 A",
            )
        )

        assertTrue(isReadAloudVoiceSelected(cloudVoice("speaker-a"), null, selection))
        assertFalse(isReadAloudVoiceSelected(cloudVoice("speaker-b"), null, selection))
        assertFalse(isReadAloudVoiceSelected(cloudVoice(""), null, selection))
    }

    @Test
    fun `active fish model resolves by active cloud engine id instead of first fish engine`() {
        val engines = listOf(
            CloudTtsEngine(
                id = "fish-free",
                name = "免费 Fish",
                provider = CloudTtsProviderType.FishAudio,
                model = CloudTtsFishAudio.FREE_MODEL,
            ),
            CloudTtsEngine(
                id = "fish-paid",
                name = "付费 Fish",
                provider = CloudTtsProviderType.FishAudio,
                model = CloudTtsFishAudio.PAID_MODEL,
            ),
        )
        val activePaid = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = "fish-paid",
                speakerId = "speaker-a",
            )
        )
        val activeFree = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = "fish-free",
                speakerId = "speaker-a",
            )
        )

        assertEquals(CloudTtsFishAudio.PAID_MODEL, activeFishAudioModel(activePaid, engines))
        assertFalse(CloudTtsFishAudio.isSlowFreeModel(activeFishAudioModel(activePaid, engines)))
        assertTrue(CloudTtsFishAudio.isSlowFreeModel(activeFishAudioModel(activeFree, engines)))
    }

    @Test
    fun `active fish model ignores unknown or non-cloud engine selections`() {
        val fish = CloudTtsEngine(
            id = "fish-free",
            name = "免费 Fish",
            provider = CloudTtsProviderType.FishAudio,
            model = CloudTtsFishAudio.FREE_MODEL,
        )
        val activeMissing = GSON.toJson(
            ReadAloudEngineSelection(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = "removed-engine",
            )
        )

        assertEquals("", activeFishAudioModel(null, listOf(fish)))
        assertEquals("", activeFishAudioModel("42", listOf(fish)))
        assertEquals("", activeFishAudioModel(activeMissing, listOf(fish)))
    }
}
