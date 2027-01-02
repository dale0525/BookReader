package io.legado.app.di

import android.app.Application
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.data.repository.BookRepository
import io.legado.app.data.repository.ChapterSpeechRepository
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.usecase.AutoCastOnlineVoicesUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class AppModuleReadAloudDiTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `appModule resolves autocast and prepare plan without Function2 bean`() {
        val koin = koinApplication {
            allowOverride(true)
            modules(
                appModule,
                module {
                    single<AiProfileGateway> { DiFakeAiProfileGateway() }
                    single<AiTextGateway> { DiFakeAiTextGateway() }
                    single<BookKnowledgeGateway> {
                        BookKnowledgeRepository(
                            fixture.database.bookKnowledgeDao,
                            fixture.database,
                        )
                    }
                    single<ReadAloudVoiceGateway> {
                        ReadAloudVoiceRepository(
                            fixture.database.readAloudVoiceDao,
                            fixture.database,
                        )
                    }
                    single<CloudTtsEngineGateway> { DiFakeCloudTtsEngineGateway() }
                    single<ReadAloudSettingsGateway> { DiFakeReadAloudSettingsGateway() }
                    single<ChapterSpeechGateway> {
                        ChapterSpeechRepository(fixture.database.chapterSpeechDao)
                    }
                    single<BookRepository> {
                        BookRepository(
                            fixture.database.bookDao,
                            fixture.database.bookChapterDao,
                            fixture.database,
                        )
                    }
                },
            )
        }.koin
        try {
            val autoCast = koin.get<AutoCastOnlineVoicesUseCase>()
            val prepare = koin.get<PrepareChapterSpeechPlanUseCase>()

            assertNotNull(autoCast)
            assertNotNull(prepare)
            assertSame(autoCast, koin.get<AutoCastOnlineVoicesUseCase>())
        } finally {
            koin.close()
        }
    }
}

private class DiFakeAiProfileGateway : AiProfileGateway {
    override fun observeProviders(): Flow<List<AiProviderProfile>> = flowOf(emptyList())
    override fun observeModels(): Flow<List<AiModelProfile>> = flowOf(emptyList())
    override fun observePresets(): Flow<List<AiTaskPreset>> = flowOf(emptyList())
    override suspend fun getProvider(id: String): AiProviderProfile? = null
    override suspend fun getModel(id: String): AiModelProfile? = null
    override suspend fun getModelConfig(id: String): AiModelConfig? = null
    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? = null
    override suspend fun getProviderApiKey(providerId: String): String = ""
    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = error("unused")
    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = error("unused")
    override suspend fun importProviderModels(
        providerId: String,
        models: List<AiAvailableModel>,
    ): List<AiModelProfile> = emptyList()

    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig =
        error("unused")

    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig =
        error("unused")

    override suspend fun saveTaskPreset(
        taskType: String,
        promptTemplate: String,
        temperature: Float,
        maxOutputTokens: Int,
        reasoningLevel: AiReasoningLevel?,
    ): AiTaskPresetConfig = error("unused")

    override suspend fun deleteProvider(providerId: String) = Unit
    override suspend fun deleteModel(modelId: String) = Unit
}

private class DiFakeAiTextGateway : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> =
        Result.success(AiGenerateResponse("{}"))

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class DiFakeCloudTtsEngineGateway : CloudTtsEngineGateway {
    override fun observeAll(): Flow<List<CloudTtsEngine>> = flowOf(emptyList())
    override suspend fun getAll(): List<CloudTtsEngine> = emptyList()
    override suspend fun get(id: String): CloudTtsEngine? = null
    override suspend fun upsert(engine: CloudTtsEngine) = Unit
    override suspend fun delete(engine: CloudTtsEngine) = Unit
}

private class DiFakeReadAloudSettingsGateway : ReadAloudSettingsGateway {
    private val state = MutableStateFlow(ReadAloudSettings())
    override val currentSettings: ReadAloudSettings get() = state.value
    override val settings: Flow<ReadAloudSettings> = state
    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        state.value = transform(state.value)
    }
}
