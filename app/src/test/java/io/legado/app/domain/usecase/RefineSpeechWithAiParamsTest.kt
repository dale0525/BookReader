package io.legado.app.domain.usecase

import android.app.Application
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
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
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysisResult
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackQueue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.data.repository.ChapterSpeechRepository
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.domain.model.readaloud.SpeechVoiceSelection
import io.legado.app.domain.model.readaloud.mergeSmartSpeechUnits
import io.legado.app.help.readaloud.segment.AiSpeechAtomizer
import io.legado.app.service.canAdoptRefinedPlan
import io.legado.app.service.isLivePlaybackScope
import io.legado.app.service.isRefinedPlaybackCommitFresh
import io.legado.app.service.mergeRefinedPlaybackTail
import io.legado.app.support.InMemoryAppDatabaseFixture
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
class RefineSpeechWithAiParamsTest {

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
    fun `off disables thinking even when the model defaults to medium`() {
        val params = speechAnalysisParams(preset(AiReasoningLevel.MEDIUM), AiReasoningLevel.OFF)
        assertEquals(AiReasoningLevel.OFF, params.reasoningLevel)
        assertEquals(0f, params.temperature ?: -1f)
    }

    @Test
    fun `auto keeps the preset and model level`() {
        val params = speechAnalysisParams(preset(AiReasoningLevel.MEDIUM), AiReasoningLevel.AUTO)
        assertEquals(AiReasoningLevel.MEDIUM, params.reasoningLevel)
    }

    @Test
    fun `an explicit level overrides the model default`() {
        val params = speechAnalysisParams(preset(AiReasoningLevel.MEDIUM), AiReasoningLevel.HIGH)
        assertEquals(AiReasoningLevel.HIGH, params.reasoningLevel)
    }

    @Test
    fun `invalid single item only reverts that item, the rest apply`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val result = refine(
            gateway = gateway,
            response = """
                {"segments":[
                  {"segmentId":"s1","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                  {"segmentId":"s2","roleType":"character","characterId":"ghost","emotion":"sad","confidence":0.9},
                  {"segmentId":"s3","roleType":"banana","characterId":null,"emotion":"sad","confidence":0.9}
                ]}
            """.trimIndent(),
        )
        val byId = result.segments.associateBy { it.id }
        assertEquals(SpeechResolutionSource.Ai, byId.getValue("s1").source)
        assertEquals("c1", byId.getValue("s1").characterId)
        assertEquals(SpeechEmotion.Angry.storageValue, byId.getValue("s1").emotion)
        assertEquals(SpeechResolutionSource.Rule, byId.getValue("s2").source)
        assertNull(byId.getValue("s2").characterId)
        assertEquals(SpeechResolutionSource.Rule, byId.getValue("s3").source)
    }

    @Test
    fun `mixed mode all invalid explicitly fails instead of silent success`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val failure = runCatching {
            refine(
                gateway = gateway,
                response = """
                    {"segments":[
                      {"segmentId":"s1","roleType":"character","characterId":"ghost","emotion":"sad","confidence":0.9}
                    ]}
                """.trimIndent(),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertNull(gateway.savedSegments)
    }

    @Test
    fun `enableSpeechEmotion false does not pollute saved cache and reopening restores emotion`() =
        runBlocking {
            val gateway = FakeChapterSpeechGateway()
            val response = """
                {"segments":[
                  {"segmentId":"s1","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9}
                ]}
            """.trimIndent()
            val projected = refine(
                gateway = gateway, response = response, enableSpeechEmotion = false,
            )
            assertEquals(
                SpeechEmotion.Neutral.storageValue,
                projected.segments.single { it.id == "s1" }.emotion,
            )
            // 落库缓存保留原始 AI 情绪（angry），不是 neutral
            val saved = gateway.savedSegments!!.single { it.id == "s1" }
            assertEquals(SpeechEmotion.Angry.storageValue, saved.emotion)

            // 重开 true：基于已落库缓存返回时情绪立即恢复
            val reopened = RefineSpeechWithAiUseCase(
                aiProfileGateway = FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                aiTextGateway = FakeAiTextGateway { error("must not call AI for rule mode") },
                bookKnowledgeGateway = FakeBookKnowledgeGateway(profiles()),
                chapterSpeechGateway = gateway,
            )(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = analysis(), segments = listOf(saved), fromCache = true,
                ),
                paragraphs = emptyList(),
                mode = SpeechAnalysisMode.Rule,
                enableSpeechEmotion = true,
            )
            assertEquals(SpeechEmotion.Angry.storageValue, reopened.segments.single().emotion)
        }

    @Test
    fun `new lock and realtime queued segments during request are protected`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val original = listOf(
            segment("s1", SpeechRoleType.Character),
            segment("s2", SpeechRoleType.Character),
            segment("s3", SpeechRoleType.Character),
        )
        // 请求进行期间用户新加的锁（DB 最新态 s1 已 locked + 旧角色）
        gateway.latest = original.map { seg ->
            if (seg.id == "s1") {
                seg.copy(
                    userLocked = true,
                    source = SpeechResolutionSource.Ai,
                    characterId = "existing",
                    characterName = "旧角色",
                    emotion = SpeechEmotion.Sad.storageValue,
                )
            } else seg
        }
        val result = refine(
            gateway = gateway,
            segmentList = original,
            queuedSegmentIdsProvider = { setOf("s2") },
            response = """
                {"segments":[
                  {"segmentId":"s1","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                  {"segmentId":"s2","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                  {"segmentId":"s3","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9}
                ]}
            """.trimIndent(),
        )
        val byId = result.segments.associateBy { it.id }
        // 新加锁：保留最新 DB 锁片段，不被 AI 覆盖
        assertEquals("existing", byId.getValue("s1").characterId)
        assertEquals(SpeechEmotion.Sad.storageValue, byId.getValue("s1").emotion)
        assertTrue(byId.getValue("s1").userLocked)
        // 实时入队：保留请求开始时原样
        assertEquals(SpeechResolutionSource.Rule, byId.getValue("s2").source)
        assertNull(byId.getValue("s2").characterId)
        // 其余正常应用 AI
        assertEquals("c1", byId.getValue("s3").characterId)
        // 落库同样保留锁与队列保护
        assertEquals("existing", gateway.savedSegments!!.single { it.id == "s1" }.characterId)
        assertNull(gateway.savedSegments!!.single { it.id == "s2" }.characterId)
    }

    @Test
    fun `atomic mode invalid group falls back to rule only for that group`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。第二句。", chapterPosition = 0)
        val atoms = AiSpeechAtomizer.atomize(paragraph)
        assertEquals(2, atoms.size)
        val ruleSegments = listOf(
            segment("r1", SpeechRoleType.Narrator, start = atoms[0].start, end = atoms[0].end),
            segment("r2", SpeechRoleType.Narrator, start = atoms[1].start, end = atoms[1].end),
        )
        val analysisResult = ChapterSpeechAnalysisResult(
            analysis = analysis(), segments = ruleSegments, fromCache = false,
        )
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                """
                {"segments":[
                  {"atomIds":["${atoms[0].id}"],"roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                  {"atomIds":["${atoms[1].id}"],"roleType":"character","characterId":"ghost","emotion":"sad","confidence":0.9}
                ]}
                """.trimIndent()
            },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )
        val result = useCase(
            analysisResult = analysisResult,
            paragraphs = listOf(paragraph),
            mode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicy.SentenceLevel,
        )
        assertEquals(2, result.segments.size)
        val first = result.segments.first { it.start == atoms[0].start }
        val second = result.segments.first { it.start == atoms[1].start }
        assertEquals(SpeechResolutionSource.Ai, first.source)
        assertEquals("c1", first.characterId)
        assertEquals(SpeechResolutionSource.Rule, second.source)
    }

    @Test
    fun `atomic mode all groups invalid explicitly fails`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。第二句。", chapterPosition = 0)
        val atoms = AiSpeechAtomizer.atomize(paragraph)
        val analysisResult = ChapterSpeechAnalysisResult(
            analysis = analysis(),
            segments = listOf(
                segment("r1", SpeechRoleType.Narrator, start = atoms[0].start, end = atoms[0].end),
                segment("r2", SpeechRoleType.Narrator, start = atoms[1].start, end = atoms[1].end),
            ),
            fromCache = false,
        )
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                """{"segments":[{"atomIds":["${atoms[0].id}"],"roleType":"character","characterId":"ghost","emotion":"sad","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(profiles()),
            FakeChapterSpeechGateway(),
        )
        val failure = runCatching {
            useCase(
                analysisResult = analysisResult,
                paragraphs = listOf(paragraph),
                mode = SpeechAnalysisMode.AiUnderstanding,
            )
        }.exceptionOrNull()
        assertTrue(failure != null)
    }

    @Test
    fun `timeout degrades to Timeout and still returns rule plan`() = runBlocking {
        val speechGateway = FakeChapterSpeechGateway()
        val timeout = runCatching {
            withTimeout(1) { delay(500) }
        }.exceptionOrNull() as TimeoutCancellationException
        val prepare = prepareUseCase(
            speechGateway = speechGateway,
            textGateway = FakeAiTextGateway { throw timeout },
        )
        val degrades = mutableListOf<io.legado.app.domain.model.readaloud.ReadAloudDegradeState>()
        val plan = prepare(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好！”", 0)),
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            onDegrade = { degrades += it },
        )
        assertTrue(plan.isNotEmpty())
        assertEquals(SpeechAiDegradeReason.Timeout, degrades.single().aiReason)
        assertTrue(degrades.single().aiDetail.isNotBlank())
    }

    @Test
    fun `ai failure detail is sanitized and not configured is classified`() = runBlocking {
        val prepare = prepareUseCase(
            speechGateway = FakeChapterSpeechGateway(),
            textGateway = FakeAiTextGateway { error("secret-api-key sk-live-12345") },
        )
        val degrades = mutableListOf<io.legado.app.domain.model.readaloud.ReadAloudDegradeState>()
        val plan = prepare(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好！”", 0)),
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            onDegrade = { degrades += it },
        )
        assertTrue(plan.isNotEmpty())
        val degrade = degrades.single()
        assertEquals(SpeechAiDegradeReason.Failed, degrade.aiReason)
        assertFalse(degrade.aiDetail.contains("sk-live-12345"))
        assertFalse(degrade.aiDetail.contains("secret"))

        val notConfigured = prepareUseCase(
            speechGateway = FakeChapterSpeechGateway(),
            textGateway = FakeAiTextGateway { error("unused") },
            profileGateway = FakeAiProfileGateway(null),
        )
        val notices = mutableListOf<io.legado.app.domain.model.readaloud.ReadAloudDegradeState>()
        val rulePlan = notConfigured(
            bookUrl = "book",
            chapterIndex = 0,
            paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好！”", 0)),
            analysisMode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            onDegrade = { notices += it },
        )
        assertTrue(rulePlan.isNotEmpty())
        assertEquals(SpeechAiDegradeReason.NotConfigured, notices.single().aiReason)
    }

    @Test
    fun `cross version rule locks are preserved by text range without overlap or reread`() =
        runBlocking {
            val paragraphs = listOf(CanonicalSpeechParagraph(0, "你好。他说。", 0))
            val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
            val ruleVersion = ruleResolverVersion(ContentSplitPolicy.SentenceLevel)
            val ruleAnalysisId = SpeechIdentity.analysisId("book", 0, contentHash, ruleVersion)
            val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
            repo.saveAnalysis(
                ChapterSpeechAnalysis(
                    id = ruleAnalysisId, bookUrl = "book", chapterIndex = 0,
                    contentHash = contentHash, resolverVersion = ruleVersion,
                    characterRevision = "", status = SpeechAnalysisStatus.Partial,
                ),
                listOf(
                    segment(
                        id = SpeechIdentity.segmentId(ruleAnalysisId, 0, 0, 3),
                        roleType = SpeechRoleType.Character,
                        start = 0, end = 3, analysisId = ruleAnalysisId,
                        characterId = "c1", characterName = "张三", userLocked = true,
                        updatedAt = 100L, text = "你好。",
                    ),
                    segment(
                        id = SpeechIdentity.segmentId(ruleAnalysisId, 0, 3, 6),
                        roleType = SpeechRoleType.Narrator,
                        start = 3, end = 6, analysisId = ruleAnalysisId,
                        updatedAt = 100L, text = "他说。",
                    ),
                ),
            )
            val aiVersion = "ai-version"
            val aiId = SpeechIdentity.analysisId("book", 0, contentHash, aiVersion)
            val aiAnalysis = ChapterSpeechAnalysis(
                id = aiId, bookUrl = "book", chapterIndex = 0,
                contentHash = contentHash, resolverVersion = aiVersion,
                characterRevision = "", status = SpeechAnalysisStatus.Partial,
            )
            val incoming = listOf(
                segment(
                    id = "ai1", roleType = SpeechRoleType.Character,
                    start = 0, end = 2, analysisId = aiId, text = "你好",
                ),
                segment(
                    id = "ai2", roleType = SpeechRoleType.Character,
                    start = 2, end = 6, analysisId = aiId, text = "。他说。",
                ),
            )
            val useCase = RefineSpeechWithAiUseCase(
                FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                FakeAiTextGateway {
                    """{"segments":[
                      {"segmentId":"ai1","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                      {"segmentId":"ai2","roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9}
                    ]}"""
                },
                FakeBookKnowledgeGateway(profiles()),
                repo,
            )
            val result = useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = aiAnalysis, segments = incoming, fromCache = false,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
            )
            // Rule 版本的 locked 段（不同 resolverVersion/segmentId）按正文范围保留，且不重叠不重读
            val locked = result.segments.first { it.start == 0 && it.end == 3 }
            assertTrue(locked.userLocked)
            assertEquals("张三", locked.characterName)
            assertEquals("你好。", locked.text)
            assertEquals("他说。", result.segments.last().text)
            assertEquals(
                paragraphs.single().text,
                result.segments.joinToString("") { it.text },
            )
            result.segments.zipWithNext().forEach { (a, b) ->
                assertTrue(a.end <= b.start)
            }
            // 返回的是事务内合并后的最终结果，并已落库为当前 AI analysis
            val saved = repo.getSegments(aiId)
            assertEquals(result.segments.map { it.text }, saved.map { it.text })
            assertTrue(saved.all { it.analysisId == aiId })
        }

    @Test
    fun `full AI cache hit still merges later rule lock and projects emotion at boundary`() =
        runBlocking {
            val paragraphs = listOf(CanonicalSpeechParagraph(0, "你好。他说。", 0))
            val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
            val ruleVersion = ruleResolverVersion(ContentSplitPolicy.SentenceLevel)
            val ruleAnalysisId = SpeechIdentity.analysisId("book", 0, contentHash, ruleVersion)
            val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
            repo.saveAnalysis(
                ChapterSpeechAnalysis(
                    id = ruleAnalysisId, bookUrl = "book", chapterIndex = 0,
                    contentHash = contentHash, resolverVersion = ruleVersion,
                    characterRevision = "", status = SpeechAnalysisStatus.Partial,
                ),
                listOf(
                    segment(
                        id = SpeechIdentity.segmentId(ruleAnalysisId, 0, 0, 3),
                        roleType = SpeechRoleType.Character,
                        start = 0, end = 3, analysisId = ruleAnalysisId,
                        characterId = "c1", characterName = "张三", userLocked = true,
                        updatedAt = 200L, text = "你好。",
                        source = SpeechResolutionSource.Rule,
                    ).copy(emotion = SpeechEmotion.Sad.storageValue),
                    segment(
                        id = SpeechIdentity.segmentId(ruleAnalysisId, 0, 3, 6),
                        roleType = SpeechRoleType.Narrator,
                        start = 3, end = 6, analysisId = ruleAnalysisId,
                        updatedAt = 100L, text = "他说。",
                    ),
                ),
            )
            val useCase = RefineSpeechWithAiUseCase(
                FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                FakeAiTextGateway { error("full AI cache hit must not call AI") },
                FakeBookKnowledgeGateway(profiles()),
                repo,
            )
            val aiVersion = useCase.resolverVersion(
                "book", SpeechAnalysisMode.AiUnderstanding, ContentSplitPolicy.SentenceLevel,
            )
            val aiId = SpeechIdentity.analysisId("book", 0, contentHash, aiVersion)
            val aiAnalysis = ChapterSpeechAnalysis(
                id = aiId, bookUrl = "book", chapterIndex = 0,
                contentHash = contentHash, resolverVersion = aiVersion,
                characterRevision = "", status = SpeechAnalysisStatus.Success,
                analysisKind = SpeechAnalysisMode.AiUnderstanding.storageValue,
                aiCompletedAt = 100L,
            )
            val cachedSegments = listOf(
                segment(
                    id = SpeechIdentity.segmentId(aiId, 0, 0, 2),
                    roleType = SpeechRoleType.Character,
                    start = 0, end = 2, analysisId = aiId,
                    characterId = "c1", characterName = "张三",
                    source = SpeechResolutionSource.Ai, text = "你好",
                ).copy(emotion = SpeechEmotion.Angry.storageValue),
                segment(
                    id = SpeechIdentity.segmentId(aiId, 0, 2, 6),
                    roleType = SpeechRoleType.Character,
                    start = 2, end = 6, analysisId = aiId,
                    characterId = "c1", characterName = "张三",
                    source = SpeechResolutionSource.Ai, text = "。他说。",
                ).copy(emotion = SpeechEmotion.Angry.storageValue),
            )
            val result = useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = aiAnalysis, segments = cachedSegments, fromCache = true,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.AiUnderstanding,
                policy = ContentSplitPolicy.SentenceLevel,
                enableSpeechEmotion = false,
            )
            // 全缓存命中仍合并后来新增的 Rule 权威锁，且返回边界投影为 neutral
            val locked = result.segments.first { it.text == "你好。" }
            assertTrue(locked.userLocked)
            assertEquals("张三", locked.characterName)
            assertEquals(SpeechEmotion.Neutral.storageValue, locked.emotion)
            assertEquals(
                paragraphs.single().text,
                result.segments.joinToString("") { it.text },
            )
            assertEquals("他说。", result.segments.last().text)
            result.segments.zipWithNext().forEach { (a, b) ->
                assertTrue(a.end <= b.start)
            }
            // 落库缓存保留原始 Rule 锁情绪，不被 enableSpeechEmotion=false 污染
            val savedLocked = repo.getSegments(aiId).first { it.text == "你好。" }
            assertEquals(SpeechEmotion.Sad.storageValue, savedLocked.emotion)
            assertTrue(savedLocked.userLocked)
        }

    @Test
    fun `single atom spanning rule narrator and dialogue splits by intersection on fallback`() =
        runBlocking {
            val paragraph = CanonicalSpeechParagraph(0, "张三说：好。", 0)
            val atoms = AiSpeechAtomizer.atomize(paragraph)
            assertEquals(1, atoms.size)
            val ruleSegments = listOf(
                segment(
                    "r1", SpeechRoleType.Narrator, start = 0, end = 4,
                    text = "张三说：",
                ),
                segment(
                    "r2", SpeechRoleType.Character, start = 4, end = 6,
                    characterId = "c1", characterName = "张三", text = "好。",
                ),
            )
            val analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(), segments = ruleSegments, fromCache = false,
            )
            val useCase = RefineSpeechWithAiUseCase(
                FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                FakeAiTextGateway {
                    """{"segments":[
                      {"atomIds":["${atoms.single().id}"],"roleType":"character","characterId":"ghost","emotion":"angry","confidence":0.9}
                    ]}"""
                },
                FakeBookKnowledgeGateway(profiles()),
                FakeChapterSpeechGateway(),
            )
            val result = useCase(
                analysisResult = analysisResult,
                paragraphs = listOf(paragraph),
                mode = SpeechAnalysisMode.AiUnderstanding,
                policy = ContentSplitPolicy.SentenceLevel,
            )
            assertEquals(2, result.segments.size)
            val first = result.segments[0]
            val second = result.segments[1]
            assertEquals("张三说：", first.text)
            assertEquals(SpeechRoleType.Narrator, first.roleType)
            assertNull(first.characterId)
            assertEquals("好。", second.text)
            assertEquals(SpeechRoleType.Character, second.roleType)
            assertEquals("c1", second.characterId)
            assertEquals(paragraph.text, result.segments.joinToString("") { it.text })
            assertEquals(0, first.start)
            assertEquals(first.end, second.start)
            assertEquals(paragraph.text.length, second.end)
        }

    @Test
    fun `atomic jump group is rejected and continuous gaps fall back to own rule boundaries`() =
        runBlocking {
            val paragraph = CanonicalSpeechParagraph(0, "甲。乙。丙。丁。", 0)
            val atoms = AiSpeechAtomizer.atomize(paragraph)
            assertEquals(4, atoms.size)
            val ruleSegments = listOf(
                segment("r1", SpeechRoleType.Character, 0, 2, characterId = "c1", characterName = "甲"),
                segment("r2", SpeechRoleType.Thought, 2, 4, characterId = "c2", characterName = "乙"),
                segment("r3", SpeechRoleType.Character, 4, 6, characterId = "c2", characterName = "丙"),
                segment("r4", SpeechRoleType.Narrator, 6, 8),
            )
            val analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(), segments = ruleSegments, fromCache = false,
            )
            val useCase = RefineSpeechWithAiUseCase(
                FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                FakeAiTextGateway {
                    """{"segments":[
                      {"atomIds":["${atoms[0].id}"],"roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                      {"atomIds":["${atoms[1].id}","${atoms[3].id}"],"roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                      {"atomIds":["${atoms[3].id}"],"roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}
                    ]}"""
                },
                FakeBookKnowledgeGateway(profiles()),
                FakeChapterSpeechGateway(),
            )
            val result = useCase(
                analysisResult = analysisResult,
                paragraphs = listOf(paragraph),
                mode = SpeechAnalysisMode.AiUnderstanding,
                policy = ContentSplitPolicy.SentenceLevel,
            )
            assertEquals(4, result.segments.size)
            val texts = result.segments.map { it.text }
            assertEquals(listOf("甲。", "乙。", "丙。", "丁。"), texts)
            // 跳号组 [B,D] 被拒绝：B 仍按原规则 r2 (Thought/c2)，C 按 r3 (Character/c2)
            val second = result.segments[1]
            assertEquals(SpeechRoleType.Thought, second.roleType)
            assertEquals("c2", second.characterId)
            val third = result.segments[2]
            assertEquals(SpeechRoleType.Character, third.roleType)
            assertEquals("c2", third.characterId)
            assertEquals(SpeechResolutionSource.Rule, second.source)
            assertEquals(SpeechResolutionSource.Rule, third.source)
            assertEquals(SpeechResolutionSource.Ai, result.segments[0].source)
        }

    @Test
    fun `degraded return does not replace rule queue and non live playback is isolated`() =
        runBlocking {
            // 降级返回的规则计划绝不允许进入尾部替换通道
            assertFalse(canAdoptRefinedPlan(isLivePlayback = true, degraded = true, liveStill = true))
            // 预下载默认 isLivePlayback=false：即使同书同章也不算实时播放
            assertFalse(isLivePlaybackScope(false, "book", 0, "book", 0))
            assertTrue(isLivePlaybackScope(true, "book", 0, "book", 0))
            assertFalse(isLivePlaybackScope(true, "book", 0, "book", 1))
            assertFalse(canAdoptRefinedPlan(isLivePlayback = false, degraded = false, liveStill = true))

            // 合并只替换未排队尾部：标题与已入队/当前前缀原样保留，不重读
            val voiceOld = ReadAloudVoice(
                id = "old", engineType = ReadAloudVoice.ENGINE_HTTP, engineId = "e",
                speakerId = "s", displayName = "旧",
            )
            val voiceNew = voiceOld.copy(id = "new", speakerId = "s2", displayName = "新")
            val oldPlan = (0..2).map { index ->
                val seg = segment(
                    "old$index", SpeechRoleType.Character,
                    start = index * 2, end = index * 2 + 2,
                    text = "段$index",
                ).copy(chapterPosition = index * 2)
                SpeechPlanItem(seg, voiceOld, emptyList())
            }
            val queue = ReadAloudPlaybackQueue.from(oldPlan, SpeechVoiceSelection(voiceOld))
                .withChapterTitle("书名")
            assertTrue(queue.cues.first().isChapterTitle)
            val refinedPlan = oldPlan.map { item ->
                item.copy(voice = voiceNew)
            }
            val merged = mergeRefinedPlaybackTail(
                existingPlan = oldPlan,
                existingQueue = queue,
                refinedPlan = refinedPlan,
                currentCueIndex = 1, // title 占第 0 项，当前在播第 1 个正文段
                lookaheadCues = 1,
            )
            assertNotNull(merged)
            assertEquals(3, merged!!.size)
            // 前两个已入队/在播段保持旧计划对象（不被改声/重读）
            assertEquals(voiceOld, merged[0].voice)
            assertEquals(voiceOld, merged[1].voice)
            assertEquals(voiceNew, merged[2].voice)
            val rebuilt = ReadAloudPlaybackQueue.from(merged, SpeechVoiceSelection(voiceNew))
                .withChapterTitle(queue.cues.first().text)
            assertTrue(rebuilt.cues.first().isChapterTitle)
            assertEquals("书名", rebuilt.cues.first().text)
            // 降级返回（Prepare 失败回落到规则计划）时上转会携带 degraded=true，不能替换队列
            val prepare = prepareUseCase(
                speechGateway = FakeChapterSpeechGateway(),
                textGateway = FakeAiTextGateway { error("network down") },
            )
            val degrades = mutableListOf<io.legado.app.domain.model.readaloud.ReadAloudDegradeState>()
            val rulePlan = prepare(
                bookUrl = "book", chapterIndex = 0,
                paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好！”", 0)),
                analysisMode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                onDegrade = { degrades += it },
            )
            assertTrue(rulePlan.isNotEmpty())
            assertTrue(degrades.last().hasAiDegrade)
            assertFalse(canAdoptRefinedPlan(true, degrades.last().hasAiDegrade, true))
        }

    @Test
    fun `refined tail crossing protected boundary is cropped losslessly and commit revalidates`() =
        runBlocking {
            val source = "ABCDEFGHIJKLMNOPQRST"
            val voiceOld = ReadAloudVoice(
                id = "old", engineType = ReadAloudVoice.ENGINE_HTTP, engineId = "e",
                speakerId = "s", displayName = "旧",
            )
            val voiceNew = voiceOld.copy(id = "new", speakerId = "s2", displayName = "新")
            val oldPlan = (0 until 5).map { index ->
                val seg = segment(
                    "old$index", SpeechRoleType.Character,
                    start = index * 2, end = index * 2 + 2,
                    chapterPosition = 0,
                    text = source.substring(index * 2, index * 2 + 2),
                )
                SpeechPlanItem(seg, voiceOld, emptyList())
            }
            val queue = ReadAloudPlaybackQueue.from(oldPlan, SpeechVoiceSelection(voiceOld))
            val refinedPlan = listOf(
                SpeechPlanItem(
                    segment(
                        "new0", SpeechRoleType.Character,
                        start = 8, end = 14, chapterPosition = 0,
                        text = source.substring(8, 14),
                    ),
                    voiceNew, emptyList(),
                ),
                SpeechPlanItem(
                    segment(
                        "new1", SpeechRoleType.Character,
                        start = 14, end = 20, chapterPosition = 0,
                        text = source.substring(14, 20),
                    ),
                    voiceNew, emptyList(),
                ),
            )
            val merged = mergeRefinedPlaybackTail(
                existingPlan = oldPlan,
                existingQueue = queue,
                refinedPlan = refinedPlan,
                currentCueIndex = 4,
                lookaheadCues = 0,
            )
            assertNotNull(merged)
            // 受保护前缀停在 10，新段 [8,14) 无损裁成 [10,14)，不丢字不重读
            assertEquals(7, merged!!.size)
            assertEquals(voiceOld, merged[4].voice)
            val cropped = merged[5].segment
            assertEquals(10, cropped.chapterPosition)
            assertEquals(10, cropped.start)
            assertEquals(14, cropped.end)
            assertEquals("KLMN", cropped.text)
            assertEquals("OPQRST", merged[6].segment.text)
            assertEquals(source, merged.joinToString("") { it.segment.text })
            assertEquals("KLMNOPQRST", merged.drop(5).joinToString("") { it.segment.text })
            assertEquals(source.length, merged.last().segment.end)

            // suspend 重建完成后的提交前复核：代际/会话/书章/游标/已入队边界变化均放弃
            assertTrue(
                isRefinedPlaybackCommitFresh(
                    expectedPlanGeneration = 2,
                    currentPlanGeneration = 2,
                    expectedSessionGeneration = 1,
                    currentSessionGeneration = 1,
                    stopRequested = false,
                    liveChapter = true,
                    samePlan = true,
                    sameQueue = true,
                    sameCursor = true,
                    sameQueuedBoundary = true,
                ),
            )
            assertFalse(
                isRefinedPlaybackCommitFresh(
                    expectedPlanGeneration = 2, currentPlanGeneration = 3,
                    expectedSessionGeneration = 1, currentSessionGeneration = 1,
                    stopRequested = false, liveChapter = true,
                    samePlan = true, sameQueue = true,
                    sameCursor = true, sameQueuedBoundary = true,
                ),
            )
            assertFalse(
                isRefinedPlaybackCommitFresh(
                    expectedPlanGeneration = 2, currentPlanGeneration = 2,
                    expectedSessionGeneration = 1, currentSessionGeneration = 2,
                    stopRequested = false, liveChapter = true,
                    samePlan = true, sameQueue = true,
                    sameCursor = true, sameQueuedBoundary = true,
                ),
            )
            assertFalse(
                isRefinedPlaybackCommitFresh(
                    expectedPlanGeneration = 2, currentPlanGeneration = 2,
                    expectedSessionGeneration = 1, currentSessionGeneration = 1,
                    stopRequested = false, liveChapter = true,
                    samePlan = true, sameQueue = true,
                    sameCursor = false, sameQueuedBoundary = true,
                ),
            )
            assertFalse(
                isRefinedPlaybackCommitFresh(
                    expectedPlanGeneration = 2, currentPlanGeneration = 2,
                    expectedSessionGeneration = 1, currentSessionGeneration = 1,
                    stopRequested = false, liveChapter = true,
                    samePlan = true, sameQueue = true,
                    sameCursor = true, sameQueuedBoundary = false,
                ),
            )
        }

    @Test
    fun `merged refined tail cropped across boundary preserves surviving source ids and paragraph`() =
        runBlocking {
            val chapterText = "第一段。\n第二段。"
            val voiceOld = ReadAloudVoice(
                id = "old", engineType = ReadAloudVoice.ENGINE_HTTP, engineId = "e",
                speakerId = "s", displayName = "旧",
            )
            val voiceNew = voiceOld.copy(id = "new", speakerId = "s2", displayName = "新")
            val oldPlan = listOf(
                SpeechPlanItem(
                    segment(
                        "old0", SpeechRoleType.Narrator,
                        start = 0, end = 4, chapterPosition = 0, text = "第一段。",
                    ),
                    voiceOld, emptyList(),
                ),
                SpeechPlanItem(
                    segment(
                        "old1", SpeechRoleType.Narrator,
                        start = 0, end = 2, paragraphIndex = 1,
                        chapterPosition = 5, text = "第二",
                    ),
                    voiceOld, emptyList(),
                ),
            )
            val oldQueue = ReadAloudPlaybackQueue.from(oldPlan, SpeechVoiceSelection(voiceOld))
            val sourceA = SpeechPlanItem(
                segment(
                    "a", SpeechRoleType.Narrator,
                    start = 0, end = 4, chapterPosition = 0, text = "第一段。",
                ),
                voiceNew, emptyList(),
            )
            val sourceB = SpeechPlanItem(
                segment(
                    "b", SpeechRoleType.Narrator,
                    start = 0, end = 4, paragraphIndex = 1,
                    chapterPosition = 5, text = "第二段。",
                ),
                voiceNew, emptyList(),
            )
            val mergedRefined = mergeSmartSpeechUnits(
                listOf(sourceA, sourceB), chapterText = chapterText,
            )
            assertEquals(1, mergedRefined.size)
            assertEquals(listOf("a", "b"), mergedRefined.single().sourceSegmentIds)

            val merged = mergeRefinedPlaybackTail(
                existingPlan = oldPlan,
                existingQueue = oldQueue,
                refinedPlan = mergedRefined,
                currentCueIndex = 1,
                lookaheadCues = 0,
            )

            assertNotNull(merged)
            assertEquals(3, merged!!.size)
            val cropped = merged[2]
            assertEquals(7, cropped.segment.chapterPosition)
            assertEquals(9, cropped.segment.chapterPosition + cropped.segment.text.length)
            assertEquals("段。", cropped.segment.text)
            assertEquals(1, cropped.segment.paragraphIndex)
            assertEquals(2, cropped.segment.start)
            assertEquals(4, cropped.segment.end)
            assertEquals(listOf("b"), cropped.sourceSegmentIds)
            assertEquals(listOf("b"), cropped.sourceSegments.map { it.id })
        }

    @Test
    fun `merged refined tail boundary in paragraph gap drops gap and attributes next paragraph`() =
        runBlocking {
            val chapterText = "第一段。\n第二段。"
            val voiceOld = ReadAloudVoice(
                id = "old", engineType = ReadAloudVoice.ENGINE_HTTP, engineId = "e",
                speakerId = "s", displayName = "旧",
            )
            val voiceNew = voiceOld.copy(id = "new", speakerId = "s2", displayName = "新")
            val oldPlan = listOf(
                SpeechPlanItem(
                    segment(
                        "old0", SpeechRoleType.Narrator,
                        start = 0, end = 4, chapterPosition = 0, text = "第一段。",
                    ),
                    voiceOld, emptyList(),
                ),
            )
            val oldQueue = ReadAloudPlaybackQueue.from(oldPlan, SpeechVoiceSelection(voiceOld))
            val sourceA = SpeechPlanItem(
                segment(
                    "a", SpeechRoleType.Narrator,
                    start = 0, end = 4, chapterPosition = 0, text = "第一段。",
                ),
                voiceNew, emptyList(),
            )
            val sourceB = SpeechPlanItem(
                segment(
                    "b", SpeechRoleType.Narrator,
                    start = 0, end = 4, paragraphIndex = 1,
                    chapterPosition = 5, text = "第二段。",
                ),
                voiceNew, emptyList(),
            )
            val mergedRefined = mergeSmartSpeechUnits(
                listOf(sourceA, sourceB), chapterText = chapterText,
            )

            val merged = mergeRefinedPlaybackTail(
                existingPlan = oldPlan,
                existingQueue = oldQueue,
                refinedPlan = mergedRefined,
                currentCueIndex = 0,
                lookaheadCues = 0,
            )

            assertNotNull(merged)
            assertEquals(2, merged!!.size)
            val tail = merged[1]
            assertEquals(5, tail.segment.chapterPosition)
            assertEquals("第二段。", tail.segment.text)
            assertEquals(1, tail.segment.paragraphIndex)
            assertEquals(0, tail.segment.start)
            assertEquals(4, tail.segment.end)
            assertEquals(listOf("b"), tail.sourceSegmentIds)
        }

    @Test
    fun `resolver version includes explicit effective reasoning and matches ai request`() =
        runBlocking {
            var captured: AiGenerateRequest? = null
            val gateway = FakeChapterSpeechGateway()
            val useCase = RefineSpeechWithAiUseCase(
                aiProfileGateway = FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
                aiTextGateway = FakeAiTextGateway { request ->
                    captured = request
                    """{"segments":[{"segmentId":"s1","roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
                },
                bookKnowledgeGateway = FakeBookKnowledgeGateway(profiles()),
                chapterSpeechGateway = gateway,
            )
            val policy = ContentSplitPolicy.SentenceLevel
            val offVersion = useCase.resolverVersion(
                "book", SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.OFF,
            )
            val highVersion = useCase.resolverVersion(
                "book", SpeechAnalysisMode.RuleWithAi, policy, AiReasoningLevel.HIGH,
            )
            assertTrue(offVersion != highVersion)
            assertTrue(offVersion.contains(":off:"))
            assertTrue(highVersion.contains(":high:"))

            useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = analysis(),
                    segments = listOf(segment("s1", SpeechRoleType.Character)),
                    fromCache = false,
                ),
                paragraphs = emptyList(),
                mode = SpeechAnalysisMode.RuleWithAi,
                reasoningLevel = AiReasoningLevel.HIGH,
                policy = policy,
            )
            assertEquals(AiReasoningLevel.HIGH, captured!!.params.reasoningLevel)
        }

    @Test
    fun `single snapshot keeps cache lookup request and persisted version consistent when config changes mid prepare`() =
        runBlocking {
            val initialProfiles = listOf(
                BookCharacterProfile(
                    id = "c1",
                    bookUrl = "book",
                    name = "旧名",
                    status = BookCharacterProfile.STATUS_ACTIVE,
                    updatedAt = 100L,
                ),
            )
            val changedProfiles = listOf(
                BookCharacterProfile(
                    id = "c1",
                    bookUrl = "book",
                    name = "新名",
                    status = BookCharacterProfile.STATUS_ACTIVE,
                    updatedAt = 200L,
                ),
            )
            val profileGateway = FakeAiProfileGateway(preset(AiReasoningLevel.OFF))
            val knowledge = FakeBookKnowledgeGateway(initialProfiles)
            var mutated = false
            var profileCalls = 0
            knowledge.onGetProfiles = {
                profileCalls += 1
                if (!mutated) {
                    mutated = true
                    knowledge.profiles = changedProfiles
                    profileGateway.preset = preset(AiReasoningLevel.HIGH).let {
                        it.copy(model = it.model.copy(id = "model-2"))
                    }
                }
            }
            var captured: AiGenerateRequest? = null
            val speechGateway = FakeChapterSpeechGateway()
            val textGateway = FakeAiTextGateway { request ->
                captured = request
                val payload = GSON.fromJson(
                    request.messages.last().content,
                    JsonObject::class.java,
                )
                val segmentId = payload.getAsJsonArray("segments")
                    .first().asJsonObject.get("segmentId").asString
                """{"segments":[{"segmentId":"$segmentId","roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
            }
            val useCase = PrepareChapterSpeechPlanUseCase(
                analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(speechGateway),
                resolveLocalSpeakers = ResolveLocalSpeakersUseCase(knowledge, speechGateway),
                refineSpeechWithAi = RefineSpeechWithAiUseCase(
                    profileGateway, textGateway, knowledge, speechGateway,
                ),
                buildSpeechPlan = BuildSpeechPlanUseCase(EmptyVoiceGateway()),
            )
            val paragraphs = listOf(CanonicalSpeechParagraph(0, "“你好。”", 0))

            useCase(
                bookUrl = "book",
                chapterIndex = 0,
                paragraphs = paragraphs,
                analysisMode = SpeechAnalysisMode.RuleWithAi,
                analysisReasoningLevel = AiReasoningLevel.AUTO,
                useMultiSpeaker = true,
                policy = ContentSplitPolicy.SentenceLevel,
                enableSpeechEmotion = true,
            )

            val request = captured!!
            assertEquals("model-1", request.model.id)
            assertEquals(AiReasoningLevel.OFF, request.params.reasoningLevel)
            val userPayload = request.messages.last().content
            assertTrue(userPayload.contains("旧名"))
            assertFalse(userPayload.contains("新名"))
            val saved = speechGateway.savedAnalysis!!
            val lookupVersion = speechGateway.requestedResolverVersions.first()
            assertEquals(lookupVersion, saved.resolverVersion)
            assertTrue(lookupVersion.contains(":off:"))
            assertTrue(lookupVersion.contains("model-1"))
            assertFalse(lookupVersion.contains("model-2"))
            assertFalse(lookupVersion.contains(MD5Utils.md5Encode("c1:100")))
            assertFalse(lookupVersion.contains(MD5Utils.md5Encode("c1:200")))
            assertEquals(1, profileCalls)
        }

    @Test
    fun `queued prefix does not degrade whole chapter AiUnderstanding refinement`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。第二句。", chapterPosition = 0)
        val atoms = AiSpeechAtomizer.atomize(paragraph)
        val ruleSegments = listOf(
            segment("r1", SpeechRoleType.Narrator, start = atoms[0].start, end = atoms[0].end),
            segment("r2", SpeechRoleType.Narrator, start = atoms[1].start, end = atoms[1].end),
        )
        var aiCalls = 0
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                aiCalls++
                """
                {"segments":[
                  {"atomIds":["${atoms[0].id}"],"roleType":"character","characterId":"c1","emotion":"angry","confidence":0.9},
                  {"atomIds":["${atoms[1].id}"],"roleType":"character","characterId":"c1","emotion":"sad","confidence":0.9}
                ]}
                """.trimIndent()
            },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(), segments = ruleSegments, fromCache = false,
            ),
            paragraphs = listOf(paragraph),
            mode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicy.SentenceLevel,
            queuedSegmentIds = setOf("r1"),
        )

        assertTrue("AiUnderstanding must still call AI even with queued prefix", aiCalls > 0)
        assertEquals(2, result.segments.size)
        val second = result.segments.first { it.start == atoms[1].start }
        assertEquals(SpeechResolutionSource.Ai, second.source)
    }

    @Test
    fun `prompt characters truncate aliases and personality`() = runBlocking {
        val longProfile = BookCharacterProfile(
            id = "c1",
            bookUrl = "book",
            name = "张三",
            aliasesJson = GSON.toJson(
                listOf("别称一", "别称二", "别称三", "别称四", "别称五", "别称六"),
            ),
            personality = "性".repeat(200),
            status = BookCharacterProfile.STATUS_ACTIVE,
        )
        var captured: AiGenerateRequest? = null
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { request ->
                captured = request
                """{"segments":[{"segmentId":"s1","roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(listOf(longProfile)),
            gateway,
        )

        useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(segment("s1", SpeechRoleType.Character)),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
        )

        val payload = JsonParser.parseString(captured!!.messages.last().content).asJsonObject
        val character = payload.getAsJsonArray("characters").first().asJsonObject
        val aliases = character.getAsJsonArray("aliases")
        assertTrue("aliases must be capped to <= 4", aliases.size() <= 4)
        assertTrue(
            "total alias chars must be bounded",
            aliases.sumOf { it.asString.length } <= 48,
        )
        assertTrue(
            "personality must be truncated",
            character.get("personality").asString.length <= 80,
        )
    }

    @Test
    fun `prompt aliases deduplicate name and truncate long entries`() = runBlocking {
        val longAlias = "超长别名超长别名超长别名超长别名"
        val profile = BookCharacterProfile(
            id = "c1",
            bookUrl = "book",
            name = "张三",
            aliasesJson = GSON.toJson(
                listOf("张三", "别名A", "别名A", longAlias, "别名B", "别名C", "别名D"),
            ),
            personality = "性".repeat(200),
            status = BookCharacterProfile.STATUS_ACTIVE,
        )
        var captured: AiGenerateRequest? = null
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { request ->
                captured = request
                """{"segments":[{"segmentId":"s1","roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(listOf(profile)),
            FakeChapterSpeechGateway(),
        )
        useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(segment("s1", SpeechRoleType.Character)),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
        )
        val payload = JsonParser.parseString(captured!!.messages.last().content).asJsonObject
        val character = payload.getAsJsonArray("characters").first().asJsonObject
        val aliases = character.getAsJsonArray("aliases").map { it.asString }
        assertTrue(aliases.size <= 4)
        assertTrue(aliases.all { it.length <= 16 })
        assertTrue(aliases.all { it != "张三" })
        assertEquals(aliases.distinct(), aliases)
        assertTrue(aliases.sumOf { it.length } <= 48)
        assertTrue("别名A" in aliases)
    }

    @Test
    fun `hasCachedAiAnalysis rejects failed rule shell and accepts real ai segments`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。", chapterPosition = 0)
        val paragraphs = listOf(paragraph)
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { "{}" },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )
        val snapshot = useCase.prepareSnapshot(
            bookUrl = "book",
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
        )
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val cached = analysis().copy(
            id = "analysis-ai",
            bookUrl = "book",
            chapterIndex = 0,
            contentHash = contentHash,
            resolverVersion = snapshot.resolverVersion,
            status = SpeechAnalysisStatus.Success,
        )
        gateway.cachedAnalysis = cached
        gateway.cachedSegments = listOf(
            segment("s1", SpeechRoleType.Character, analysisId = "analysis-ai", source = SpeechResolutionSource.Rule),
        )

        assertFalse(
            "rule-only shell must not be treated as reusable AI cache",
            useCase.hasCachedAiAnalysis(
                bookUrl = "book",
                chapterIndex = 0,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
        )

        gateway.cachedSegments = listOf(
            segment("s1", SpeechRoleType.Character, analysisId = "analysis-ai", source = SpeechResolutionSource.Ai),
        )
        gateway.cachedAnalysis = cached.copy(aiCompletedAt = 100L)
        assertTrue(
            useCase.hasCachedAiAnalysis(
                bookUrl = "book",
                chapterIndex = 0,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
        )

        gateway.cachedAnalysis = cached.copy(status = SpeechAnalysisStatus.Failed, aiCompletedAt = 100L)
        assertFalse(
            useCase.hasCachedAiAnalysis(
                bookUrl = "book",
                chapterIndex = 0,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
        )
    }

    @Test
    fun `cacheOnly cache hit returns read only without saving analysis`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。", chapterPosition = 0)
        val paragraphs = listOf(paragraph)
        val gateway = FakeChapterSpeechGateway()
        var aiCalls = 0
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                aiCalls++
                "{}"
            },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )
        val snapshot = useCase.prepareSnapshot(
            bookUrl = "book",
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
        )
        val cached = analysis().copy(
            id = "analysis-ai",
            bookUrl = "book",
            chapterIndex = 0,
            contentHash = SpeechIdentity.chapterContentHash(paragraphs),
            resolverVersion = snapshot.resolverVersion,
            status = SpeechAnalysisStatus.Success,
            analysisKind = SpeechAnalysisMode.RuleWithAi.storageValue,
            aiCompletedAt = 100L,
        )
        val cachedSegments = listOf(
            segment("s1", SpeechRoleType.Character, analysisId = "analysis-ai", source = SpeechResolutionSource.Ai),
        )
        gateway.cachedAnalysis = cached
        gateway.cachedSegments = cachedSegments

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = cached,
                segments = cachedSegments,
                fromCache = true,
            ),
            paragraphs = paragraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            cacheOnly = true,
        )

        assertEquals(0, aiCalls)
        assertEquals(0, gateway.saveCount)
        assertTrue(result.fromCache)
        assertEquals(cachedSegments.size, result.segments.size)
    }

    @Test
    fun `successful rule with ai refinement stamps completion and kind`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                """{"segments":[{"segmentId":"s1","roleType":"character","characterId":null,"emotion":"sad","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(segment("s1", SpeechRoleType.Character)),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            now = 1234L,
        )

        assertEquals(1234L, result.analysis.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, result.analysis.analysisKind)
        assertEquals(1234L, gateway.savedAnalysis?.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, gateway.savedAnalysis?.analysisKind)
    }

    @Test
    fun `pure narrator rule with ai mode stamps completion without calling ai`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { error("pure narration must not call AI") },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(
                    segment("s1", SpeechRoleType.Narrator, start = 0, end = 4, text = "第一句。")
                        .copy(confidence = 0.95f),
                ),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            now = 3456L,
        )

        assertEquals(3456L, result.analysis.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, result.analysis.analysisKind)
        assertEquals(3456L, gateway.savedAnalysis?.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, gateway.savedAnalysis?.analysisKind)
        assertEquals(1, gateway.saveCount)
    }

    @Test
    fun `locally fully resolved dialogue stamps completion without calling ai`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { error("locally resolved dialogue must not call AI") },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(
                    segment(
                        "s1", SpeechRoleType.Character,
                        start = 0, end = 4, text = "你好。",
                        characterId = "c1", characterName = "张三",
                    ).copy(confidence = 0.94f),
                ),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            now = 3457L,
        )

        assertEquals(3457L, result.analysis.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, result.analysis.analysisKind)
        assertEquals(1, gateway.saveCount)
    }

    @Test
    fun `all user locked segments stamp completion without calling ai`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { error("all locked chapter must not call AI") },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(
                    segment(
                        "s1", SpeechRoleType.Character,
                        start = 0, end = 4, text = "你好。",
                        userLocked = true,
                    ),
                ),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            now = 3458L,
        )

        assertEquals(3458L, result.analysis.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, result.analysis.analysisKind)
        assertEquals(1, gateway.saveCount)
    }

    @Test
    fun `queued ai-needed segment skipped by queue does not stamp completion`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { error("queued segment must not trigger AI") },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(
                    segment(
                        "s1", SpeechRoleType.Character,
                        start = 0, end = 4, text = "你好。",
                        characterId = null,
                    ),
                ),
                fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            queuedSegmentIds = setOf("s1"),
            now = 3459L,
        )

        assertNull(result.analysis.aiCompletedAt)
        assertNull(gateway.savedAnalysis?.aiCompletedAt)
        assertEquals(1, gateway.saveCount)
    }

    @Test
    fun `successful ai understanding refinement records ai understanding kind`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val paragraphs = listOf(CanonicalSpeechParagraph(0, "第一句。", 0))
        val atom = AiSpeechAtomizer.atomize(paragraphs.single()).single()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                """{"segments":[{"atomIds":["${atom.id}"],"roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(),
                segments = listOf(
                    segment("s1", SpeechRoleType.Narrator, start = 0, end = 4, text = "第一句。"),
                ),
                fromCache = false,
            ),
            paragraphs = paragraphs,
            mode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            now = 2345L,
        )

        assertEquals(2345L, result.analysis.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.AiUnderstanding.storageValue, result.analysis.analysisKind)
        assertEquals(1, gateway.saveCount)
    }

    @Test
    fun `legacy ai source segments without aiCompletedAt are not treated as cached ai`() = runBlocking {
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。", chapterPosition = 0)
        val paragraphs = listOf(paragraph)
        val gateway = FakeChapterSpeechGateway()
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { "{}" },
            FakeBookKnowledgeGateway(profiles()),
            gateway,
        )
        val snapshot = useCase.prepareSnapshot(
            bookUrl = "book",
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
        )
        val legacy = analysis().copy(
            id = "analysis-ai",
            bookUrl = "book",
            chapterIndex = 0,
            contentHash = SpeechIdentity.chapterContentHash(paragraphs),
            resolverVersion = snapshot.resolverVersion,
            status = SpeechAnalysisStatus.Success,
            analysisKind = SpeechAnalysisMode.RuleWithAi.storageValue,
            aiCompletedAt = null,
        )
        gateway.cachedAnalysis = legacy
        gateway.cachedSegments = listOf(
            segment("s1", SpeechRoleType.Character, analysisId = "analysis-ai", source = SpeechResolutionSource.Ai),
        )

        assertFalse(
            useCase.hasCachedAiAnalysis(
                bookUrl = "book",
                chapterIndex = 0,
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
        )
    }

    @Test
    fun `failed force refresh does not overwrite complete ai cache`() = runBlocking {
        val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。", chapterPosition = 0)
        val paragraphs = listOf(paragraph)
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway { error("network failed") },
            FakeBookKnowledgeGateway(profiles()),
            repo,
        )
        val snapshot = useCase.prepareSnapshot(
            bookUrl = "book",
            mode = SpeechAnalysisMode.RuleWithAi,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
        )
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val analysisId = SpeechIdentity.analysisId("book", 0, contentHash, snapshot.resolverVersion)
        val cachedAnalysis = ChapterSpeechAnalysis(
            id = analysisId,
            bookUrl = "book",
            chapterIndex = 0,
            contentHash = contentHash,
            resolverVersion = snapshot.resolverVersion,
            characterRevision = "",
            status = SpeechAnalysisStatus.Success,
            analysisKind = SpeechAnalysisMode.RuleWithAi.storageValue,
            aiCompletedAt = 100L,
        )
        val cachedSegments = listOf(
            segment(
                "s1", SpeechRoleType.Narrator, analysisId = analysisId,
                start = 0, end = 4, text = "第一句。",
                source = SpeechResolutionSource.Ai,
            ),
        )
        repo.saveAnalysis(cachedAnalysis, cachedSegments)

        val failure = runCatching {
            useCase(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = cachedAnalysis,
                    segments = cachedSegments,
                    fromCache = true,
                ),
                paragraphs = paragraphs,
                mode = SpeechAnalysisMode.RuleWithAi,
                policy = ContentSplitPolicy.SentenceLevel,
                reasoningLevel = AiReasoningLevel.OFF,
                forceRefresh = true,
                now = 999L,
            )
        }
        assertTrue(failure.isFailure)
        val stored = repo.getAnalysis("book", 0, contentHash, snapshot.resolverVersion)
        assertEquals(100L, stored?.aiCompletedAt)
        assertEquals(SpeechAnalysisMode.RuleWithAi.storageValue, stored?.analysisKind)
        assertEquals(cachedSegments, repo.getSegments(analysisId))
    }

    @Test
    fun `invalid force refresh groups do not demote complete ai cache`() = runBlocking {
        val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
        val paragraph = CanonicalSpeechParagraph(index = 0, text = "第一句。", chapterPosition = 0)
        val paragraphs = listOf(paragraph)
        val useCase = RefineSpeechWithAiUseCase(
            FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            FakeAiTextGateway {
                """{"segments":[{"atomIds":["missing-atom"],"roleType":"narrator","characterId":null,"emotion":"neutral","confidence":0.9}]}"""
            },
            FakeBookKnowledgeGateway(profiles()),
            repo,
        )
        val snapshot = useCase.prepareSnapshot(
            bookUrl = "book",
            mode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
        )
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val analysisId = SpeechIdentity.analysisId("book", 0, contentHash, snapshot.resolverVersion)
        val cachedAnalysis = ChapterSpeechAnalysis(
            id = analysisId,
            bookUrl = "book",
            chapterIndex = 0,
            contentHash = contentHash,
            resolverVersion = snapshot.resolverVersion,
            characterRevision = "",
            status = SpeechAnalysisStatus.Success,
            analysisKind = SpeechAnalysisMode.AiUnderstanding.storageValue,
            aiCompletedAt = 100L,
        )
        val cachedSegments = listOf(
            segment(
                "s1", SpeechRoleType.Narrator, analysisId = analysisId,
                start = 0, end = 2, text = "第一",
                source = SpeechResolutionSource.Ai,
            ),
            segment(
                "s2", SpeechRoleType.Narrator, analysisId = analysisId,
                start = 2, end = 4, text = "句。",
                source = SpeechResolutionSource.Ai,
            ),
        )
        repo.saveAnalysis(cachedAnalysis, cachedSegments)

        val result = useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = cachedAnalysis,
                segments = cachedSegments,
                fromCache = true,
            ),
            paragraphs = paragraphs,
            mode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicy.SentenceLevel,
            reasoningLevel = AiReasoningLevel.OFF,
            forceRefresh = true,
            now = 999L,
        )

        assertEquals(100L, result.analysis.aiCompletedAt)
        val stored = repo.getAnalysis("book", 0, contentHash, snapshot.resolverVersion)
        assertEquals(100L, stored?.aiCompletedAt)
        assertEquals(cachedSegments, repo.getSegments(analysisId))
    }

    @Test
    fun `malformed ai json fails without saving partial analysis`() = runBlocking {
        val gateway = FakeChapterSpeechGateway()
        val failure = runCatching {
            refine(gateway = gateway, response = "{not-valid-json")
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals(0, gateway.saveCount)
        assertNull(gateway.savedSegments)
    }

    private suspend fun refine(
        gateway: FakeChapterSpeechGateway,
        response: String,
        segmentList: List<ChapterSpeechSegment>? = null,
        enableSpeechEmotion: Boolean = true,
        queuedSegmentIdsProvider: (() -> Set<String>)? = null,
    ): ChapterSpeechAnalysisResult {
        val segments = segmentList ?: listOf(
            segment("s1", SpeechRoleType.Character),
            segment("s2", SpeechRoleType.Character),
            segment("s3", SpeechRoleType.Character),
        )
        val useCase = RefineSpeechWithAiUseCase(
            aiProfileGateway = FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
            aiTextGateway = FakeAiTextGateway { response },
            bookKnowledgeGateway = FakeBookKnowledgeGateway(profiles()),
            chapterSpeechGateway = gateway,
        )
        return useCase(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis(), segments = segments, fromCache = false,
            ),
            paragraphs = emptyList(),
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = ContentSplitPolicy.SentenceLevel,
            enableSpeechEmotion = enableSpeechEmotion,
            queuedSegmentIdsProvider = queuedSegmentIdsProvider,
        )
    }

    private fun prepareUseCase(
        speechGateway: FakeChapterSpeechGateway,
        textGateway: FakeAiTextGateway,
        profileGateway: FakeAiProfileGateway = FakeAiProfileGateway(preset(AiReasoningLevel.OFF)),
    ): PrepareChapterSpeechPlanUseCase {
        val knowledge = FakeBookKnowledgeGateway(profiles())
        return PrepareChapterSpeechPlanUseCase(
            analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(speechGateway),
            resolveLocalSpeakers = ResolveLocalSpeakersUseCase(knowledge, speechGateway),
            refineSpeechWithAi = RefineSpeechWithAiUseCase(
                profileGateway, textGateway, knowledge, speechGateway,
            ),
            buildSpeechPlan = BuildSpeechPlanUseCase(EmptyVoiceGateway()),
        )
    }

    private fun analysis() = ChapterSpeechAnalysis(
        id = "analysis-1",
        bookUrl = "book",
        chapterIndex = 0,
        contentHash = "hash",
        resolverVersion = "v",
        characterRevision = "",
        status = SpeechAnalysisStatus.Partial,
    )

    private fun profiles() = listOf(
        BookCharacterProfile(
            id = "c1",
            bookUrl = "book",
            name = "张三",
            status = BookCharacterProfile.STATUS_ACTIVE,
        ),
    )

    private fun segment(
        id: String,
        roleType: SpeechRoleType,
        start: Int? = null,
        end: Int? = null,
        userLocked: Boolean = false,
        analysisId: String = "analysis-1",
        characterId: String? = null,
        characterName: String = "",
        paragraphIndex: Int = 0,
        chapterPosition: Int = 0,
        source: SpeechResolutionSource = SpeechResolutionSource.Rule,
        updatedAt: Long = 0L,
        text: String? = null,
    ): ChapterSpeechSegment {
        val suffix = id.dropWhile { !it.isDigit() }.toIntOrNull() ?: 1
        val resolvedStart = start ?: ((suffix - 1) * 2)
        val resolvedEnd = end ?: (resolvedStart + 2)
        return ChapterSpeechSegment(
            id = id,
            analysisId = analysisId,
            bookUrl = "book",
            chapterIndex = 0,
            paragraphIndex = paragraphIndex,
            start = resolvedStart,
            end = resolvedEnd,
            chapterPosition = chapterPosition + resolvedStart,
            text = text ?: "台".repeat((resolvedEnd - resolvedStart).coerceAtLeast(0)),
            roleType = roleType,
            confidence = 0.5f,
            source = source,
            userLocked = userLocked,
            characterId = characterId,
            characterName = characterName,
            updatedAt = updatedAt,
        )
    }

    private fun preset(reasoningLevel: AiReasoningLevel) = AiTaskPresetConfig(
        id = "preset-analysis",
        taskType = AiTaskType.ANALYZE_SPEECH,
        name = "Default Analysis",
        model = AiModelConfig(
            id = "model-1",
            provider = AiProviderConfig(
                id = "zhipu",
                name = "Zhipu AI",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = "https://open.bigmodel.cn/api/paas/v4",
                apiKey = "test",
            ),
            displayName = "GLM-4.7-Flash",
            modelId = "glm-4.7-flash",
            defaultParams = AiGenerationParams(reasoningLevel = reasoningLevel),
        ),
        promptTemplate = "prompt",
        params = AiGenerationParams(temperature = 0.7f, reasoningLevel = reasoningLevel),
    )
}

private class FakeAiTextGateway(
    private val respond: suspend (AiGenerateRequest) -> String,
) : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> =
        Result.success(AiGenerateResponse(respond(request)))

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class FakeAiProfileGateway(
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

private class FakeBookKnowledgeGateway(
    var profiles: List<BookCharacterProfile>,
) : BookKnowledgeGateway {
    var onGetProfiles: (() -> Unit)? = null

    override suspend fun searchCharacterProfiles(
        bookUrl: String, query: String, limit: Int,
    ): List<BookCharacterProfile> = profiles

    override suspend fun getCharacterProfiles(bookUrl: String, limit: Int): List<BookCharacterProfile> {
        val current = profiles
        onGetProfiles?.invoke()
        return current
    }
    override suspend fun getCharacterProfile(bookUrl: String, idOrName: String) =
        profiles.firstOrNull { it.id == idOrName || it.name == idOrName }

    override suspend fun getCharacterEvents(
        bookUrl: String, characterId: String?, maxChapterIndex: Int?, limit: Int,
    ): List<BookCharacterEvent> = emptyList()

    override suspend fun getCharacterRelations(
        bookUrl: String, characterId: String, limit: Int,
    ): List<BookCharacterRelation> = emptyList()

    override suspend fun getBookCharacterRelations(
        bookUrl: String, limit: Int,
    ): List<BookCharacterRelation> = emptyList()

    override suspend fun searchKnowledgeEntries(
        bookUrl: String, query: String, type: String?, chapterIndex: Int?, limit: Int,
    ): List<BookKnowledgeEntry> = emptyList()

    override suspend fun getOutlineNodes(
        bookUrl: String, chapterIndex: Int?, nodeType: String?, limit: Int,
    ): List<BookOutlineNode> = emptyList()

    override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) = Unit
    override suspend fun upsertCharacterEvent(event: BookCharacterEvent) = Unit
    override suspend fun upsertCharacterRelation(relation: BookCharacterRelation) = Unit
    override suspend fun upsertKnowledgeEntry(entry: BookKnowledgeEntry) = Unit
    override suspend fun upsertOutlineNode(node: BookOutlineNode) = Unit
    override suspend fun deleteCharacterProfile(
        bookUrl: String, characterId: String, deleteRelations: Boolean, deleteEvents: Boolean,
    ) = Unit

    override suspend fun deleteCharacterRelation(relationId: String) = Unit
    override suspend fun deleteKnowledgeEntry(entryId: String) = Unit
}

private class FakeChapterSpeechGateway : ChapterSpeechGateway {
    var latest: List<ChapterSpeechSegment> = emptyList()
    var savedSegments: List<ChapterSpeechSegment>? = null
    var savedAnalysis: ChapterSpeechAnalysis? = null
    var cachedAnalysis: ChapterSpeechAnalysis? = null
    var cachedSegments: List<ChapterSpeechSegment> = emptyList()
    var saveCount = 0
    val requestedResolverVersions = mutableListOf<String>()

    override suspend fun getAnalysis(
        bookUrl: String, chapterIndex: Int, contentHash: String, resolverVersion: String,
    ): ChapterSpeechAnalysis? {
        requestedResolverVersions += resolverVersion
        val cached = cachedAnalysis ?: return null
        return cached.takeIf {
            it.bookUrl == bookUrl &&
                it.chapterIndex == chapterIndex &&
                it.contentHash == contentHash &&
                it.resolverVersion == resolverVersion
        }
    }

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) = Unit
    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis, segments: List<ChapterSpeechSegment>,
    ) {
        saveCount++
        savedAnalysis = analysis
        savedSegments = segments
        latest = segments
    }

    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> {
        val cached = cachedAnalysis
        return if (cached != null && cached.id == analysisId) cachedSegments else latest
    }
    override suspend fun replaceSegments(
        analysisId: String, segments: List<ChapterSpeechSegment>,
    ) = Unit

    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) = Unit
}

private class EmptyVoiceGateway : ReadAloudVoiceGateway {
    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
    override suspend fun countExcludedVoices(): Int = 0
    override fun observeVoices(): Flow<List<ReadAloudVoice>> = flowOf(emptyList())
    override suspend fun getVoices(): List<ReadAloudVoice> = emptyList()
    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = emptyList()
    override suspend fun getVoice(id: String): ReadAloudVoice? = null
    override suspend fun upsertVoice(voice: ReadAloudVoice) = Unit
    override suspend fun deleteVoice(voice: ReadAloudVoice) = Unit
    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> = flowOf(emptyList())
    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> = emptyList()
    override suspend fun getBinding(
        bookUrl: String, subjectType: String, subjectId: String,
    ): BookVoiceBinding? = null

    override suspend fun upsertBinding(binding: BookVoiceBinding) = Unit
    override suspend fun deleteBinding(binding: BookVoiceBinding) = Unit
}
