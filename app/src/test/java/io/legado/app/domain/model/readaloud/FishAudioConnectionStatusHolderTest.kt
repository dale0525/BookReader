package io.legado.app.domain.model.readaloud

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FishAudioConnectionStatusHolderTest {

    private fun engine(
        apiKey: String = "sk-secret-key",
        model: String = CloudTtsFishAudio.FREE_MODEL,
        baseUrl: String = CloudTtsFishAudio.DEFAULT_BASE_URL,
    ) = CloudTtsEngine(
        id = "fish-1",
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
    )

    @Before
    fun setUp() {
        FishAudioConnectionStatusHolder.clear()
    }

    @After
    fun tearDown() {
        FishAudioConnectionStatusHolder.clear()
    }

    @Test
    fun `records only sha256 fingerprint and never plaintext api key`() {
        val apiKey = "sk-secret-key-123"
        FishAudioConnectionStatusHolder.record(
            engineId = "fish-1",
            apiKey = apiKey,
            model = CloudTtsFishAudio.FREE_MODEL,
            baseUrl = CloudTtsFishAudio.DEFAULT_BASE_URL,
            state = FishAudioConnectionState.AuthError,
            now = 1234L,
        )
        val record = FishAudioConnectionStatusHolder.status.value!!
        assertEquals("fish-1", record.engineId)
        assertEquals(1234L, record.updatedAt)
        assertEquals(FishAudioConnectionState.AuthError, record.state)
        assertEquals(64, record.fingerprint.length)
        assertTrue(record.fingerprint.matches(Regex("[0-9a-f]{64}")))
        assertFalse(record.fingerprint.contains(apiKey))
        assertFalse(record.toString().contains(apiKey))
    }

    @Test
    fun `auth error matches same engine config and resets when config changes`() {
        val fish = engine()
        FishAudioConnectionStatusHolder.record(
            engineId = fish.id,
            apiKey = fish.apiKey,
            model = fish.model,
            baseUrl = fish.baseUrl,
            state = FishAudioConnectionState.AuthError,
        )
        val record = FishAudioConnectionStatusHolder.status.value!!
        assertTrue(record.matches(fish))
        assertFalse(record.matches(engine(apiKey = "sk-other")))
        assertFalse(record.matches(engine(model = CloudTtsFishAudio.PAID_MODEL)))
        assertFalse(record.matches(engine(baseUrl = "https://other.example.test")))
        assertFalse(record.matches(fish.copy(id = "fish-2")))
    }

    @Test
    fun `clear and blank api key reset the record`() {
        val fish = engine()
        FishAudioConnectionStatusHolder.record(
            engineId = fish.id,
            apiKey = fish.apiKey,
            model = fish.model,
            baseUrl = fish.baseUrl,
            state = FishAudioConnectionState.Verified,
        )
        assertTrue(FishAudioConnectionStatusHolder.status.value != null)
        FishAudioConnectionStatusHolder.record(
            engineId = fish.id,
            apiKey = "   ",
            model = fish.model,
            baseUrl = fish.baseUrl,
            state = FishAudioConnectionState.AuthError,
        )
        assertNull(FishAudioConnectionStatusHolder.status.value)
        FishAudioConnectionStatusHolder.record(
            engineId = fish.id,
            apiKey = fish.apiKey,
            model = fish.model,
            baseUrl = fish.baseUrl,
            state = FishAudioConnectionState.OtherError,
        )
        FishAudioConnectionStatusHolder.clear()
        assertNull(FishAudioConnectionStatusHolder.status.value)
    }
}
