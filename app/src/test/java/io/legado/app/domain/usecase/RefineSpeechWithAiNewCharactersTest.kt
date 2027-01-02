package io.legado.app.domain.usecase

import android.app.Application
import com.google.gson.JsonParser
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.data.repository.ChapterSpeechRepository
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysisResult
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.support.InMemoryAppDatabaseFixture
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import splitties.init.injectAsAppCtx

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class RefineSpeechWithAiNewCharactersTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private lateinit var knowledge: BookKnowledgeRepository
    private lateinit var speech: ChapterSpeechRepository
    private val bookUrl = "book-new-chars"
    private val paragraphs = listOf(CanonicalSpeechParagraph(0, "你好。", 0))
    private val policy = ContentSplitPolicy.SentenceLevel

    @Before
    fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.injectAsAppCtx()
        fixture = InMemoryAppDatabaseFixture(app)
        knowledge = BookKnowledgeRepository(fixture.database.bookKnowledgeDao)
        speech = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
    }

    @After
    fun tearDown() {
        fixture.close()
    }

    @Test
    fun `rule with ai creates new character and second entry hits V1 cache with zero new AI calls`() =
        runBlocking {
            val aiCalls = AtomicInteger()
            var captured: AiGenerateRequest? = null
            val textGateway = NewCharsFakeAiTextGateway { request ->
                captured = request
                aiCalls.incrementAndGet()
                val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
                val segmentId = payload.getAsJsonArray("segments")
                    .first().asJsonObject.get("segmentId").asString
                """{
                    "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_1","emotion":"neutral","confidence":0.9}],
                    "newCharacters":[{"tempId":"tmp_1","name":"张三","aliases":["小张"],"voiceGender":"male","voiceAgeBand":"young_adult","personality":"沉稳","voiceSearchKeywords":["青年男声"]}]
                }""".trimIndent()
            }
            val useCase = refineUseCase(textGateway)
            val v0 = seedRuleAnalysis(useCase)
            val result = useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = v0.analysis, segments = v0.segments, fromCache = false,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = policy,
                now = 1_000L,
            )

            assertEquals(1, aiCalls.get())
            assertEquals(90_000L, captured!!.timeoutMillis)
            val profile = knowledge.getCharacterProfiles(bookUrl, 10).single()
            assertEquals("张三", profile.name)
            assertEquals(BookCharacterProfile.STATUS_ACTIVE, profile.status)
            assertEquals(BookCharacterProfile.SOURCE_AI, profile.source)
            assertEquals(BookCharacterProfile.VOICE_GENDER_MALE, profile.voiceGender)
            assertEquals(BookCharacterProfile.VOICE_AGE_YOUNG_ADULT, profile.voiceAgeBand)
            assertEquals("沉稳", profile.personality)
            assertTrue(profile.aliasesJson.contains("小张"))

            val segment = result.segments.single()
            assertEquals("你好。", segment.text)
            assertEquals(profile.id, segment.characterId)
            assertEquals("张三", segment.characterName)
            assertEquals(SpeechRoleType.Character, segment.roleType)
            assertEquals(SpeechResolutionSource.Ai, segment.source)
            val v1Version = useCase.resolverVersion(
                bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
            )
            assertEquals(v1Version, result.analysis.resolverVersion)
            assertEquals(
                SpeechIdentity.analysisId(bookUrl, 0, v0.contentHash, v1Version),
                result.analysis.id,
            )
            assertEquals(segment.analysisId, result.analysis.id)
            assertEquals(
                listOf("青年男声"),
                useCase.consumeVoiceSearchKeywords(bookUrl, 0)[profile.id],
            )

            // 二次进入：V1 缓存命中，本地角色修订号一致，AI 零重复调用。
            val snapshot = useCase.prepareSnapshot(
                bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
            )
            assertEquals(v1Version, snapshot.resolverVersion)
            val analyzed = AnalyzeChapterSpeechUseCase(speech)(
                bookUrl = bookUrl,
                chapterIndex = 0,
                paragraphs = paragraphs,
                resolverVersion = snapshot.resolverVersion,
                policy = policy,
            )
            assertTrue(analyzed.fromCache)
            val resolved = ResolveLocalSpeakersUseCase(knowledge, speech)(
                analysisResult = analyzed,
                paragraphs = paragraphs,
                prefetchedProfiles = snapshot.profiles,
            )
            assertTrue(resolved.fromCache)
            val second = useCase(
                analysisResult = resolved,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = policy,
                snapshot = snapshot,
            )
            assertEquals(1, aiCalls.get())
            assertEquals(profile.id, second.segments.single().characterId)
            assertEquals(result.analysis.id, second.analysis.id)
        }

    @Test
    fun `ai understanding accepts newCharacters and reuses V1 cache without another AI call`() =
        runBlocking {
            val aiCalls = AtomicInteger()
            val textGateway = NewCharsFakeAiTextGateway { request ->
                aiCalls.incrementAndGet()
                val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
                val atomId = payload.getAsJsonArray("atoms")
                    .first().asJsonObject.get("atomId").asString
                """{
                    "segments":[{"atomIds":["$atomId"],"roleType":"character","characterId":"tmp_2","emotion":"calm","confidence":0.92}],
                    "newCharacters":[{"tempId":"tmp_2","name":"李四","aliases":[],"voiceGender":"male","voiceAgeBand":"adult","personality":"冷静","voiceSearchKeywords":["中年男声"]}]
                }""".trimIndent()
            }
            val useCase = refineUseCase(textGateway)
            val v0 = seedRuleAnalysis(useCase)
            val result = useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = v0.analysis, segments = v0.segments, fromCache = false,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.AiUnderstanding,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = policy,
                now = 1_000L,
            )

            assertEquals(1, aiCalls.get())
            val profile = knowledge.getCharacterProfiles(bookUrl, 10).single()
            assertEquals("李四", profile.name)
            assertEquals(profile.id, result.segments.single().characterId)
            assertEquals("你好。", result.segments.single().text)
            val v1Version = useCase.resolverVersion(
                bookUrl, SpeechAnalysisMode.AiUnderstanding, policy, AiReasoningLevel.OFF,
            )
            assertEquals(v1Version, result.analysis.resolverVersion)

            val snapshot = useCase.prepareSnapshot(
                bookUrl, SpeechAnalysisMode.AiUnderstanding, policy, AiReasoningLevel.OFF,
            )
            val analyzed = AnalyzeChapterSpeechUseCase(speech)(
                bookUrl = bookUrl,
                chapterIndex = 0,
                paragraphs = paragraphs,
                resolverVersion = snapshot.resolverVersion,
                policy = policy,
            )
            val resolved = ResolveLocalSpeakersUseCase(knowledge, speech)(
                analysisResult = analyzed,
                paragraphs = paragraphs,
                prefetchedProfiles = snapshot.profiles,
            )
            assertTrue(resolved.fromCache)
            val second = useCase(
                analysisResult = resolved,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.AiUnderstanding,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = policy,
                snapshot = snapshot,
            )
            assertEquals(1, aiCalls.get())
            assertTrue(second.fromCache)
            assertEquals(profile.id, second.segments.single().characterId)
        }

    @Test
    fun `alias match merges into existing active profile without new profile or updatedAt bump`() =
        runBlocking {
            val existing = BookCharacterProfile(
                id = "existing-1",
                bookUrl = bookUrl,
                name = "张三",
                aliasesJson = "[\"小张\"]",
                status = BookCharacterProfile.STATUS_ACTIVE,
                createdAt = 100L,
                updatedAt = 123L,
            )
            knowledge.upsertCharacterProfile(existing)
            val useCase = refineUseCase(NewCharsFakeAiTextGateway { request ->
                val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
                val segmentId = payload.getAsJsonArray("segments")
                    .first().asJsonObject.get("segmentId").asString
                """{
                    "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_alias","emotion":"neutral","confidence":0.9}],
                    "newCharacters":[{"tempId":"tmp_alias","name":"小张","aliases":[],"voiceGender":"male","voiceAgeBand":"adult","personality":"","voiceSearchKeywords":["青年男声"]}]
                }""".trimIndent()
            })
            val v0 = seedRuleAnalysis(useCase)
            val result = useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = v0.analysis, segments = v0.segments, fromCache = false,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = policy,
                now = 2_000L,
            )

            val profiles = knowledge.getCharacterProfiles(bookUrl, 10)
            assertEquals(1, profiles.size)
            assertEquals("existing-1", profiles.single().id)
            assertEquals(123L, profiles.single().updatedAt)
            assertEquals("existing-1", result.segments.single().characterId)
            assertEquals("张三", result.segments.single().characterName)
            assertEquals(v0.analysis.resolverVersion, result.analysis.resolverVersion)
        }

    @Test
    fun `disabled existing profile is not revived and tempId resolves to null`() = runBlocking {
        knowledge.upsertCharacterProfile(
            BookCharacterProfile(
                id = "disabled-1",
                bookUrl = bookUrl,
                name = "李四",
                status = BookCharacterProfile.STATUS_DISABLED,
                createdAt = 100L,
                updatedAt = 111L,
            ),
        )
        val useCase = refineUseCase(NewCharsFakeAiTextGateway { request ->
            val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
            val segmentId = payload.getAsJsonArray("segments")
                .first().asJsonObject.get("segmentId").asString
            """{
                "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_disabled","emotion":"neutral","confidence":0.9}],
                "newCharacters":[{"tempId":"tmp_disabled","name":"李四","aliases":[],"voiceGender":"male","voiceAgeBand":"adult","personality":"","voiceSearchKeywords":[]}]
            }""".trimIndent()
        })
        val v0 = seedRuleAnalysis(useCase)
        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = v0.analysis, segments = v0.segments, fromCache = false,
            ),
            paragraphs = paragraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = policy,
            now = 2_000L,
        )

        val profiles = knowledge.getCharacterProfiles(bookUrl, 10)
        assertEquals(1, profiles.size)
        assertEquals(BookCharacterProfile.STATUS_DISABLED, profiles.single().status)
        assertEquals(111L, profiles.single().updatedAt)
        assertNull(result.segments.single().characterId)
        assertEquals("", result.segments.single().characterName)
    }

    @Test
    fun `concurrent re-entry creates only one profile`() = runBlocking {
        val useCase = refineUseCase(NewCharsFakeAiTextGateway { request ->
            val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
            val segmentId = payload.getAsJsonArray("segments")
                .first().asJsonObject.get("segmentId").asString
            """{
                "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_race","emotion":"neutral","confidence":0.9}],
                "newCharacters":[{"tempId":"tmp_race","name":"王五","aliases":[],"voiceGender":"male","voiceAgeBand":"adult","personality":"","voiceSearchKeywords":["青年男声"]}]
            }""".trimIndent()
        })
        val v0 = seedRuleAnalysis(useCase)
        coroutineScope {
            listOf(
                async(Dispatchers.Default) {
                    useCase(
                        analysisResult = ChapterSpeechAnalysisResult(
                            analysis = v0.analysis, segments = v0.segments, fromCache = false,
                        ),
                        paragraphs = paragraphs,
                        mode = SpeechAnalysisMode.RuleWithAi,
                        reasoningLevel = AiReasoningLevel.OFF,
                        policy = policy,
                        now = 3_000L,
                    )
                },
                async(Dispatchers.Default) {
                    useCase(
                        analysisResult = ChapterSpeechAnalysisResult(
                            analysis = v0.analysis, segments = v0.segments, fromCache = false,
                        ),
                        paragraphs = paragraphs,
                        mode = SpeechAnalysisMode.RuleWithAi,
                        reasoningLevel = AiReasoningLevel.OFF,
                        policy = policy,
                        now = 3_001L,
                    )
                },
            ).awaitAll()
        }
        val profiles = knowledge.getCharacterProfiles(bookUrl, 10)
        assertEquals(1, profiles.size)
        assertEquals("王五", profiles.single().name)
    }

    private fun refineUseCase(textGateway: NewCharsFakeAiTextGateway) = RefineSpeechWithAiUseCase(
        aiProfileGateway = NewCharsFakeAiProfileGateway(preset()),
        aiTextGateway = textGateway,
        bookKnowledgeGateway = knowledge,
        chapterSpeechGateway = speech,
    )

    private suspend fun seedRuleAnalysis(
        useCase: RefineSpeechWithAiUseCase,
    ): SeededAnalysis {
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val version = useCase.resolverVersion(
            bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
        )
        val analysisId = SpeechIdentity.analysisId(bookUrl, 0, contentHash, version)
        val segment = ChapterSpeechSegment(
            id = SpeechIdentity.segmentId(analysisId, 0, 0, 3),
            analysisId = analysisId,
            bookUrl = bookUrl,
            chapterIndex = 0,
            paragraphIndex = 0,
            start = 0,
            end = 3,
            chapterPosition = 0,
            text = "你好。",
            roleType = SpeechRoleType.Character,
            confidence = 0.5f,
            source = SpeechResolutionSource.Rule,
            createdAt = 100L,
            updatedAt = 100L,
        )
        val analysis = ChapterSpeechAnalysis(
            id = analysisId,
            bookUrl = bookUrl,
            chapterIndex = 0,
            contentHash = contentHash,
            resolverVersion = version,
            characterRevision = "",
            status = SpeechAnalysisStatus.Partial,
            createdAt = 100L,
            updatedAt = 100L,
        )
        speech.saveAnalysis(analysis, listOf(segment))
        return SeededAnalysis(analysis, listOf(segment), contentHash)
    }

    private fun preset() = AiTaskPresetConfig(
        id = "preset-analysis",
        taskType = AiTaskType.ANALYZE_SPEECH,
        name = "Default Analysis",
        model = AiModelConfig(
            id = "model-1",
            provider = AiProviderConfig(
                id = "provider",
                name = "Provider",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://example.com/v1",
                apiKey = "test",
            ),
            displayName = "Model",
            modelId = "model-id",
            defaultParams = AiGenerationParams(reasoningLevel = AiReasoningLevel.OFF),
        ),
        promptTemplate = "prompt",
        params = AiGenerationParams(temperature = 0.7f, reasoningLevel = AiReasoningLevel.OFF),
    )

    private data class SeededAnalysis(
        val analysis: ChapterSpeechAnalysis,
        val segments: List<ChapterSpeechSegment>,
        val contentHash: String,
    )
}

private class NewCharsFakeAiTextGateway(
    private val respond: suspend (AiGenerateRequest) -> String,
) : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> =
        Result.success(AiGenerateResponse(respond(request)))

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class NewCharsFakeAiProfileGateway(
    var preset: AiTaskPresetConfig?,
) : AiProfileGateway {
    override fun observeProviders(): Flow<List<AiProviderProfile>> = flowOf(emptyList())
    override fun observeModels(): Flow<List<AiModelProfile>> = flowOf(emptyList())
    override fun observePresets(): Flow<List<AiTaskPreset>> = flowOf(emptyList())
    override suspend fun getProvider(id: String): AiProviderProfile? = null
    override suspend fun getModel(id: String): AiModelProfile? = null
    override suspend fun getModelConfig(id: String): AiModelConfig? = preset?.model
    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? =
        preset?.takeIf { it.taskType == taskType }

    override suspend fun getProviderApiKey(providerId: String): String = ""
    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = error("unused")
    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = error("unused")
    override suspend fun importProviderModels(
        providerId: String,
        models: List<AiAvailableModel>,
    ): List<AiModelProfile> = emptyList()

    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig = preset!!
    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig = preset!!
    override suspend fun saveTaskPreset(
        taskType: String,
        promptTemplate: String,
        temperature: Float,
        maxOutputTokens: Int,
        reasoningLevel: AiReasoningLevel?,
    ): AiTaskPresetConfig = preset!!

    override suspend fun deleteProvider(providerId: String) = Unit
    override suspend fun deleteModel(modelId: String) = Unit
}
