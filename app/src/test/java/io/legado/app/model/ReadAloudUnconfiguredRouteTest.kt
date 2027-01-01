package io.legado.app.model

import android.app.Application
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.service.HttpReadAloudService
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ReadAloudUnconfiguredRouteTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var settingsGateway: FakeSettingsGateway

    @Before
    fun setUp() {
        RuntimeEnvironment.getApplication().injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(RuntimeEnvironment.getApplication())
        stopKoin()
        settingsGateway = FakeSettingsGateway()
        startKoin { modules(module { single<ReadAloudSettingsGateway> { settingsGateway } }) }
    }

    @After
    fun tearDown() {
        fixture.close()
        stopKoin()
    }

    private fun selection(engineType: String, engineId: String, speakerId: String = "") =
        GSON.toJson(ReadAloudEngineSelection(engineType, engineId, speakerId, "测试引擎"))

    private fun bookWith(engine: String?) = Book(
        bookUrl = "https://route.test/book",
        name = "路由测试",
    ).apply { setTtsEngine(engine) }

    private fun assertUnconfigured(engine: String?) {
        val route = ReadAloud.resolveReadAloudRoute(bookWith(engine))
        assertTrue("expected unconfigured for $engine", route.isUnconfigured)
        assertEquals(ReadAloud.ReadAloudRoute.Unconfigured, route)
    }

    @Test
    fun `empty blank and legacy engine values are unconfigured`() {
        assertUnconfigured(null)
        assertUnconfigured("")
        assertUnconfigured("   ")
        assertUnconfigured("42")
        assertUnconfigured("0")
        assertUnconfigured("""{"title":"系统音色","value":"com.example.tts"}""")
        assertUnconfigured("""{"engineType":"cloud_tts"}""")
        assertUnconfigured("""{"engineType":"cloud_tts","engineId":null}""")
        assertUnconfigured("not json")
        assertUnconfigured(selection(ReadAloudVoice.ENGINE_SYSTEM, "com.example.tts"))
        assertUnconfigured(selection(ReadAloudVoice.ENGINE_HTTP, "42"))
    }

    @Test
    fun `removed cloud providers and unknown engines are unconfigured`() = runBlocking {
        val removed = listOf(
            "openai_speech", "gemini_tts", "mimo", "azure_speech",
            "alibaba_cloud", "aws_polly", "volcengine",
        )
        removed.forEach { provider ->
            val id = "removed-$provider"
            appDb.cloudTtsEngineDao.upsert(
                CloudTtsEngineEntity(id = id, name = provider, provider = provider, enabled = true)
            )
            assertUnconfigured(selection(ReadAloudVoice.ENGINE_CLOUD, id))
        }
        assertUnconfigured(selection(ReadAloudVoice.ENGINE_CLOUD, "missing-engine"))
        assertUnconfigured(selection(ReadAloudVoice.ENGINE_CLOUD, " "))
    }

    @Test
    fun `disabled fish engine is unconfigured`() = runBlocking {
        appDb.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "fish-disabled",
                name = "Fish",
                provider = CloudTtsProviderType.FishAudio.storageValue,
                enabled = false,
            )
        )
        assertUnconfigured(selection(ReadAloudVoice.ENGINE_CLOUD, "fish-disabled"))
    }

    @Test
    fun `enabled fish engine resolves to cloud playback service`() = runBlocking {
        appDb.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "fish-enabled",
                name = "Fish",
                provider = CloudTtsProviderType.FishAudio.storageValue,
                enabled = true,
            )
        )
        val route = ReadAloud.resolveReadAloudRoute(
            bookWith(selection(ReadAloudVoice.ENGINE_CLOUD, "fish-enabled", "speaker-a"))
        )
        assertFalse(route.isUnconfigured)
        assertEquals(HttpReadAloudService::class.java, route.aloudClass)
        assertEquals(ReadAloudVoice.ENGINE_CLOUD, route.defaultEngineType)
        assertEquals("fish-enabled", route.defaultEngineId)
        assertEquals("speaker-a", route.defaultSpeakerId)
        assertNull(
            "existing route must reach playback service and play local cache first",
            resolveReadAloudPlaybackIssue(route),
        )
    }

    @Test
    fun `book override wins over global setting`() = runBlocking {
        appDb.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = "fish-enabled",
                name = "Fish",
                provider = CloudTtsProviderType.FishAudio.storageValue,
                enabled = true,
            )
        )
        settingsGateway.settings.value = ReadAloudSettings(
            ttsEngine = selection(ReadAloudVoice.ENGINE_CLOUD, "fish-enabled"),
        )
        val globalRoute = ReadAloud.resolveReadAloudRoute(bookWith(null))
        assertFalse(globalRoute.isUnconfigured)
        assertEquals("fish-enabled", globalRoute.defaultEngineId)
        val overrideRoute = ReadAloud.resolveReadAloudRoute(
            bookWith(selection(ReadAloudVoice.ENGINE_CLOUD, "missing-engine"))
        )
        assertTrue(overrideRoute.isUnconfigured)
    }

    private class FakeSettingsGateway : ReadAloudSettingsGateway {
        override val settings = MutableStateFlow(ReadAloudSettings())
        override val currentSettings get() = settings.value
        override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
            settings.value = transform(settings.value)
        }
    }
}
