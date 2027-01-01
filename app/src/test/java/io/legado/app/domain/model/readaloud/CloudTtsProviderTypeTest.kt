package io.legado.app.domain.model.readaloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CloudTtsProviderTypeTest {

    @Test
    fun `fish audio is the only retained provider`() {
        assertEquals(CloudTtsProviderType.FishAudio, CloudTtsProviderType.fromStorage("fish_audio"))
        assertEquals(listOf(CloudTtsProviderType.FishAudio), CloudTtsProviderType.entries)
        assertEquals(CloudTtsVoiceCatalogType.Remote, CloudTtsProviderType.FishAudio.profile.voiceCatalogType)
    }

    @Test
    fun `removed legacy providers parse to null instead of falling back`() {
        listOf(
            "openai_speech",
            "gemini_tts",
            "mimo",
            "azure_speech",
            "alibaba_cloud",
            "aws_polly",
            "volcengine",
        ).forEach { storage ->
            assertNull("removed provider $storage must not resolve", CloudTtsProviderType.fromStorage(storage))
        }
    }

    @Test
    fun `blank and unknown provider values parse to null`() {
        assertNull(CloudTtsProviderType.fromStorage(""))
        assertNull(CloudTtsProviderType.fromStorage("  "))
        assertNull(CloudTtsProviderType.fromStorage("fish_audio "))
        assertNull(CloudTtsProviderType.fromStorage("FISH_AUDIO"))
        assertNull(CloudTtsProviderType.fromStorage("unknown_provider"))
    }
}
