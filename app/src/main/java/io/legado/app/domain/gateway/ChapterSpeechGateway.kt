package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment

interface ChapterSpeechGateway {
    suspend fun getAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): ChapterSpeechAnalysis?

    /**
     * 同章节同正文内容哈希的所有分析行（含历史 policy / AI resolverVersion）。
     * 返回 null 表示实现方不支持批量查询，调用方按兼容 policy 版本逐个探测。
     */
    suspend fun getAnalysesForChapter(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
    ): List<ChapterSpeechAnalysis>? = null

    suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis)
    suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    )

    /**
     * 原子合并保存（跨 resolverVersion）：
     * 事务内读取当前分析最新片段与 [relatedResolverVersions] 对应分析片段，交给 [merge]
     * 按正文范围保留锁/队列后，再整表替换并返回事务内最终合并结果。
     */
    suspend fun saveAnalysisMerged(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
        relatedResolverVersions: List<String>,
        merge: (
            latest: List<ChapterSpeechSegment>,
            related: List<ChapterSpeechSegment>,
            incoming: List<ChapterSpeechSegment>,
        ) -> List<ChapterSpeechSegment>,
    ): List<ChapterSpeechSegment> {
        val latest = getSegments(analysis.id)
        val related = relatedResolverVersions
            .distinct()
            .filter { it != analysis.resolverVersion }
            .flatMap { version ->
                getAnalysis(analysis.bookUrl, analysis.chapterIndex, analysis.contentHash, version)
                    ?.let { getSegments(it.id) }
                    .orEmpty()
            }
        val merged = merge(latest, related, segments)
        saveAnalysis(analysis, merged)
        return merged
    }

    suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment>
    suspend fun replaceSegments(analysisId: String, segments: List<ChapterSpeechSegment>)
    suspend fun deleteChapter(bookUrl: String, chapterIndex: Int)
}
