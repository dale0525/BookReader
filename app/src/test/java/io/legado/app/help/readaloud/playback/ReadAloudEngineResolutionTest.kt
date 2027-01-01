package io.legado.app.help.readaloud.playback

import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.utils.GSON
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAloudEngineResolutionTest {
    private fun engine(
        id: String = "fish-1",
        apiKey: String = "key",
        baseUrl: String = "https://gateway.example.com/v1",
        model: String = "s3-pro-free",
        enabled: Boolean = true,
    ) = CloudTtsEngine(
        id = id,
        name = "Fish Audio",
        provider = CloudTtsProviderType.FishAudio,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
        enabled = enabled,
    )

    private fun selection(engineId: String = "fish-1") = GSON.toJson(
        mapOf(
            "engineType" to "cloud_tts",
            "engineId" to engineId,
            "speakerId" to "speaker-a",
        )
    )

    @Test
    fun `effective engine falls back on blank override but rejects invalid override`() {
        val valid = engine()
        assertEquals(
            valid,
            resolveEffectiveReadAloudEngine(listOf(valid), selection("fish-1"), "   "),
        )
        assertNull(
            resolveEffectiveReadAloudEngine(
                listOf(valid),
                selection("fish-1"),
                GSON.toJson(mapOf("engineType" to "system", "engineId" to "system")),
            )
        )
        assertNull(
            resolveEffectiveReadAloudEngine(
                listOf(valid),
                selection("fish-1"),
                selection("deleted-engine"),
            )
        )
        assertNull(
            resolveEffectiveReadAloudEngine(
                listOf(valid.copy(enabled = false)),
                selection("fish-1"),
                null,
            )
        )
    }

    @Test
    fun `gateway configured requires enabled valid url nonblank key and model`() {
        assertTrue(isReadAloudGatewayConfigured(engine()))
        assertFalse(isReadAloudGatewayConfigured(engine(apiKey = "")))
        assertFalse(isReadAloudGatewayConfigured(engine(apiKey = "   ")))
        assertFalse(isReadAloudGatewayConfigured(engine(baseUrl = "")))
        assertFalse(isReadAloudGatewayConfigured(engine(baseUrl = "http://example.com/v1")))
        assertFalse(isReadAloudGatewayConfigured(engine(model = "")))
        assertFalse(isReadAloudGatewayConfigured(engine(enabled = false)))
        assertFalse(isReadAloudGatewayConfigured(null))
    }

    @Test
    fun `selectable gateway falls back to newly configured fish gateway when old engine is invalid`() {
        val newGateway = engine(id = "fish-new")
        val oldOverride = selection("deleted-engine")
        assertEquals(
            newGateway,
            resolveSelectableReadAloudGateway(
                engines = listOf(newGateway),
                settingsTtsEngine = oldOverride,
                bookTtsEngine = null,
            ),
        )
        assertEquals(
            newGateway,
            resolveSelectableReadAloudGateway(
                engines = listOf(newGateway),
                settingsTtsEngine = null,
                bookTtsEngine = GSON.toJson(mapOf("engineType" to "system", "engineId" to "system")),
            ),
        )
        // 跨域名清 Key 后引擎仍在库中，但空密钥不可作为选音网关。
        val clearedKey = engine(id = "fish-new", apiKey = "")
        assertNull(
            resolveSelectableReadAloudGateway(
                engines = listOf(clearedKey),
                settingsTtsEngine = oldOverride,
                bookTtsEngine = null,
            )
        )
    }

    @Test
    fun `double fish gateways resolve specified global or book engine instead of first`() {
        val engineA = engine(id = "fish-a")
        val engineB = engine(id = "fish-b")
        val engines = listOf(engineA, engineB)

        assertEquals(
            engineB,
            resolveSelectableReadAloudGateway(
                engines = engines,
                settingsTtsEngine = selection("fish-b"),
                bookTtsEngine = null,
            ),
        )
        assertEquals(
            engineB,
            resolveSelectableReadAloudGateway(
                engines = engines,
                settingsTtsEngine = selection("fish-a"),
                bookTtsEngine = selection("fish-b"),
            ),
        )
        // 未指定时明确取稳定排首的可用 Fish 网关。
        assertEquals(
            engineA,
            resolveSelectableReadAloudGateway(
                engines = engines,
                settingsTtsEngine = null,
                bookTtsEngine = null,
            ),
        )
        // 覆盖失效/无效时回落到下一个可用网关，不返回无效的 B。
        val invalidB = engine(id = "fish-b", apiKey = "")
        assertEquals(
            engineA,
            resolveSelectableReadAloudGateway(
                engines = listOf(engineA, invalidB),
                settingsTtsEngine = selection("fish-b"),
                bookTtsEngine = null,
            ),
        )
        assertNull(
            resolveSelectableReadAloudGateway(
                engines = listOf(invalidB),
                settingsTtsEngine = selection("fish-b"),
                bookTtsEngine = null,
            )
        )
    }
}
