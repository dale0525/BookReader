package io.legado.app.domain.usecase

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechLockProjectionTest {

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

    private fun analysis(id: String, resolverVersion: String, status: SpeechAnalysisStatus = SpeechAnalysisStatus.Success) =
        ChapterSpeechAnalysis(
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
    fun `analyze probes compatible old resolver versions when batch query unavailable`() = runBlocking {
        val oldId = SpeechIdentity.analysisId(bookUrl, chapterIndex, contentHash, oldPolicyVersion)
        val gateway = MultiAnalysisGateway(supportBatch = false).apply {
            seed(
                analysis(oldId, oldPolicyVersion),
                listOf(
                    segment(oldId, 0, 0, 3, 0, "甲乙丙", userLocked = true),
                    segment(oldId, 0, 3, 9, 3, "丁。戊己。"),
                    segment(oldId, 1, 0, 4, 12, "第二段。"),
                ),
            )
        }

        val result = AnalyzeChapterSpeechUseCase(gateway)(
            bookUrl, chapterIndex, paragraphs,
            resolverVersion = ruleResolverVersion(newPolicy),
            policy = newPolicy,
            now = 100L,
        )

        assertEquals("甲乙丙", result.segments.single { it.userLocked }.text)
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

    private class MultiAnalysisGateway(private val supportBatch: Boolean = true) : ChapterSpeechGateway {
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
        ): List<ChapterSpeechAnalysis>? = if (!supportBatch) {
            null
        } else {
            analyses.values.filter {
                it.bookUrl == bookUrl && it.chapterIndex == chapterIndex && it.contentHash == contentHash
            }
        }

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
        override suspend fun upsertOutlineNode(node: io.legado.app.data.entities.BookOutlineNode) = Unit
        override suspend fun deleteCharacterProfile(bookUrl: String, characterId: String, deleteRelations: Boolean, deleteEvents: Boolean) = Unit
        override suspend fun deleteCharacterRelation(relationId: String) = Unit
        override suspend fun deleteKnowledgeEntry(entryId: String) = Unit
    }
}
