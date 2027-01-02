package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysisResult
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenter

class AnalyzeChapterSpeechUseCase(
    private val chapterSpeechGateway: ChapterSpeechGateway,
) {

    suspend operator fun invoke(
        bookUrl: String,
        chapterIndex: Int,
        paragraphs: List<CanonicalSpeechParagraph>,
        resolverVersion: String = RuleBasedSpeechSegmenter.VERSION,
        policy: ContentSplitPolicy,
        now: Long = System.currentTimeMillis(),
    ): ChapterSpeechAnalysisResult {
        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val cached = chapterSpeechGateway.getAnalysis(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
        )
        if (
            cached != null &&
            cached.status in setOf(SpeechAnalysisStatus.Success, SpeechAnalysisStatus.Partial)
        ) {
            val cachedSegments = chapterSpeechGateway.getSegments(cached.id)
            val locks = chapterSpeechGateway.loadProjectableUserLocks(
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                contentHash = contentHash,
                paragraphs = paragraphs,
                policy = policy,
            )
            val projected = projectUserLocksOnto(
                baseSegments = cachedSegments,
                locks = locks,
                analysisId = cached.id,
                paragraphs = paragraphs,
            )
            if (projected != cachedSegments) {
                val updated = cached.copy(
                    status = statusOf(projected),
                    updatedAt = now,
                )
                val savedSegments = chapterSpeechGateway.saveAnalysisWithLockMerge(updated, projected)
                return ChapterSpeechAnalysisResult(
                    analysis = updated,
                    segments = savedSegments,
                    fromCache = true,
                )
            }
            return ChapterSpeechAnalysisResult(
                analysis = cached,
                segments = cachedSegments,
                fromCache = true,
            )
        }

        val analysisId = SpeechIdentity.analysisId(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
        )
        val drafts = RuleBasedSpeechSegmenter.segment(paragraphs, policy)
        val baseSegments = drafts.map { draft ->
            ChapterSpeechSegment(
                id = SpeechIdentity.segmentId(
                    analysisId = analysisId,
                    paragraphIndex = draft.paragraphIndex,
                    start = draft.start,
                    end = draft.end,
                ),
                analysisId = analysisId,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphIndex = draft.paragraphIndex,
                start = draft.start,
                end = draft.end,
                chapterPosition = draft.chapterPosition,
                text = draft.text,
                roleType = draft.roleType,
                emotion = draft.emotion,
                confidence = draft.confidence,
                source = draft.source,
                createdAt = now,
                updatedAt = now,
            )
        }
        val locks = chapterSpeechGateway.loadProjectableUserLocks(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            paragraphs = paragraphs,
            policy = policy,
        )
        val segments = projectUserLocksOnto(
            baseSegments = baseSegments,
            locks = locks,
            analysisId = analysisId,
            paragraphs = paragraphs,
        )
        val analysis = ChapterSpeechAnalysis(
            id = analysisId,
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
            characterRevision = "",
            status = statusOf(segments),
            analysisKind = "rule",
            aiCompletedAt = null,
            createdAt = cached?.createdAt ?: now,
            updatedAt = now,
        )
        val savedSegments = chapterSpeechGateway.saveAnalysisWithLockMerge(analysis, segments)
        return ChapterSpeechAnalysisResult(analysis, savedSegments, fromCache = false)
    }

    private fun statusOf(segments: List<ChapterSpeechSegment>): SpeechAnalysisStatus =
        if (segments.any { it.roleType.requiresSpeakerResolution }) {
            SpeechAnalysisStatus.Partial
        } else {
            SpeechAnalysisStatus.Success
        }

    private val SpeechRoleType.requiresSpeakerResolution: Boolean
        get() = this == SpeechRoleType.Character || this == SpeechRoleType.Thought
}
