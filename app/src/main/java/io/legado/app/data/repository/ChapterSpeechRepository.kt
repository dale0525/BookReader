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

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) =
        withContext(Dispatchers.IO) {
            dao.upsertAnalysis(analysis.toEntity())
        }

    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ) = withContext(Dispatchers.IO) {
        require(segments.all { it.analysisId == analysis.id }) {
            "All speech segments must belong to analysis ${analysis.id}"
        }
        // 在不改 ChapterSpeechDao 接口的前提下，用同一 Room 事务先重读最新片段再合并写回：
        // 请求期间用户新加的 userLocked=true 片段绝不会被整表替换丢掉或覆盖。
        appDb.withTransaction {
            val current = dao.getSegments(analysis.id)
                .map(ChapterSpeechSegmentEntity::toDomain)
            val incomingById = segments.associateBy { it.id }
            val merged = ArrayList<ChapterSpeechSegment>()
            for (segment in segments) {
                val existing = current.firstOrNull { it.id == segment.id }
                merged += if (existing?.userLocked == true) existing else segment
            }
            val mergedIds = merged.mapTo(HashSet()) { it.id }
            for (existing in current) {
                if (existing.id in mergedIds) continue
                // 最新事务里被锁定的片段必须保留，不能被替换删除
                if (existing.userLocked) merged += existing
            }
            dao.upsertAnalysis(analysis.toEntity())
            dao.replaceSegments(analysis.id, merged.map(ChapterSpeechSegment::toEntity))
        }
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
            val merged = merge(latest, related, segments)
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
