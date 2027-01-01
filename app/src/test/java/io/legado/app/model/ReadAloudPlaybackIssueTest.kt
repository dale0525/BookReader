package io.legado.app.model

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.FishAudioConnectionRecord
import io.legado.app.domain.model.readaloud.FishAudioConnectionState
import io.legado.app.domain.model.readaloud.FishAudioConnectionStatusHolder
import io.legado.app.service.HttpReadAloudService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadAloudPlaybackIssueTest {
    private val configuredEngine = CloudTtsEngine(
        id = "fish",
        name = "Fish",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = "https://gateway.example.com/v1",
        apiKey = "test-key",
        model = "fishaudio/s3-pro-free",
        enabled = true,
    )

    private fun route(
        aloudClass: Class<*>? = HttpReadAloudService::class.java,
    ) = ReadAloud.ReadAloudRoute(
        aloudClass = aloudClass,
        httpTts = null,
        defaultEngineType = "cloud_tts",
        defaultEngineId = "fish",
        defaultSpeakerId = "",
    )

    private fun connectionRecord(
        engine: CloudTtsEngine,
        state: FishAudioConnectionState,
    ) = FishAudioConnectionRecord(
        engineId = engine.id,
        fingerprint = FishAudioConnectionStatusHolder.configFingerprint(
            engine.apiKey, engine.model, engine.baseUrl,
        ),
        state = state,
        updatedAt = 1L,
    )

    @Test
    fun `unconfigured route reports gateway not configured`() {
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudPlaybackIssue(ReadAloud.ReadAloudRoute.Unconfigured),
        )
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudPlaybackIssue(route(aloudClass = null)),
        )
    }

    @Test
    fun `existing route is not intercepted before playback even when gateway is incomplete`() {
        assertNull(resolveReadAloudPlaybackIssue(route()))
    }

    @Test
    fun `synthesis issue reports gateway not configured for missing or incomplete engine`() {
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudSynthesisIssue(null),
        )
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudSynthesisIssue(configuredEngine.copy(apiKey = "")),
        )
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudSynthesisIssue(configuredEngine.copy(model = "")),
        )
        assertEquals(
            ReadAloudConfigurationIssue.GatewayNotConfigured,
            resolveReadAloudSynthesisIssue(configuredEngine.copy(baseUrl = "")),
        )
    }

    @Test
    fun `synthesis issue reports invalid key only for matching auth error record`() {
        val record = connectionRecord(configuredEngine, FishAudioConnectionState.AuthError)
        assertEquals(
            ReadAloudConfigurationIssue.ApiKeyInvalid,
            resolveReadAloudSynthesisIssue(configuredEngine, record),
        )
        assertNull(
            resolveReadAloudSynthesisIssue(configuredEngine, record.copy(engineId = "other")),
        )
        assertNull(
            resolveReadAloudSynthesisIssue(
                configuredEngine,
                connectionRecord(configuredEngine, FishAudioConnectionState.Verified),
            ),
        )
        assertNull(resolveReadAloudSynthesisIssue(configuredEngine, null))
    }
}
