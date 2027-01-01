package io.legado.app.domain.usecase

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
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.ui.book.readaloud.preview.ChapterSpeechPreviewUiState
import io.legado.app.ui.book.readaloud.preview.SpeechPreviewFilter
import io.legado.app.ui.book.readaloud.preview.SpeechPreviewSegmentUi
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveLockedSpeechSegmentUseCaseTest {

    private val policy = ContentSplitPolicy.SentenceLevel
    private val bookUrl = "book://save-locked-test"
    private val chapterIndex = 3
    private val paragraphs = listOf(
        CanonicalSpeechParagraph(index = 0, text = "甲乙丙丁戊己", chapterPosition = 0),
        CanonicalSpeechParagraph(index = 1, text = "第二段。", chapterPosition = 20),
    )

    private fun ruleAnalysis(
        id: String,
        resolverVersion: String,
        status: SpeechAnalysisStatus = SpeechAnalysisStatus.Success,
        updatedAt: Long = 10L,
    ): ChapterSpeechAnalysis {
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        return ChapterSpeechAnalysis(
            id = id,
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
            characterRevision = "",
            status = status,
            createdAt = 10L,
            updatedAt = updatedAt,
        )
    }

    private fun segment(
        analysisId: String,
        paragraphIndex: Int,
        start: Int,
        end: Int,
        text: String,
        chapterPosition: Int,
        roleType: SpeechRoleType = SpeechRoleType.Narrator,
        source: SpeechResolutionSource = SpeechResolutionSource.Rule,
        userLocked: Boolean = false,
        characterId: String? = null,
        characterName: String = "",
        emotion: String = SpeechEmotion.Neutral.storageValue,
        createdAt: Long = 10L,
        updatedAt: Long = 10L,
    ): ChapterSpeechSegment = ChapterSpeechSegment(
        id = SpeechIdentity.segmentId(analysisId, paragraphIndex, start, end),
        analysisId = analysisId,
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        paragraphIndex = paragraphIndex,
        start = start,
        end = end,
        chapterPosition = chapterPosition,
        text = text,
        roleType = roleType,
        characterId = characterId,
        characterName = characterName,
        emotion = emotion,
        confidence = 1f,
        source = source,
        userLocked = userLocked,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    private fun useCase(
        gateway: LockedMemoryChapterSpeechGateway,
        knowledge: LockedFakeBookKnowledgeGateway = LockedFakeBookKnowledgeGateway(),
    ): SaveLockedSpeechSegmentUseCase = SaveLockedSpeechSegmentUseCase(
        chapterSpeechGateway = gateway,
        analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(gateway),
        bookKnowledgeGateway = knowledge,
    )

    @Test
    fun `lock splits overlapping rule segment and writes user lock into rule analysis`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val ruleVersion = ruleResolverVersion(policy)
        val analysisId = SpeechIdentity.analysisId(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = SpeechIdentity.chapterContentHash(paragraphs),
            resolverVersion = ruleVersion,
        )
        gateway.seed(
            ruleAnalysis(analysisId, ruleVersion),
            listOf(
                segment(
                    analysisId, 0, 0, 2, "甲乙", 0,
                    roleType = SpeechRoleType.Narrator,
                ),
                segment(
                    analysisId, 0, 2, 6, "丙丁戊己", 2,
                    roleType = SpeechRoleType.Narrator,
                ),
                segment(
                    analysisId, 1, 0, 4, "第二段。", 20,
                    roleType = SpeechRoleType.Narrator,
                ),
            ),
        )
        val result = useCase(gateway)(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 3,
                    end = 5,
                    roleType = SpeechRoleType.Character,
                    characterId = "char-lin",
                    characterName = "林墨",
                    emotion = SpeechEmotion.Cheerful.storageValue,
                ),
                now = 200L,
            )
        )

        val saved = gateway.getSegments(analysisId)
        assertEquals(listOf(0 to 0, 0 to 2, 0 to 3, 0 to 5, 1 to 0), saved.map {
            it.paragraphIndex to it.start
        })
        assertEquals(listOf(2, 1, 2, 1, 4), saved.map { it.end - it.start })
        assertEquals("甲乙丙丁戊己", saved.filter { it.paragraphIndex == 0 }.joinToString("") { it.text })
        assertTrue(saved.zipWithNext().all { (first, second) ->
            first.paragraphIndex != second.paragraphIndex || first.end <= second.start
        })

        val locked = result.lockedSegment
        assertEquals(SpeechIdentity.segmentId(analysisId, 0, 3, 5), locked.id)
        assertEquals(analysisId, locked.analysisId)
        assertEquals("丁戊", locked.text)
        assertEquals(3, locked.chapterPosition)
        assertEquals(SpeechRoleType.Character, locked.roleType)
        assertEquals("char-lin", locked.characterId)
        assertEquals("林墨", locked.characterName)
        assertEquals(SpeechEmotion.Cheerful.storageValue, locked.emotion)
        assertEquals(SpeechResolutionSource.User, locked.source)
        assertTrue(locked.userLocked)
        assertEquals(1f, locked.confidence, 0f)
        assertEquals(200L, locked.createdAt)
        assertEquals(200L, locked.updatedAt)

        val savedAnalysis = gateway.getAnalysisById(analysisId)
        assertNotNull(savedAnalysis)
        assertEquals(ruleVersion, savedAnalysis!!.resolverVersion)
        assertEquals(ruleVersion, result.ruleAnalysis.resolverVersion)
        assertEquals(SpeechAnalysisStatus.Success, savedAnalysis.status)
        assertEquals("丙", saved.first { it.paragraphIndex == 0 && it.start == 2 }.text)
        assertEquals("己", saved.first { it.paragraphIndex == 0 && it.start == 5 }.text)
        assertEquals(
            SpeechResolutionSource.Rule,
            saved.first { it.paragraphIndex == 0 && it.start == 2 }.source,
        )
    }

    @Test
    fun `fresh chapter creates rule authoritative analysis and locks whole paragraph`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val freshParagraphs = listOf(
            CanonicalSpeechParagraph(index = 0, text = "你好呀。", chapterPosition = 0),
        )
        val ruleVersion = ruleResolverVersion(policy)
        val result = useCase(gateway)(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = freshParagraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 0,
                    end = 4,
                    roleType = SpeechRoleType.Narrator,
                    emotion = SpeechEmotion.Calm.storageValue,
                ),
                now = 800L,
            )
        )
        val savedAnalysis = gateway.getAnalysisById(result.ruleAnalysis.id)
        assertNotNull(savedAnalysis)
        assertEquals(ruleVersion, savedAnalysis!!.resolverVersion)
        val saved = gateway.getSegments(result.ruleAnalysis.id)
        assertEquals(1, saved.size)
        val locked = saved.single()
        assertEquals("你好呀。", locked.text)
        assertEquals(SpeechRoleType.Narrator, locked.roleType)
        assertEquals(SpeechEmotion.Calm.storageValue, locked.emotion)
        assertEquals(SpeechResolutionSource.User, locked.source)
        assertTrue(locked.userLocked)
        assertEquals(4, locked.chapterPosition + locked.end)
    }

    @Test
    fun `re-editing same range replaces old lock and invalid emotion falls back to neutral`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val ruleVersion = ruleResolverVersion(policy)
        val analysisId = SpeechIdentity.analysisId(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = SpeechIdentity.chapterContentHash(paragraphs),
            resolverVersion = ruleVersion,
        )
        val oldLock = segment(
            analysisId, 0, 3, 5, "丁戊", 3,
            roleType = SpeechRoleType.Character,
            characterId = "char-lin",
            characterName = "林墨",
            emotion = SpeechEmotion.Sad.storageValue,
            source = SpeechResolutionSource.User,
            userLocked = true,
            createdAt = 50L,
            updatedAt = 100L,
        )
        gateway.seed(
            ruleAnalysis(analysisId, ruleVersion),
            listOf(
                segment(analysisId, 0, 0, 3, "甲乙丙", 0),
                oldLock,
                segment(analysisId, 0, 5, 6, "己", 5),
                segment(analysisId, 1, 0, 4, "第二段。", 20),
            ),
        )

        val result = useCase(gateway)(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 3,
                    end = 5,
                    roleType = SpeechRoleType.Thought,
                    characterId = null,
                    characterName = "",
                    emotion = "not-an-emotion",
                ),
                now = 300L,
            )
        )
        val saved = gateway.getSegments(analysisId)
        val locks = saved.filter { it.userLocked }
        assertEquals(1, locks.size)
        val locked = locks.single()
        assertEquals(oldLock.id, locked.id)
        assertEquals(50L, locked.createdAt)
        assertEquals(300L, locked.updatedAt)
        assertEquals(SpeechEmotion.Neutral.storageValue, locked.emotion)
        assertEquals(SpeechRoleType.Thought, locked.roleType)
        assertEquals(null, locked.characterId)
        assertEquals("甲乙丙丁戊己", saved.filter { it.paragraphIndex == 0 }.joinToString("") { it.text })
        assertEquals(SpeechAnalysisStatus.Partial, result.ruleAnalysis.status)
    }

    @Test
    fun `rule lock survives cached analyze and mirrors into existing ai analysis only`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val knowledge = LockedFakeBookKnowledgeGateway()
        val ruleVersion = ruleResolverVersion(policy)
        val aiVersion = "ai-understanding-test-v1"
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val ruleId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, ruleVersion)
        val aiId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, aiVersion)
        gateway.seed(
            ruleAnalysis(ruleId, ruleVersion),
            listOf(segment(ruleId, 0, 0, 6, "甲乙丙丁戊己", 0)),
        )
        gateway.seed(
            ruleAnalysis(aiId, aiVersion),
            listOf(
                segment(
                    aiId, 0, 0, 6, "甲乙丙丁戊己", 0,
                    roleType = SpeechRoleType.Narrator,
                    source = SpeechResolutionSource.Ai,
                ),
            ),
        )

        val save = useCase(gateway, knowledge)
        val result = save(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 1,
                    end = 4,
                    roleType = SpeechRoleType.Thought,
                    characterId = "char-lin",
                    characterName = "林墨",
                    emotion = SpeechEmotion.Whispering.storageValue,
                ),
                mirrorResolverVersions = listOf(aiVersion, "missing-ai-version"),
                now = 500L,
            )
        )
        assertEquals(listOf(aiVersion), result.mirroredResolverVersions)
        assertFalse(gateway.hasAnalysis("missing-ai-version"))

        // Rule 权威行完整覆盖且仍挂在 rule resolverVersion 下。
        val ruleSegments = gateway.getSegments(ruleId)
        assertEquals("甲乙丙丁戊己", ruleSegments.joinToString("") { it.text })
        assertEquals(SpeechIdentity.segmentId(ruleId, 0, 1, 4), ruleSegments.single { it.userLocked }.id)
        assertEquals(SpeechResolutionSource.User, ruleSegments.single { it.userLocked }.source)

        // AI 缓存行的锁定段用 AI analysisId 重算 id，防止跨分析混用主键。
        val aiSegments = gateway.getSegments(aiId)
        val aiLock = aiSegments.single { it.userLocked }
        assertEquals(aiId, aiLock.analysisId)
        assertEquals(SpeechIdentity.segmentId(aiId, 0, 1, 4), aiLock.id)
        assertEquals("乙丙丁", aiLock.text)
        assertEquals("甲乙丙丁戊己", aiSegments.joinToString("") { it.text })
        assertEquals(
            SpeechRoleType.Thought,
            aiLock.roleType,
        )

        // 规则重新分析命中缓存后，锁定设置 100% 保留。
        val reanalyzed = AnalyzeChapterSpeechUseCase(gateway)(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            paragraphs = paragraphs,
            resolverVersion = ruleVersion,
            policy = policy,
            now = 900L,
        )
        assertTrue(reanalyzed.fromCache)
        val afterReanalysis = reanalyzed.segments.single { it.userLocked }
        assertEquals("char-lin", afterReanalysis.characterId)
        assertEquals(SpeechRoleType.Thought, afterReanalysis.roleType)
        assertEquals(SpeechEmotion.Whispering.storageValue, afterReanalysis.emotion)
        assertEquals("甲乙丙丁戊己", reanalyzed.segments.joinToString("") { it.text })
    }

    @Test
    fun `createCharacter reuses existing active name and otherwise upserts user profile`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val existing = BookCharacterProfile(
            id = "char-existing",
            bookUrl = bookUrl,
            name = "林墨",
            status = BookCharacterProfile.STATUS_ACTIVE,
            source = BookCharacterProfile.SOURCE_USER,
        )
        val knowledge = LockedFakeBookKnowledgeGateway(mutableListOf(existing))
        val save = useCase(gateway, knowledge)
        val reused = save.createCharacter(bookUrl, "  林墨  ", now = 100L)
        assertEquals("char-existing", reused.id)
        assertEquals(0, knowledge.upsertCount)

        val created = save.createCharacter(bookUrl, "  新角色  ", now = 200L)
        assertEquals("新角色", created.name)
        assertEquals(BookCharacterProfile.SOURCE_USER, created.source)
        assertEquals(BookCharacterProfile.STATUS_ACTIVE, created.status)
        assertEquals(1f, created.confidence, 0f)
        assertEquals(200L, created.createdAt)
        assertEquals(1, knowledge.upsertCount)
        assertTrue(knowledge.profiles.any { it.id == created.id && it.name == "新角色" })
    }

    @Test
    fun `mirror preserves old ai matching segment createdAt`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val ruleVersion = ruleResolverVersion(policy)
        val aiVersion = "ai-understanding-mirror-v1"
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val ruleId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, ruleVersion)
        val aiId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, aiVersion)
        gateway.seed(
            ruleAnalysis(ruleId, ruleVersion),
            listOf(segment(ruleId, 0, 0, 6, "甲乙丙丁戊己", 0)),
        )
        gateway.seed(
            ruleAnalysis(aiId, aiVersion),
            listOf(
                segment(aiId, 0, 0, 1, "甲", 0, source = SpeechResolutionSource.Ai, createdAt = 11L),
                segment(aiId, 0, 1, 4, "乙丙丁", 1, source = SpeechResolutionSource.Ai, createdAt = 77L),
                segment(aiId, 0, 4, 6, "戊己", 4, source = SpeechResolutionSource.Ai, createdAt = 13L),
            ),
        )

        val result = useCase(gateway)(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 1,
                    end = 4,
                    roleType = SpeechRoleType.Character,
                    characterId = "char-lin",
                    characterName = "林墨",
                    emotion = SpeechEmotion.Cheerful.storageValue,
                ),
                mirrorResolverVersions = listOf(aiVersion),
                now = 500L,
            )
        )

        assertEquals(listOf(aiVersion), result.mirroredResolverVersions)
        val aiLock = gateway.getSegments(aiId).single { it.userLocked }
        assertEquals(77L, aiLock.createdAt)
        assertEquals(500L, aiLock.updatedAt)
        assertEquals("乙丙丁", aiLock.text)
        assertEquals("甲乙丙丁戊己", gateway.getSegments(aiId).joinToString("") { it.text })
    }

    @Test
    fun `mirror failure retries with fresh recompute and never damages rule lock`() = runBlocking {
        val gateway = LockedMemoryChapterSpeechGateway()
        val ruleVersion = ruleResolverVersion(policy)
        val aiVersion = "ai-understanding-flaky-v1"
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val ruleId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, ruleVersion)
        val aiId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, aiVersion)
        gateway.seed(
            ruleAnalysis(ruleId, ruleVersion),
            listOf(segment(ruleId, 0, 0, 6, "甲乙丙丁戊己", 0)),
        )
        gateway.seed(
            ruleAnalysis(aiId, aiVersion),
            listOf(segment(aiId, 0, 0, 6, "甲乙丙丁戊己", 0, source = SpeechResolutionSource.Ai)),
        )
        gateway.failSaveForResolverVersion = aiVersion

        val result = useCase(gateway)(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = policy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 0,
                    start = 1,
                    end = 4,
                    roleType = SpeechRoleType.Thought,
                    characterId = "char-lin",
                    characterName = "林墨",
                ),
                mirrorResolverVersions = listOf(aiVersion),
                now = 600L,
            )
        )

        // 镜像失败重算一次后仍失败：不向上抛错，Rule 权威锁已落库不受影响。
        assertEquals(2, gateway.saveAttemptsFor(aiVersion))
        assertTrue(result.mirroredResolverVersions.isEmpty())
        assertEquals(listOf(aiVersion), result.failedMirrorResolverVersions)
        val ruleLock = gateway.getSegments(ruleId).single { it.userLocked }
        assertEquals("乙丙丁", ruleLock.text)
        assertEquals(SpeechRoleType.Thought, ruleLock.roleType)
        assertEquals(600L, ruleLock.updatedAt)
    }

    @Test
    fun `force refresh re-requests ai and preserves user locked segments`() = runBlocking {
        val lockPolicy = ContentSplitPolicy(
            mode = ReadAloudContentSplitMode.SmartMerge,
            symbols = emptySet(),
            allowRoleSplits = false,
        )
        val forceParagraphs = listOf(
            CanonicalSpeechParagraph(index = 0, text = "甲乙丙丁", chapterPosition = 0),
        )
        val contentHash = SpeechIdentity.chapterContentHash(forceParagraphs)
        val aiVersion = "ai-understanding-force-v1"
        val analysis = ChapterSpeechAnalysis(
            id = "ai-analysis",
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = aiVersion,
            characterRevision = "",
            status = SpeechAnalysisStatus.Partial,
        )
        fun seededGateway(): LockedMemoryChapterSpeechGateway =
            LockedMemoryChapterSpeechGateway().apply {
                seed(
                    analysis,
                    listOf(
                        segment(
                            analysis.id, 0, 0, 2, "甲乙", 0,
                            roleType = SpeechRoleType.Character,
                            characterId = "old",
                            characterName = "旧角色",
                            emotion = SpeechEmotion.Sad.storageValue,
                            source = SpeechResolutionSource.Ai,
                            userLocked = true,
                        ),
                        segment(
                            analysis.id, 0, 2, 4, "丙丁", 2,
                            roleType = SpeechRoleType.Character,
                            characterId = "c1",
                            characterName = "张三",
                            emotion = SpeechEmotion.Neutral.storageValue,
                            source = SpeechResolutionSource.Ai,
                            userLocked = false,
                        ),
                    ),
                )
            }
        val unlockedId = SpeechIdentity.segmentId(analysis.id, 0, 2, 4)
        val response = """
            {"segments":[{"segmentId":"$unlockedId","roleType":"character",
            "characterId":"c1","emotion":"angry","confidence":0.95}]}
        """.trimIndent()
        val knowledge = LockedFakeBookKnowledgeGateway(
            mutableListOf(
                BookCharacterProfile(
                    id = "c1",
                    bookUrl = bookUrl,
                    name = "张三",
                    status = BookCharacterProfile.STATUS_ACTIVE,
                ),
            ),
        )

        // 默认 forceRefresh=false：全 AI 缓存命中早退，不发 AI 请求。
        val cacheGateway = seededGateway()
        val cacheTextGateway = LockedFakeAiTextGateway { response }
        RefineSpeechWithAiUseCase(
            LockedFakeAiProfileGateway(aiPreset()),
            cacheTextGateway,
            knowledge,
            cacheGateway,
        )(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis,
                segments = cacheGateway.getSegments(analysis.id),
                fromCache = true,
            ),
            paragraphs = forceParagraphs,
            mode = SpeechAnalysisMode.AiUnderstanding,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = lockPolicy,
            enableSpeechEmotion = true,
        )
        assertEquals(0, cacheTextGateway.calls)

        // forceRefresh=true：真实重新请求 AI，只更新未锁定段，锁定段原样保留。
        val forceGateway = seededGateway()
        val forceTextGateway = LockedFakeAiTextGateway { response }
        RefineSpeechWithAiUseCase(
            LockedFakeAiProfileGateway(aiPreset()),
            forceTextGateway,
            knowledge,
            forceGateway,
        )(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis,
                segments = forceGateway.getSegments(analysis.id),
                fromCache = true,
            ),
            paragraphs = forceParagraphs,
            mode = SpeechAnalysisMode.AiUnderstanding,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = lockPolicy,
            enableSpeechEmotion = true,
            forceRefresh = true,
        )
        assertEquals(1, forceTextGateway.calls)
        val saved = forceGateway.getSegments(analysis.id)
        val locked = saved.first { it.start == 0 }
        val refreshed = saved.first { it.start == 2 }
        assertTrue(locked.userLocked)
        assertEquals("旧角色", locked.characterName)
        assertEquals(SpeechEmotion.Sad.storageValue, locked.emotion)
        assertEquals(SpeechEmotion.Angry.storageValue, refreshed.emotion)
        assertEquals(SpeechResolutionSource.Ai, refreshed.source)
        assertEquals("甲乙丙丁", saved.joinToString("") { it.text })

        // 请求失败：抛错且不写库，原缓存与锁定段保持不变。
        val failGateway = seededGateway()
        val failTextGateway = LockedFakeAiTextGateway { error("boom") }
        val failure = runCatching {
            RefineSpeechWithAiUseCase(
                LockedFakeAiProfileGateway(aiPreset()),
                failTextGateway,
                knowledge,
                failGateway,
            )(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = analysis,
                    segments = failGateway.getSegments(analysis.id),
                    fromCache = true,
                ),
                paragraphs = forceParagraphs,
                mode = SpeechAnalysisMode.AiUnderstanding,
                reasoningLevel = AiReasoningLevel.OFF,
                policy = lockPolicy,
                enableSpeechEmotion = true,
                forceRefresh = true,
            )
        }
        assertTrue(failure.isFailure)
        assertEquals(0, failGateway.saveMergedAttempts)
        val untouched = failGateway.getSegments(analysis.id)
        assertEquals(SpeechEmotion.Neutral.storageValue, untouched.first { it.start == 2 }.emotion)
        assertEquals(SpeechEmotion.Sad.storageValue, untouched.first { it.start == 0 }.emotion)
    }

    @Test
    fun `rule with ai force refresh re-requests ai and keeps locked segments`() = runBlocking {
        val forceParagraphs = listOf(
            CanonicalSpeechParagraph(index = 0, text = "甲乙丙丁", chapterPosition = 0),
        )
        val contentHash = SpeechIdentity.chapterContentHash(forceParagraphs)
        val knowledge = LockedFakeBookKnowledgeGateway(
            mutableListOf(
                BookCharacterProfile(
                    id = "c1",
                    bookUrl = bookUrl,
                    name = "张三",
                    status = BookCharacterProfile.STATUS_ACTIVE,
                ),
            ),
        )
        val refine = RefineSpeechWithAiUseCase(
            LockedFakeAiProfileGateway(aiPreset()),
            LockedFakeAiTextGateway { error("unused") },
            knowledge,
            LockedMemoryChapterSpeechGateway(),
        )
        val ruleWithAiVersion = refine.resolverVersion(
            bookUrl,
            SpeechAnalysisMode.RuleWithAi,
            policy,
        )
        val analysis = ChapterSpeechAnalysis(
            id = "rule-with-ai-analysis",
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = ruleWithAiVersion,
            characterRevision = "",
            status = SpeechAnalysisStatus.Success,
        )
        fun seededGateway() = LockedMemoryChapterSpeechGateway().apply {
            seed(
                analysis,
                listOf(
                    segment(
                        analysis.id, 0, 0, 2, "甲乙", 0,
                        roleType = SpeechRoleType.Character,
                        characterId = "old",
                        characterName = "旧角色",
                        emotion = SpeechEmotion.Sad.storageValue,
                        source = SpeechResolutionSource.Ai,
                        userLocked = true,
                    ),
                    segment(
                        analysis.id, 0, 2, 4, "丙丁", 2,
                        roleType = SpeechRoleType.Character,
                        characterId = "c1",
                        characterName = "张三",
                        emotion = SpeechEmotion.Neutral.storageValue,
                        source = SpeechResolutionSource.Ai,
                        userLocked = false,
                    ),
                ),
            )
        }

        // forceRefresh=false：未锁定段已是高置信 AI 项，RuleWithAi 不重复请求。
        val cachedGateway = seededGateway()
        val cachedRefine = RefineSpeechWithAiUseCase(
            LockedFakeAiProfileGateway(aiPreset()),
            LockedFakeAiTextGateway { error("should not call") },
            knowledge,
            cachedGateway,
        )
        cachedRefine(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis,
                segments = cachedGateway.getSegments(analysis.id),
                fromCache = true,
            ),
            paragraphs = forceParagraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = policy,
            enableSpeechEmotion = true,
        )

        // forceRefresh=true：RuleWithAi 也真正发起 AI 请求，只精修未锁定段并保留 userLocked。
        val forceGateway = seededGateway()
        val unlockedId = SpeechIdentity.segmentId(analysis.id, 0, 2, 4)
        val forceTextGateway = LockedFakeAiTextGateway {
            """{"segments":[{"segmentId":"$unlockedId","roleType":"character",
            "characterId":"c1","emotion":"angry","confidence":0.95}]}""".trimIndent()
        }
        val forceRefine = RefineSpeechWithAiUseCase(
            LockedFakeAiProfileGateway(aiPreset()),
            forceTextGateway,
            knowledge,
            forceGateway,
        )
        forceRefine(
            analysisResult = ChapterSpeechAnalysisResult(
                analysis = analysis,
                segments = forceGateway.getSegments(analysis.id),
                fromCache = true,
            ),
            paragraphs = forceParagraphs,
            mode = SpeechAnalysisMode.RuleWithAi,
            reasoningLevel = AiReasoningLevel.OFF,
            policy = policy,
            enableSpeechEmotion = true,
            forceRefresh = true,
        )
        assertEquals(1, forceTextGateway.calls)
        val saved = forceGateway.getSegments(analysis.id)
        val locked = saved.first { it.start == 0 }
        val refreshed = saved.first { it.start == 2 }
        assertTrue(locked.userLocked)
        assertEquals("旧角色", locked.characterName)
        assertEquals(SpeechEmotion.Sad.storageValue, locked.emotion)
        assertEquals(SpeechEmotion.Angry.storageValue, refreshed.emotion)
        assertEquals("c1", refreshed.characterId)
    }

    @Test
    fun `unassigned character counts as pending confirmation`() {
        fun uiSegment(
            id: String,
            roleType: SpeechRoleType,
            characterId: String?,
            characterName: String,
        ) = SpeechPreviewSegmentUi(
            id = id,
            paragraphIndex = 0,
            start = 0,
            end = 3,
            chapterPosition = 0,
            text = "台词",
            roleType = roleType,
            characterId = characterId,
            characterName = characterName,
            emotion = SpeechEmotion.Neutral.storageValue,
            source = SpeechResolutionSource.Ai,
            userLocked = false,
            voiceId = "",
            voiceName = "",
        )
        val state = ChapterSpeechPreviewUiState(
            segments = persistentListOf(
                uiSegment("seg-unassigned", SpeechRoleType.Character, null, ""),
                uiSegment("seg-assigned", SpeechRoleType.Character, "c1", "张三"),
                uiSegment("seg-unknown", SpeechRoleType.Unknown, null, ""),
            ),
        )
        assertEquals(2, state.countPending)
        assertEquals(
            listOf("seg-unassigned", "seg-unknown"),
            state.copy(filter = SpeechPreviewFilter.Pending)
                .filteredSegments()
                .map { it.id },
        )
    }

    private fun aiPreset() = AiTaskPresetConfig(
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
            defaultParams = AiGenerationParams(reasoningLevel = AiReasoningLevel.OFF),
        ),
        promptTemplate = "prompt",
        params = AiGenerationParams(temperature = 0.7f, reasoningLevel = AiReasoningLevel.OFF),
    )
}

private class LockedMemoryChapterSpeechGateway : ChapterSpeechGateway {
    private val analyses = mutableMapOf<String, ChapterSpeechAnalysis>()
    private val segmentsByAnalysis = mutableMapOf<String, List<ChapterSpeechSegment>>()
    var failSaveForResolverVersion: String? = null
    var saveMergedAttempts: Int = 0
        private set
    private val saveAttemptsByResolverVersion = mutableMapOf<String, Int>()

    fun saveAttemptsFor(resolverVersion: String): Int =
        saveAttemptsByResolverVersion[resolverVersion] ?: 0

    fun seed(analysis: ChapterSpeechAnalysis, segments: List<ChapterSpeechSegment>) {
        analyses[analysis.id] = analysis
        segmentsByAnalysis[analysis.id] = segments
    }

    fun getAnalysisById(id: String): ChapterSpeechAnalysis? = analyses[id]

    fun hasAnalysis(resolverVersion: String): Boolean =
        analyses.values.any { it.resolverVersion == resolverVersion }

    override suspend fun getAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): ChapterSpeechAnalysis? = analyses.values.firstOrNull {
        it.bookUrl == bookUrl &&
            it.chapterIndex == chapterIndex &&
            it.contentHash == contentHash &&
            it.resolverVersion == resolverVersion
    }

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) {
        analyses[analysis.id] = analysis
    }

    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ) {
        analyses[analysis.id] = analysis
        segmentsByAnalysis[analysis.id] = segments
    }

    override suspend fun saveAnalysisMerged(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
        relatedResolverVersions: List<String>,
        merge: (
            latest: List<ChapterSpeechSegment>,
            related: List<ChapterSpeechSegment>,
            incoming: List<ChapterSpeechSegment>,
        ) -> List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> {
        saveMergedAttempts++
        saveAttemptsByResolverVersion[analysis.resolverVersion] =
            (saveAttemptsByResolverVersion[analysis.resolverVersion] ?: 0) + 1
        if (analysis.resolverVersion == failSaveForResolverVersion) {
            error("simulated mirror save failure")
        }
        return super<ChapterSpeechGateway>.saveAnalysisMerged(
            analysis,
            segments,
            relatedResolverVersions,
            merge,
        )
    }

    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
        segmentsByAnalysis[analysisId].orEmpty()

    override suspend fun replaceSegments(
        analysisId: String,
        segments: List<ChapterSpeechSegment>,
    ) {
        segmentsByAnalysis[analysisId] = segments
    }

    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) = Unit
}

private class LockedFakeBookKnowledgeGateway(
    val profiles: MutableList<BookCharacterProfile> = mutableListOf(),
) : BookKnowledgeGateway {
    var upsertCount: Int = 0
        private set

    override suspend fun searchCharacterProfiles(
        bookUrl: String, query: String, limit: Int,
    ): List<BookCharacterProfile> = emptyList()

    override suspend fun getCharacterProfiles(bookUrl: String, limit: Int) = profiles.toList()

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

    override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) {
        upsertCount++
        profiles.removeAll { it.id == profile.id }
        profiles += profile
    }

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

private class LockedFakeAiTextGateway(
    private val respond: suspend (AiGenerateRequest) -> String,
) : AiTextGateway {
    var calls: Int = 0
        private set

    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> {
        calls++
        return Result.success(AiGenerateResponse(respond(request)))
    }

    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = flowOf()

    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class LockedFakeAiProfileGateway(
    private val preset: AiTaskPresetConfig?,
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
