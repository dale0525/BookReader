package io.legado.app.domain.usecase

import android.app.Application
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.repository.ChapterSpeechRepository
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysisResult
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudSplitSymbol
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenter
import io.legado.app.support.InMemoryAppDatabaseFixture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class SpeechLockProjectionTest {

    private lateinit var fixture: InMemoryAppDatabaseFixture
    private val bookUrl = "book://lock-projection"
    private val chapterIndex = 2
    private val paragraphs = listOf(
        CanonicalSpeechParagraph(0, "甲乙丙丁。戊己。", 0),
        CanonicalSpeechParagraph(1, "第二段。", 12),
    )
    private val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
    private val newPolicy: ContentSplitPolicy =
        ContentSplitPolicies.forMode(ReadAloudContentSplitMode.SmartMerge)
    private val oldPolicyVersion =
        "${RuleBasedSpeechSegmenter.VERSION}:default:1:" +
            ReadAloudSplitSymbol.sentenceEnds.sorted().joinToString("")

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

    private fun analysis(
        id: String,
        resolverVersion: String,
        contentHash: String = this.contentHash,
        status: SpeechAnalysisStatus = SpeechAnalysisStatus.Success,
    ) = ChapterSpeechAnalysis(
        id = id,
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        contentHash = contentHash,
        resolverVersion = resolverVersion,
        characterRevision = "",
        status = status,
        createdAt = 10L,
        updatedAt = 10L,
    )

    private fun segment(
        analysisId: String,
        paragraphIndex: Int,
        start: Int,
        end: Int,
        chapterPosition: Int,
        text: String,
        roleType: SpeechRoleType = SpeechRoleType.Narrator,
        characterId: String? = null,
        characterName: String = "",
        userLocked: Boolean = false,
        source: SpeechResolutionSource = SpeechResolutionSource.Rule,
        updatedAt: Long = 10L,
    ) = ChapterSpeechSegment(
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
        emotion = SpeechEmotion.Neutral.storageValue,
        confidence = 1f,
        source = source,
        userLocked = userLocked,
        createdAt = updatedAt,
        updatedAt = updatedAt,
    )

    @Test
    fun `analyze fresh policy projects old policy user lock by text range and verifies text`() = runBlocking {
        val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, oldPolicyVersion)
        val oldLock = segment(
            oldId, 0, 0, 3, 0, "甲乙丙",
            roleType = SpeechRoleType.Character,
            characterId = "c1", characterName = "甲",
            userLocked = true,
            updatedAt = 50L,
        )
        val gateway = MultiAnalysisGateway().apply {
            seed(
                analysis(oldId, oldPolicyVersion),
                listOf(
                    oldLock,
                    segment(oldId, 0, 3, 9, 3, "丁。戊己。"),
                    segment(oldId, 1, 0, 4, 12, "第二段。"),
                ),
            )
        }
        val useCase = AnalyzeChapterSpeechUseCase(gateway)

        val result = useCase(
            bookUrl, chapterIndex, paragraphs,
            resolverVersion = ruleResolverVersion(newPolicy),
            policy = newPolicy,
            now = 100L,
        )

        val projected = result.segments.single { it.userLocked }
        assertEquals("甲乙丙", projected.text)
        assertEquals("c1", projected.characterId)
        assertEquals("甲", projected.characterName)
        assertEquals(result.analysis.id, projected.analysisId)
        assertNotEquals(oldLock.id, projected.id)
        assertEquals(paragraphs.joinToString("") { it.text }, result.segments.joinToString("") { it.text })
        assertTrue(result.segments.zipWithNext().all { (a, b) ->
            a.paragraphIndex != b.paragraphIndex || a.end <= b.start
        })
    }

    @Test
    fun `analyze projects lock across different content hash when old whole paragraph splits into sentences`() =
        runBlocking {
            val oldParagraphs = listOf(CanonicalSpeechParagraph(0, "甲。乙。", 0))
            val newParagraphs = listOf(
                CanonicalSpeechParagraph(0, "甲。", 0),
                CanonicalSpeechParagraph(1, "乙。", 2),
            )
            val oldHash = SpeechIdentity.chapterContentHash(oldParagraphs)
            val newHash = SpeechIdentity.chapterContentHash(newParagraphs)
            assertNotEquals(oldHash, newHash)
            val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, oldHash, oldPolicyVersion)
            val oldLock = segment(
                oldId, 0, 0, 4, 0, "甲。乙。",
                roleType = SpeechRoleType.Character,
                characterId = "c1", characterName = "甲",
                userLocked = true,
                updatedAt = 50L,
            )
            val gateway = MultiAnalysisGateway().apply {
                seed(
                    analysis(oldId, oldPolicyVersion, contentHash = oldHash),
                    listOf(oldLock),
                )
            }
            val newVersion = ruleResolverVersion(newPolicy)

            val result = AnalyzeChapterSpeechUseCase(gateway)(
                bookUrl, chapterIndex, newParagraphs,
                resolverVersion = newVersion,
                policy = newPolicy,
                now = 100L,
            )

            assertEquals(newHash, result.analysis.contentHash)
            assertNotEquals(oldHash, result.analysis.contentHash)
            assertEquals(listOf("甲。", "乙。"), result.segments.map { it.text })
            assertTrue(result.segments.all { it.userLocked })
            assertTrue(result.segments.all { it.characterId == "c1" })
            assertTrue(result.segments.all { it.analysisId == result.analysis.id })
            assertEquals("甲。乙。", result.segments.joinToString("") { it.text })
        }

    @Test
    fun `repository transaction merges newer cross policy lock by range and returns actual db list`() =
        runBlocking {
            val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
            val oldParagraphs = listOf(CanonicalSpeechParagraph(0, "甲。乙。", 0))
            val newParagraphs = listOf(
                CanonicalSpeechParagraph(0, "甲。", 0),
                CanonicalSpeechParagraph(1, "乙。", 2),
            )
            val oldHash = SpeechIdentity.chapterContentHash(oldParagraphs)
            val newHash = SpeechIdentity.chapterContentHash(newParagraphs)
            val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, oldHash, oldPolicyVersion)
            val oldLock = segment(
                oldId, 0, 0, 4, 0, "甲。乙。",
                roleType = SpeechRoleType.Character,
                characterId = "old", characterName = "旧",
                userLocked = true,
                updatedAt = 50L,
            )
            repo.saveAnalysis(
                analysis(oldId, oldPolicyVersion, contentHash = oldHash),
                listOf(oldLock),
            )
            val newVersion = ruleResolverVersion(newPolicy)
            val newId = SpeechIdentity.analysisId(bookUrl, chapterIndex, newHash, newVersion)
            val newLock = segment(
                newId, 0, 0, 2, 0, "甲。",
                roleType = SpeechRoleType.Character,
                characterId = "new", characterName = "新",
                userLocked = true,
                updatedAt = 100L,
            )
            val unlockedTail = segment(
                newId, 1, 0, 2, 2, "乙。",
                updatedAt = 100L,
            )

            val saved = repo.saveAnalysisWithLockMerge(
                analysis(newId, newVersion, contentHash = newHash),
                listOf(newLock, unlockedTail),
            )
            val stored = repo.getSegments(newId)

            assertEquals(saved.map { it.id }, stored.map { it.id })
            assertEquals(saved.map { it.text }, stored.map { it.text })
            assertEquals(listOf("甲。", "乙。"), saved.map { it.text })
            assertEquals("new", saved.first().characterId)
            assertTrue(saved.first().userLocked)
            assertEquals("old", saved.last().characterId)
            assertTrue(saved.last().userLocked)
            assertTrue(saved.all { it.analysisId == newId })
            assertEquals("甲。乙。", saved.joinToString("") { it.text })
            assertTrue(saved.zipWithNext().all { (a, b) ->
                a.paragraphIndex != b.paragraphIndex || a.end <= b.start
            })
        }

    @Test
    fun `resolve local speakers returns merged saved list when another entry locks during write`() =
        runBlocking {
            val repo = ChapterSpeechRepository(fixture.database.chapterSpeechDao)
            val resolveParagraphs = listOf(CanonicalSpeechParagraph(0, "甲。乙。", 0))
            val resolveHash = SpeechIdentity.chapterContentHash(resolveParagraphs)
            val targetId = SpeechIdentity.analysisId(bookUrl, chapterIndex, resolveHash, "resolve-v1")
            val targetAnalysis = analysis(targetId, "resolve-v1", contentHash = resolveHash)
                .copy(characterRevision = "stale-revision")
            val oldSegments = listOf(
                segment(targetId, 0, 0, 2, 0, "甲。"),
                segment(targetId, 0, 2, 4, 2, "乙。"),
            )
            val otherId = SpeechIdentity.analysisId(bookUrl, chapterIndex, resolveHash, "other-entry")
            val newLock = segment(
                otherId, 0, 0, 2, 0, "甲。",
                roleType = SpeechRoleType.Character,
                characterId = "c1", characterName = "甲",
                userLocked = true,
                updatedAt = 200L,
            )
            val racingGateway = object : ChapterSpeechGateway by repo {
                override suspend fun saveAnalysisWithLockMerge(
                    analysis: ChapterSpeechAnalysis,
                    segments: List<ChapterSpeechSegment>,
                ): List<ChapterSpeechSegment> {
                    // 模拟解析写库期间另一入口写入新锁，保存事务需合并并返回新锁。
                    repo.saveAnalysis(
                        analysis(otherId, "other-entry", contentHash = resolveHash),
                        listOf(newLock),
                    )
                    return repo.saveAnalysisWithLockMerge(analysis, segments)
                }
            }

            val result = ResolveLocalSpeakersUseCase(
                bookKnowledgeGateway = EmptyKnowledgeGateway(),
                chapterSpeechGateway = racingGateway,
            )(
                analysisResult = ChapterSpeechAnalysisResult(
                    analysis = targetAnalysis,
                    segments = oldSegments,
                    fromCache = false,
                ),
                paragraphs = resolveParagraphs,
                now = 300L,
                prefetchedProfiles = emptyList(),
            )

            val stored = repo.getSegments(targetId)
            assertEquals(stored.map { it.id }, result.segments.map { it.id })
            assertEquals(stored.map { it.text }, result.segments.map { it.text })
            val locked = result.segments.single { it.userLocked }
            assertEquals("甲。", locked.text)
            assertEquals("c1", locked.characterId)
            assertEquals("甲", locked.characterName)
            assertEquals("甲。乙。", result.segments.joinToString("") { it.text })
            assertTrue(result.segments.all { it.analysisId == targetId })
            assertFalse(result.fromCache)
        }

    @Test
    fun `analyze cache hit projects old lock and ignores lock whose text changed`() = runBlocking {
        val newVersion = ruleResolverVersion(newPolicy)
        val newId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, newVersion)
        val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, oldPolicyVersion)
        val gateway = MultiAnalysisGateway().apply {
            seed(
                analysis(oldId, oldPolicyVersion),
                listOf(
                    segment(oldId, 0, 0, 3, 0, "甲乙丙", userLocked = true),
                    segment(oldId, 0, 3, 9, 3, "丁。戊己。"),
                    segment(oldId, 1, 0, 4, 12, "第二段。"),
                ),
            )
            seed(
                analysis(newId, newVersion),
                listOf(
                    segment(newId, 0, 0, 5, 0, "甲乙丙丁。"),
                    segment(newId, 0, 5, 8, 5, "戊己。"),
                    segment(newId, 1, 0, 4, 12, "第二段。"),
                ),
            )
        }

        val result = AnalyzeChapterSpeechUseCase(gateway)(
            bookUrl, chapterIndex, paragraphs,
            resolverVersion = newVersion,
            policy = newPolicy,
            now = 100L,
        )

        assertTrue(result.fromCache)
        assertEquals("甲乙丙", result.segments.single { it.userLocked }.text)
        assertEquals(paragraphs.joinToString("") { it.text }, result.segments.joinToString("") { it.text })

        // 文本校验失败：旧锁文本与当前段落区间不一致时不投影
        val mismatchGateway = MultiAnalysisGateway().apply {
            seed(
                analysis(oldId, oldPolicyVersion),
                listOf(
                    segment(oldId, 0, 0, 3, 0, "错文本", userLocked = true),
                    segment(oldId, 0, 3, 9, 3, "丁。戊己。"),
                    segment(oldId, 1, 0, 4, 12, "第二段。"),
                ),
            )
            seed(
                analysis(newId, newVersion),
                listOf(
                    segment(newId, 0, 0, 5, 0, "甲乙丙丁。"),
                    segment(newId, 0, 5, 8, 5, "戊己。"),
                    segment(newId, 1, 0, 4, 12, "第二段。"),
                ),
            )
        }
        val mismatch = AnalyzeChapterSpeechUseCase(mismatchGateway)(
            bookUrl, chapterIndex, paragraphs,
            resolverVersion = newVersion,
            policy = newPolicy,
            now = 100L,
        )
        assertFalse(mismatch.segments.any { it.userLocked })
    }

    @Test
    fun `save locked segment preserves old policy lock and projects both onto new rule analysis`() = runBlocking {
        val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, oldPolicyVersion)
        val gateway = MultiAnalysisGateway().apply {
            seed(
                analysis(oldId, oldPolicyVersion),
                listOf(
                    segment(oldId, 0, 0, 3, 0, "甲乙丙", userLocked = true, updatedAt = 50L),
                    segment(oldId, 0, 3, 9, 3, "丁。戊己。"),
                    segment(oldId, 1, 0, 4, 12, "第二段。"),
                ),
            )
        }
        val save = SaveLockedSpeechSegmentUseCase(
            chapterSpeechGateway = gateway,
            analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(gateway),
            bookKnowledgeGateway = EmptyKnowledgeGateway(),
        )

        val result = save(
            SaveLockedSpeechSegmentUseCase.Request(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphs = paragraphs,
                policy = newPolicy,
                edit = SaveLockedSpeechSegmentUseCase.LockEdit(
                    paragraphIndex = 1,
                    start = 0,
                    end = 3,
                    roleType = SpeechRoleType.Character,
                    characterId = "c2",
                    characterName = "乙",
                ),
                now = 200L,
            )
        )

        val saved = gateway.getSegments(result.ruleAnalysis.id)
        val locks = saved.filter { it.userLocked }
        assertEquals(2, locks.size)
        assertEquals(setOf("甲乙丙", "第二段"), locks.map { it.text }.toSet())
        assertEquals(
            paragraphs.joinToString("") { it.text },
            saved.joinToString("") { it.text },
        )
        assertTrue(saved.zipWithNext().all { (a, b) ->
            a.paragraphIndex != b.paragraphIndex || a.end <= b.start
        })
    }

    private class MultiAnalysisGateway : ChapterSpeechGateway {
        private val analyses = LinkedHashMap<String, ChapterSpeechAnalysis>()
        private val segments = HashMap<String, List<ChapterSpeechSegment>>()

        fun seed(analysis: ChapterSpeechAnalysis, segments: List<ChapterSpeechSegment>) {
            analyses[analysis.resolverVersion] = analysis
            this.segments[analysis.id] = segments
        }

        override suspend fun getAnalysis(
            bookUrl: String,
            chapterIndex: Int,
            contentHash: String,
            resolverVersion: String,
        ): ChapterSpeechAnalysis? = analyses[resolverVersion]?.takeIf {
            it.bookUrl == bookUrl && it.chapterIndex == chapterIndex && it.contentHash == contentHash
        }

        override suspend fun getAnalysesForChapter(
            bookUrl: String,
            chapterIndex: Int,
            contentHash: String,
        ): List<ChapterSpeechAnalysis> = analyses.values.filter {
            it.bookUrl == bookUrl && it.chapterIndex == chapterIndex && it.contentHash == contentHash
        }

        override suspend fun getUserLockedSegmentsForChapter(
            bookUrl: String,
            chapterIndex: Int,
        ): List<ChapterSpeechSegment> = analyses.values
            .filter { it.bookUrl == bookUrl && it.chapterIndex == chapterIndex }
            .flatMap { segments[it.id].orEmpty() }
            .filter { it.userLocked }

        override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) {
            analyses[analysis.resolverVersion] = analysis
        }

        override suspend fun saveAnalysis(
            analysis: ChapterSpeechAnalysis,
            segments: List<ChapterSpeechSegment>,
        ) {
            analyses[analysis.resolverVersion] = analysis
            this.segments[analysis.id] = segments
        }

        override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
            segments[analysisId].orEmpty()

        override suspend fun replaceSegments(
            analysisId: String,
            segments: List<ChapterSpeechSegment>,
        ) {
            this.segments[analysisId] = segments
        }

        override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) {
            analyses.clear()
            segments.clear()
        }
    }

    private class EmptyKnowledgeGateway : BookKnowledgeGateway {
        override suspend fun searchCharacterProfiles(bookUrl: String, query: String, limit: Int) = emptyList<BookCharacterProfile>()
        override suspend fun getCharacterProfiles(bookUrl: String, limit: Int) = emptyList<BookCharacterProfile>()
        override suspend fun getCharacterProfile(bookUrl: String, idOrName: String): BookCharacterProfile? = null
        override suspend fun getCharacterEvents(bookUrl: String, characterId: String?, maxChapterIndex: Int?, limit: Int) = emptyList<io.legado.app.data.entities.BookCharacterEvent>()
        override suspend fun getCharacterRelations(bookUrl: String, characterId: String, limit: Int) = emptyList<io.legado.app.data.entities.BookCharacterRelation>()
        override suspend fun getBookCharacterRelations(bookUrl: String, limit: Int) = emptyList<io.legado.app.data.entities.BookCharacterRelation>()
        override suspend fun searchKnowledgeEntries(bookUrl: String, query: String, type: String?, chapterIndex: Int?, limit: Int) = emptyList<io.legado.app.data.entities.BookKnowledgeEntry>()
        override suspend fun getOutlineNodes(bookUrl: String, chapterIndex: Int?, nodeType: String?, limit: Int) = emptyList<io.legado.app.data.entities.BookOutlineNode>()
        override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) = Unit
        override suspend fun upsertCharacterEvent(event: io.legado.app.data.entities.BookCharacterEvent) = Unit
        override suspend fun upsertCharacterRelation(relation: io.legado.app.data.entities.BookCharacterRelation) = Unit
        override suspend fun upsertKnowledgeEntry(entry: io.legado.app.data.entities.BookKnowledgeEntry) = Unit
        override suspend fun upsertOutlineNode(entry: io.legado.app.data.entities.BookOutlineNode) = Unit
        override suspend fun deleteCharacterProfile(bookUrl: String, characterId: String, deleteRelations: Boolean, deleteEvents: Boolean) = Unit
        override suspend fun deleteCharacterRelation(relationId: String) = Unit
        override suspend fun deleteKnowledgeEntry(entryId: String) = Unit
    }
}
