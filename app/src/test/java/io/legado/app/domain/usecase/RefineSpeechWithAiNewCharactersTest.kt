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
import io.legado.app.data.dao.BookKnowledgeDao
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.data.entities.CloudTtsEngineEntity
import io.legado.app.data.repository.BookKnowledgeRepository
import io.legado.app.data.repository.ChapterSpeechRepository
import io.legado.app.data.repository.ReadAloudVoiceRepository
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.DiscoveredCharacterCandidate
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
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
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.FishAudioVoiceFeatureParser
import io.legado.app.help.readaloud.playback.FishAudioVoicePage
import io.legado.app.help.readaloud.playback.FishAudioVoiceQuery
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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
        knowledge = BookKnowledgeRepository(fixture.database.bookKnowledgeDao, fixture.database)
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

    @Test
    fun `multi chunk same tempId maps to distinct scoped new characters`() = runBlocking {
        val textA = "甲".repeat(4_000)
        val textB = "乙".repeat(4_000)
        val bigParagraphs = listOf(
            CanonicalSpeechParagraph(0, textA, 0),
            CanonicalSpeechParagraph(1, textB, 4_000),
        )
        val contentHash = SpeechIdentity.chapterContentHash(bigParagraphs)
        val useCase = refineUseCase(NewCharsFakeAiTextGateway { request ->
            val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
            val segment = payload.getAsJsonArray("segments").first().asJsonObject
            val segmentId = segment.get("segmentId").asString
            val text = segment.get("text").asString
            val isFirstChunk = text.startsWith("甲")
            val name = if (isFirstChunk) "张三" else "李四"
            val gender = if (isFirstChunk) "male" else "female"
            val keyword = if (isFirstChunk) "青年男声" else "温柔女声"
            """{
                "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_1","emotion":"neutral","confidence":0.9}],
                "newCharacters":[{"tempId":"tmp_1","name":"$name","aliases":[],"voiceGender":"$gender","voiceAgeBand":"young_adult","personality":"","voiceSearchKeywords":["$keyword"]}]
            }""".trimIndent()
        })
        val version = useCase.resolverVersion(
            bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
        )
        val analysisId = SpeechIdentity.analysisId(bookUrl, 0, contentHash, version)
        fun bigSegment(paragraphIndex: Int, text: String): ChapterSpeechSegment =
            ChapterSpeechSegment(
                id = SpeechIdentity.segmentId(analysisId, paragraphIndex, 0, text.length),
                analysisId = analysisId,
                bookUrl = bookUrl,
                chapterIndex = 0,
                paragraphIndex = paragraphIndex,
                start = 0,
                end = text.length,
                chapterPosition = paragraphIndex * 4_000,
                text = text,
                roleType = SpeechRoleType.Character,
                confidence = 0.5f,
                source = SpeechResolutionSource.Rule,
                createdAt = 100L,
                updatedAt = 100L,
            )
        val segments = listOf(bigSegment(0, textA), bigSegment(1, textB))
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
        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis, segments = segments, fromCache = false,
            ),
            paragraphs = bigParagraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = policy,
            now = 1_000L,
        )

        val profiles = knowledge.getCharacterProfiles(bookUrl, 10)
        assertEquals(2, profiles.size)
        val zhang = profiles.first { it.name == "张三" }
        val li = profiles.first { it.name == "李四" }
        assertEquals(BookCharacterProfile.VOICE_GENDER_MALE, zhang.voiceGender)
        assertEquals(BookCharacterProfile.VOICE_GENDER_FEMALE, li.voiceGender)
        val resultSegments = result.segments.sortedBy { it.paragraphIndex }
        assertEquals(2, resultSegments.size)
        assertEquals(textA, resultSegments[0].text)
        assertEquals(textB, resultSegments[1].text)
        assertEquals(zhang.id, resultSegments[0].characterId)
        assertEquals("张三", resultSegments[0].characterName)
        assertEquals(li.id, resultSegments[1].characterId)
        assertEquals("李四", resultSegments[1].characterName)
        assertEquals(2, result.characterPerformances.size)
        assertEquals(
            setOf(zhang.id, li.id),
            result.characterPerformances.map { it.characterId }.toSet(),
        )
    }

    @Test
    fun `v0 to v1 upgrade keeps locked queued and rekeys all segments to v1`() = runBlocking {
        val lockedParagraphs = listOf(CanonicalSpeechParagraph(0, "你好。他说。走吧。", 0))
        val contentHash = SpeechIdentity.chapterContentHash(lockedParagraphs)
        val useCase = refineUseCase(NewCharsFakeAiTextGateway { request ->
            val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
            val segment = payload.getAsJsonArray("segments").first().asJsonObject
            val segmentId = segment.get("segmentId").asString
            """{
                "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_1","emotion":"neutral","confidence":0.9}],
                "newCharacters":[{"tempId":"tmp_1","name":"张三","aliases":[],"voiceGender":"male","voiceAgeBand":"adult","personality":"沉稳","voiceSearchKeywords":["青年男声"]}]
            }""".trimIndent()
        })
        val v0Version = useCase.resolverVersion(
            bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
        )
        val v0AnalysisId = SpeechIdentity.analysisId(bookUrl, 0, contentHash, v0Version)
        fun v0Segment(start: Int, end: Int, text: String, locked: Boolean = false) =
            ChapterSpeechSegment(
                id = SpeechIdentity.segmentId(v0AnalysisId, 0, start, end),
                analysisId = v0AnalysisId,
                bookUrl = bookUrl,
                chapterIndex = 0,
                paragraphIndex = 0,
                start = start,
                end = end,
                chapterPosition = start,
                text = text,
                roleType = SpeechRoleType.Character,
                confidence = 0.5f,
                source = SpeechResolutionSource.Rule,
                userLocked = locked,
                createdAt = 100L,
                updatedAt = 100L,
            )
        val lockedSegment = v0Segment(0, 3, "你好。", locked = true)
        val queuedSegment = v0Segment(3, 6, "他说。")
        val unlockedSegment = v0Segment(6, 9, "走吧。")
        val v0Analysis = ChapterSpeechAnalysis(
            id = v0AnalysisId,
            bookUrl = bookUrl,
            chapterIndex = 0,
            contentHash = contentHash,
            resolverVersion = v0Version,
            characterRevision = "",
            status = SpeechAnalysisStatus.Partial,
            createdAt = 100L,
            updatedAt = 100L,
        )
        val v0Segments = listOf(lockedSegment, queuedSegment, unlockedSegment)
        speech.saveAnalysis(v0Analysis, v0Segments)

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = v0Analysis, segments = v0Segments, fromCache = false,
            ),
            paragraphs = lockedParagraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = policy,
            queuedSegmentIds = setOf(queuedSegment.id),
            now = 1_000L,
        )

        val v1Version = useCase.resolverVersion(
            bookUrl, SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
        )
        val v1AnalysisId = SpeechIdentity.analysisId(bookUrl, 0, contentHash, v1Version)
        assertEquals(v1Version, result.analysis.resolverVersion)
        assertEquals(v1AnalysisId, result.analysis.id)
        val sorted = result.segments.sortedBy { it.start }
        assertEquals(3, sorted.size)
        val locked = sorted.first { it.text == "你好。" }
        assertTrue(locked.userLocked)
        assertEquals(v1AnalysisId, locked.analysisId)
        assertEquals(
            SpeechIdentity.segmentId(v1AnalysisId, 0, 0, 3),
            locked.id,
        )
        val queued = sorted.first { it.text == "他说。" }
        assertEquals(v1AnalysisId, queued.analysisId)
        assertEquals(
            SpeechIdentity.segmentId(v1AnalysisId, 0, 3, 6),
            queued.id,
        )
        val profile = knowledge.getCharacterProfiles(bookUrl, 10).single()
        val ai = sorted.first { it.text == "走吧。" }
        assertEquals(v1AnalysisId, ai.analysisId)
        assertEquals(profile.id, ai.characterId)
        assertEquals(SpeechResolutionSource.Ai, ai.source)
        assertTrue(sorted.all { it.analysisId == v1AnalysisId })
        val saved = speech.getSegments(v1AnalysisId)
        assertEquals(3, saved.size)
        assertTrue(saved.all { it.analysisId == v1AnalysisId })
        assertTrue(saved.first { it.text == "你好。" }.userLocked)
    }

    @Test
    fun `insert conflict remaps active real id and drops non active ghost`() = runBlocking {
        knowledge.upsertCharacterProfile(
            BookCharacterProfile(
                id = "real-active",
                bookUrl = bookUrl,
                name = "张三",
                status = BookCharacterProfile.STATUS_ACTIVE,
                createdAt = 10L,
                updatedAt = 10L,
            ),
        )
        knowledge.upsertCharacterProfile(
            BookCharacterProfile(
                id = "real-disabled",
                bookUrl = bookUrl,
                name = "李四",
                status = BookCharacterProfile.STATUS_DISABLED,
                createdAt = 10L,
                updatedAt = 10L,
            ),
        )
        val hidingDao = HidingBookKnowledgeDao(fixture.database.bookKnowledgeDao)
        val conflictingRepository = BookKnowledgeRepository(hidingDao, fixture.database)
        val result = conflictingRepository.resolveAndCreateCharacters(
            bookUrl = bookUrl,
            candidates = listOf(
                DiscoveredCharacterCandidate(
                    tempId = "t1",
                    name = "张三",
                    voiceGender = "male",
                    voiceAgeBand = "adult",
                    voiceSearchKeywords = listOf("青年男声"),
                ),
                DiscoveredCharacterCandidate(
                    tempId = "t2",
                    name = "李四",
                    voiceGender = "male",
                    voiceAgeBand = "adult",
                    voiceSearchKeywords = listOf("中年男声"),
                ),
            ),
            referencedTempIds = setOf("t1", "t2"),
            now = 1_000L,
        )

        assertTrue(result.newProfiles.isEmpty())
        assertEquals("real-active", result.tempIdToProfile["t1"]?.id)
        assertNull(result.tempIdToProfile["t2"])
        assertEquals(
            listOf("青年男声"),
            result.voiceSearchKeywordsByCharacterId["real-active"],
        )
        assertNull(result.voiceSearchKeywordsByCharacterId["real-disabled"])
        val all = fixture.database.bookKnowledgeDao.getCharacterProfilesForMatching(bookUrl, 10)
        assertEquals(2, all.size)
        assertEquals(
            BookCharacterProfile.STATUS_DISABLED,
            all.first { it.id == "real-disabled" }.status,
        )
        assertTrue(all.none { it.id != "real-active" && it.name == "张三" })
    }

    @Test
    fun `prepare plan keeps new character performance when online autocast fails`() = runBlocking {
        val e2eParagraphs = listOf(CanonicalSpeechParagraph(0, "“你好。”他说。", 0))
        val engineId = "engine-e2e"
        fixture.database.cloudTtsEngineDao.upsert(
            CloudTtsEngineEntity(
                id = engineId,
                name = "Fish Audio",
                provider = CloudTtsProviderType.FishAudio.storageValue,
                baseUrl = "https://gateway.example.com/v1",
                apiKey = "secret-gateway-key",
                model = "fishaudio/s3-pro-free",
                enabled = true,
                createdAt = 1L,
                updatedAt = 1L,
            ),
        )
        val voiceGateway = ReadAloudVoiceRepository(
            fixture.database.readAloudVoiceDao, fixture.database,
        )
        val maleVoiceId = "voice-male-young"
        val femaleVoiceId = "voice-female-young"
        voiceGateway.upsertVoice(
            ReadAloudVoice(
                id = maleVoiceId,
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engineId,
                speakerId = "spk-male",
                displayName = "青年男声",
                traitsJson = GSON.toJson(
                    FishAudioVoiceFeatureParser.parse(
                        tags = listOf("男声", "青年", "磁性"),
                        title = "青年男声",
                    ),
                ),
            ),
        )
        voiceGateway.upsertVoice(
            ReadAloudVoice(
                id = femaleVoiceId,
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engineId,
                speakerId = "spk-female",
                displayName = "青年女声",
                traitsJson = GSON.toJson(
                    FishAudioVoiceFeatureParser.parse(
                        tags = listOf("女声", "青年", "温柔"),
                        title = "青年女声",
                    ),
                ),
            ),
        )
        val refineTextGateway = NewCharsFakeAiTextGateway { request ->
            val payload = JsonParser.parseString(request.messages.last().content).asJsonObject
            val segment = payload.getAsJsonArray("segments").first().asJsonObject
            val segmentId = segment.get("segmentId").asString
            """{
                "segments":[{"segmentId":"$segmentId","roleType":"character","characterId":"tmp_1","emotion":"neutral","confidence":0.9}],
                "newCharacters":[{"tempId":"tmp_1","name":"张三","aliases":[],"voiceGender":"male","voiceAgeBand":"young_adult","personality":"沉稳、磁性","voiceSearchKeywords":["沉稳男声"]}]
            }""".trimIndent()
        }
        val profileGateway = NewCharsFakeAiProfileGateway(preset())
        val refine = RefineSpeechWithAiUseCase(
            aiProfileGateway = profileGateway,
            aiTextGateway = refineTextGateway,
            bookKnowledgeGateway = knowledge,
            chapterSpeechGateway = speech,
        )
        val engine = CloudTtsEngine(
            id = engineId,
            name = "Fish Audio",
            provider = CloudTtsProviderType.FishAudio,
            baseUrl = "https://gateway.example.com/v1",
            apiKey = "secret-gateway-key",
            model = "fishaudio/s3-pro-free",
            enabled = true,
        )
        val autoCast = AutoCastOnlineVoicesUseCase(
            aiProfileGateway = profileGateway,
            aiTextGateway = NewCharsFakeAiTextGateway { throw IOException("ai offline") },
            bookKnowledgeGateway = knowledge,
            readAloudVoiceGateway = voiceGateway,
            cloudTtsEngineGateway = NewCharsFakeCloudTtsEngineGateway(listOf(engine)),
            readAloudSettingsGateway = NewCharsFakeReadAloudSettingsGateway(
                ReadAloudSettings(
                    ttsEngine = GSON.toJson(
                        ReadAloudEngineSelection(
                            engineType = ReadAloudVoice.ENGINE_CLOUD,
                            engineId = engineId,
                        ),
                    ),
                ),
            ),
            bookTtsEngineProvider = { null },
        ).also {
            it.searchVoices = { _, _ -> throw IOException("offline") }
            it.nowProvider = { 1_000L }
        }
        val prepare = PrepareChapterSpeechPlanUseCase(
            analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(speech),
            resolveLocalSpeakers = ResolveLocalSpeakersUseCase(knowledge, speech),
            refineSpeechWithAi = refine,
            buildSpeechPlan = BuildSpeechPlanUseCase(voiceGateway),
            autoCastOnlineVoices = autoCast,
        )

        val plan = prepare(
            bookUrl = bookUrl,
            chapterIndex = 0,
            paragraphs = e2eParagraphs,
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            analysisReasoningLevel = AiReasoningLevel.OFF,
            useMultiSpeaker = true,
            policy = policy,
        )

        val profile = knowledge.getCharacterProfiles(bookUrl, 10).single()
        assertEquals("张三", profile.name)
        val item = plan.first { it.segment.characterId == profile.id }
        assertEquals("沉稳、磁性", item.characterPerformance?.personality)
        assertEquals(BookCharacterProfile.VOICE_GENDER_MALE, item.characterPerformance?.voiceGender)
        assertEquals(BookCharacterProfile.VOICE_AGE_YOUNG_ADULT, item.characterPerformance?.voiceAgeBand)
        assertEquals("“你好。”", item.segment.text)
        assertEquals(maleVoiceId, item.voice?.id)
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

private class HidingBookKnowledgeDao(
    private val delegate: BookKnowledgeDao,
) : BookKnowledgeDao by delegate {
    override suspend fun getCharacterProfilesForMatching(
        bookUrl: String,
        limit: Int,
    ): List<BookCharacterProfile> = emptyList()
}

private class NewCharsFakeCloudTtsEngineGateway(
    private val engines: List<CloudTtsEngine>,
) : CloudTtsEngineGateway {
    override fun observeAll(): Flow<List<CloudTtsEngine>> = flowOf(engines)
    override suspend fun getAll(): List<CloudTtsEngine> = engines
    override suspend fun get(id: String): CloudTtsEngine? = engines.firstOrNull { it.id == id }
    override suspend fun upsert(engine: CloudTtsEngine) = Unit
    override suspend fun delete(engine: CloudTtsEngine) = Unit
}

private class NewCharsFakeReadAloudSettingsGateway(
    initial: ReadAloudSettings,
) : ReadAloudSettingsGateway {
    private val state = MutableStateFlow(initial)
    override val currentSettings: ReadAloudSettings get() = state.value
    override val settings: Flow<ReadAloudSettings> = state
    override suspend fun update(transform: (ReadAloudSettings) -> ReadAloudSettings) {
        state.value = transform(state.value)
    }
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
