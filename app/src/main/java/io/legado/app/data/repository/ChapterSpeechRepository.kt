package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.appDb
import io.legado.app.data.dao.ChapterSpeechDao
import io.legado.app.data.entities.ChapterSpeechAnalysisEntity
import io.legado.app.data.entities.ChapterSpeechSegmentEntity
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.usecase.paragraphsFromSegments
import io.legado.app.domain.usecase.projectUserLocksOnto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ChapterSpeechRepository(
    private val dao: ChapterSpeechDao,
) : ChapterSpeechGateway {

    override suspend fun getAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): ChapterSpeechAnalysis? = withContext(Dispatchers.IO) {
        dao.getAnalysis(bookUrl, chapterIndex, contentHash, resolverVersion)?.toDomain()
    }

    override suspend fun getAnalysesForChapter(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
    ): List<ChapterSpeechAnalysis> = withContext(Dispatchers.IO) {
        dao.getAnalyses(bookUrl, chapterIndex, contentHash).map { it.toDomain() }
    }

    override suspend fun getUserLockedSegmentsForChapter(
        bookUrl: String,
        chapterIndex: Int,
    ): List<ChapterSpeechSegment> = withContext(Dispatchers.IO) {
        dao.getUserLockedSegments(bookUrl, chapterIndex).map(ChapterSpeechSegmentEntity::toDomain)
    }

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) =
        withContext(Dispatchers.IO) {
            dao.upsertAnalysis(analysis.toEntity())
        }

    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ) = withContext(Dispatchers.IO) {
        saveAnalysisWithLockMergeInternal(analysis, segments)
        Unit
    }

    override suspend fun saveAnalysisWithLockMerge(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> = withContext(Dispatchers.IO) {
        saveAnalysisWithLockMergeInternal(analysis, segments)
    }

    /**
     * 在同一 Room 事务内按绝对正文范围 + updatedAt/createdAt 重算整章 userLocked 锁：
     * - 事务内重查该章所有分析行的 userLocked 段（不限 contentHash），与待写入锁一起投影；
     * - 冲突时新者胜出，旧锁被裁切/覆盖，最终无重叠；
     * - 返回实际写入数据库的最终列表，调用方不得再使用事务前的旧列表。
     */
    private suspend fun saveAnalysisWithLockMergeInternal(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> {
        require(segments.all { it.analysisId == analysis.id }) {
            "All speech segments must belong to analysis ${analysis.id}"
        }
        return appDb.withTransaction {
            val chapterLocks = dao.getUserLockedSegments(analysis.bookUrl, analysis.chapterIndex)
                .map(ChapterSpeechSegmentEntity::toDomain)
            val merged = mergeChapterLocks(analysis, segments, chapterLocks)
            require(merged.all { it.analysisId == analysis.id }) {
                "Merged speech segments must belong to analysis ${analysis.id}"
            }
            dao.upsertAnalysis(analysis.toEntity())
            dao.replaceSegments(analysis.id, merged.map(ChapterSpeechSegment::toEntity))
            merged
        }
    }

    /**
     * 在当前待写入片段上重算整章锁：既有 DB 锁（含跨 contentHash）与待写入锁一起按绝对区间
     * 投影，冲突时 updatedAt/createdAt 新者胜出。段落不连续时无法可靠校验原文，保守跳过。
     */
    private fun mergeChapterLocks(
        analysis: ChapterSpeechAnalysis,
        baseSegments: List<ChapterSpeechSegment>,
        chapterLocks: List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> {
        val candidateLocks = chapterLocks + baseSegments.filter { it.userLocked }
        if (candidateLocks.isEmpty()) return baseSegments
        val paragraphs = paragraphsFromSegments(baseSegments)
        val expectedParagraphs = baseSegments.map { it.paragraphIndex }.distinct().size
        if (paragraphs.isEmpty() || paragraphs.size < expectedParagraphs) return baseSegments
        return projectUserLocksOnto(
            baseSegments = baseSegments,
            locks = candidateLocks,
            analysisId = analysis.id,
            paragraphs = paragraphs,
        )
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
    ): List<ChapterSpeechSegment> = withContext(Dispatchers.IO) {
        require(segments.all { it.analysisId == analysis.id }) {
            "All speech segments must belong to analysis ${analysis.id}"
        }
        appDb.withTransaction {
            val latest = dao.getSegments(analysis.id)
                .map(ChapterSpeechSegmentEntity::toDomain)
            val related = relatedResolverVersions
                .distinct()
                .filter { it != analysis.resolverVersion }
                .flatMap { version ->
                    dao.getAnalysis(
                        analysis.bookUrl, analysis.chapterIndex, analysis.contentHash, version,
                    )?.let { other ->
                        dao.getSegments(other.id).map(ChapterSpeechSegmentEntity::toDomain)
                    }.orEmpty()
                }
            val customMerged = merge(latest, related, segments)
            val chapterLocks = dao.getUserLockedSegments(analysis.bookUrl, analysis.chapterIndex)
                .map(ChapterSpeechSegmentEntity::toDomain)
            val merged = mergeChapterLocks(analysis, customMerged, chapterLocks)
            require(merged.all { it.analysisId == analysis.id }) {
                "Merged speech segments must belong to analysis ${analysis.id}"
            }
            dao.upsertAnalysis(analysis.toEntity())
            dao.replaceSegments(analysis.id, merged.map(ChapterSpeechSegment::toEntity))
            merged
        }
    }

    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
        withContext(Dispatchers.IO) {
            dao.getSegments(analysisId).map(ChapterSpeechSegmentEntity::toDomain)
        }

    override suspend fun replaceSegments(
        analysisId: String,
        segments: List<ChapterSpeechSegment>,
    ) = withContext(Dispatchers.IO) {
        require(segments.all { it.analysisId == analysisId }) {
            "All speech segments must belong to analysis $analysisId"
        }
        dao.replaceSegments(analysisId, segments.map(ChapterSpeechSegment::toEntity))
    }

    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) =
        withContext(Dispatchers.IO) {
            dao.deleteChapter(bookUrl, chapterIndex)
        }
}

private fun ChapterSpeechAnalysisEntity.toDomain() = ChapterSpeechAnalysis(
    id = id,
    bookUrl = bookUrl,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    resolverVersion = resolverVersion,
    characterRevision = characterRevision,
    status = SpeechAnalysisStatus.fromStorage(status),
    analysisKind = analysisKind,
    aiCompletedAt = aiCompletedAt,
    error = error,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun ChapterSpeechAnalysis.toEntity() = ChapterSpeechAnalysisEntity(
    id = id,
    bookUrl = bookUrl,
    chapterIndex = chapterIndex,
    contentHash = contentHash,
    resolverVersion = resolverVersion,
    characterRevision = characterRevision,
    status = status.storageValue,
    analysisKind = analysisKind,
    aiCompletedAt = aiCompletedAt,
    error = error,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun ChapterSpeechSegmentEntity.toDomain() = ChapterSpeechSegment(
    id = id,
    analysisId = analysisId,
    bookUrl = bookUrl,
    chapterIndex = chapterIndex,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    chapterPosition = chapterPosition,
    text = text,
    roleType = SpeechRoleType.fromStorage(roleType),
    characterId = characterId,
    characterName = characterName,
    emotion = emotion,
    confidence = confidence,
    source = SpeechResolutionSource.fromStorage(source),
    userLocked = userLocked,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun ChapterSpeechSegment.toEntity() = ChapterSpeechSegmentEntity(
    id = id,
    analysisId = analysisId,
    bookUrl = bookUrl,
    chapterIndex = chapterIndex,
    paragraphIndex = paragraphIndex,
    start = start,
    end = end,
    chapterPosition = chapterPosition,
    text = text,
    roleType = roleType.storageValue,
    characterId = characterId,
    characterName = characterName,
    emotion = emotion,
    confidence = confidence,
    source = source.storageValue,
    userLocked = userLocked,
    createdAt = createdAt,
    updatedAt = updatedAt,
)
