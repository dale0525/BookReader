package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechIdentity

/**
 * 读取当前章节所有可投影的 userLocked 段。
 *
 * 生产仓储通过按章 DAO 查询一次性返回所有 contentHash/resolverVersion 的锁定段；
 * 简化测试网关未实现该接口时，只回退到当前 contentHash 的批量分析查询，不再按兼容
 * resolverVersion 逐个猜测探测（旧划分方式 contentHash 不同，必须走按章查询）。
 */
@Suppress("UNUSED_PARAMETER")
internal suspend fun ChapterSpeechGateway.loadProjectableUserLocks(
    bookUrl: String,
    chapterIndex: Int,
    contentHash: String,
    paragraphs: List<CanonicalSpeechParagraph>,
    policy: ContentSplitPolicy,
): List<ChapterSpeechSegment> {
    getUserLockedSegmentsForChapter(bookUrl, chapterIndex)?.let { locks ->
        return locks.filter { it.userLocked }
    }
    val seen = HashSet<String>()
    val result = ArrayList<ChapterSpeechSegment>()
    getAnalysesForChapter(bookUrl, chapterIndex, contentHash).orEmpty().forEach { analysis ->
        if (!seen.add(analysis.id)) return@forEach
        getSegments(analysis.id).forEach { segment ->
            if (segment.userLocked) result += segment
        }
    }
    return result
}

/**
 * 把 userLocked 段按绝对正文区间 [chapterStart, chapterEnd) 投影到当前 [baseSegments]。
 *
 * - 旧锁的 `chapterPosition` 是绝对坐标，不依赖旧 `paragraphIndex/start/end`；
 * - 先用当前段落索引校验原文（区间必须连续覆盖且与锁文本完全一致）；
 * - 按当前段落交集切出锁片段；多锁冲突按 `updatedAt` / `createdAt` 新者胜出；
 * - 最终所有段重新挂到当前 [analysisId]，无重叠、不丢字。
 */
internal fun projectUserLocksOnto(
    baseSegments: List<ChapterSpeechSegment>,
    locks: List<ChapterSpeechSegment>,
    analysisId: String,
    paragraphs: List<CanonicalSpeechParagraph>,
): List<ChapterSpeechSegment> {
    if (locks.isEmpty()) return baseSegments
    val layout = ChapterTextLayout(paragraphs)
    val pieces = ArrayList<ChapterSpeechSegment>()
    for (lock in locks) {
        pieces += layout.projectLock(lock)
    }
    if (pieces.isEmpty()) return baseSegments
    val acceptedByParagraph = resolveProjectedLockConflicts(pieces, analysisId)
    if (acceptedByParagraph.isEmpty()) return baseSegments
    return applyAcceptedLocks(baseSegments, acceptedByParagraph, analysisId)
}

/**
 * 从当前分析片段重建段落布局（每段必须按 start 连续覆盖整段）。
 * 仓储事务内用它从待写入片段还原当前正文索引，以便按绝对区间校验跨 contentHash 锁。
 */
internal fun paragraphsFromSegments(segments: List<ChapterSpeechSegment>): List<CanonicalSpeechParagraph> {
    if (segments.isEmpty()) return emptyList()
    return segments.groupBy(ChapterSpeechSegment::paragraphIndex).mapNotNull { (index, group) ->
        val sorted = group.sortedWith(compareBy({ it.start }, { it.end }, { it.chapterPosition }))
        val first = sorted.firstOrNull() ?: return@mapNotNull null
        val paragraphStart = first.chapterPosition - first.start
        val text = StringBuilder()
        var cursor = 0
        for (segment in sorted) {
            if (segment.start != cursor) return@mapNotNull null
            text.append(segment.text)
            cursor = segment.end
        }
        CanonicalSpeechParagraph(index, text.toString(), paragraphStart)
    }
}

private class ChapterTextLayout(paragraphs: List<CanonicalSpeechParagraph>) {
    private val sorted = paragraphs
        .filter { it.text.isNotEmpty() }
        .sortedWith(compareBy({ it.chapterPosition }, { it.index }))
    private val starts = IntArray(sorted.size) { sorted[it].chapterPosition }

    private fun lastParagraphAtOrBefore(position: Int): Int {
        var low = 0
        var high = starts.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= position) low = mid + 1 else high = mid
        }
        return low - 1
    }

    private fun textInAbsoluteRange(start: Int, end: Int): String? {
        if (start < 0 || end <= start) return null
        var index = lastParagraphAtOrBefore(start)
        if (index < 0) return null
        val builder = StringBuilder(end - start)
        var cursor = start
        while (cursor < end) {
            if (index >= sorted.size) return null
            val paragraph = sorted[index]
            val paragraphStart = paragraph.chapterPosition
            val paragraphEnd = paragraphStart + paragraph.text.length
            if (cursor < paragraphStart) return null
            if (cursor >= paragraphEnd) {
                index++
                continue
            }
            val takeEnd = minOf(end, paragraphEnd)
            builder.append(
                paragraph.text,
                cursor - paragraphStart,
                takeEnd - paragraphStart,
            )
            cursor = takeEnd
            index++
        }
        return if (cursor == end) builder.toString() else null
    }

    fun projectLock(lock: ChapterSpeechSegment): List<ChapterSpeechSegment> {
        if (lock.text.isEmpty()) return emptyList()
        val absStart = lock.chapterPosition
        val absEnd = absStart + lock.text.length
        if (absStart < 0 || absEnd <= absStart) return emptyList()
        if (textInAbsoluteRange(absStart, absEnd) != lock.text) return emptyList()
        val result = ArrayList<ChapterSpeechSegment>(2)
        var index = lastParagraphAtOrBefore(absStart)
        if (index < 0) index = 0
        while (index < sorted.size) {
            val paragraph = sorted[index]
            val paragraphStart = paragraph.chapterPosition
            val paragraphEnd = paragraphStart + paragraph.text.length
            if (paragraphStart >= absEnd) break
            if (paragraphEnd > absStart) {
                val overlapStart = maxOf(absStart, paragraphStart)
                val overlapEnd = minOf(absEnd, paragraphEnd)
                if (overlapEnd > overlapStart) {
                    val localStart = overlapStart - paragraphStart
                    val localEnd = overlapEnd - paragraphStart
                    result += lock.copy(
                        paragraphIndex = paragraph.index,
                        start = localStart,
                        end = localEnd,
                        chapterPosition = overlapStart,
                        text = paragraph.text.substring(localStart, localEnd),
                    )
                }
            }
            index++
        }
        return result
    }
}

private fun resolveProjectedLockConflicts(
    pieces: List<ChapterSpeechSegment>,
    analysisId: String,
): Map<Int, List<ChapterSpeechSegment>> {
    val acceptedByParagraph = HashMap<Int, MutableList<ChapterSpeechSegment>>()
    val ordered = pieces.sortedWith(
        compareByDescending<ChapterSpeechSegment> { it.updatedAt }
            .thenByDescending { it.createdAt }
            .thenByDescending { it.analysisId == analysisId }
            .thenBy { it.id },
    )
    for (piece in ordered) {
        val accepted = acceptedByParagraph.getOrPut(piece.paragraphIndex) { ArrayList() }
        val remaining = subtractAcceptedRanges(piece, accepted, analysisId)
        for (part in remaining) {
            insertSortedByStart(accepted, part)
        }
    }
    return acceptedByParagraph
}

private fun subtractAcceptedRanges(
    piece: ChapterSpeechSegment,
    accepted: List<ChapterSpeechSegment>,
    analysisId: String,
): List<ChapterSpeechSegment> {
    if (accepted.isEmpty()) return listOf(rekey(piece, analysisId))
    var low = 0
    var high = accepted.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (accepted[mid].end <= piece.start) low = mid + 1 else high = mid
    }
    val result = ArrayList<ChapterSpeechSegment>(2)
    var cursor = piece.start
    var index = low
    while (index < accepted.size && accepted[index].start < piece.end) {
        val cut = accepted[index]
        if (cut.start > cursor) {
            result += slice(piece, cursor, minOf(cut.start, piece.end), analysisId)
        }
        cursor = maxOf(cursor, cut.end)
        if (cursor >= piece.end) break
        index++
    }
    if (cursor < piece.end) {
        result += slice(piece, cursor, piece.end, analysisId)
    }
    return result
}

private fun insertSortedByStart(
    accepted: MutableList<ChapterSpeechSegment>,
    segment: ChapterSpeechSegment,
) {
    var low = 0
    var high = accepted.size
    while (low < high) {
        val mid = (low + high) ushr 1
        if (accepted[mid].start <= segment.start) low = mid + 1 else high = mid
    }
    accepted.add(low, segment)
}

private fun applyAcceptedLocks(
    baseSegments: List<ChapterSpeechSegment>,
    acceptedByParagraph: Map<Int, List<ChapterSpeechSegment>>,
    analysisId: String,
): List<ChapterSpeechSegment> {
    val baseByParagraph = baseSegments.groupBy(ChapterSpeechSegment::paragraphIndex)
    val paragraphIndexes = (baseByParagraph.keys + acceptedByParagraph.keys).sorted()
    val result = ArrayList<ChapterSpeechSegment>(baseSegments.size + acceptedByParagraph.values.sumOf { it.size })
    for (paragraphIndex in paragraphIndexes) {
        val accepted = acceptedByParagraph[paragraphIndex].orEmpty()
        var remaining = baseByParagraph[paragraphIndex].orEmpty()
            .map { rekey(it, analysisId) }
        for (lock in accepted) {
            remaining = remaining.flatMap { segment ->
                subtractRange(segment, paragraphIndex, lock.start, lock.end, analysisId)
            }
        }
        val combined = (accepted + remaining).sortedWith(
            compareBy({ it.paragraphIndex }, { it.start }, { it.end }),
        )
        result += combined
    }
    validateNoOverlap(result)
    return result
}

private fun validateNoOverlap(sorted: List<ChapterSpeechSegment>) {
    var previous: ChapterSpeechSegment? = null
    for (segment in sorted) {
        val prev = previous
        if (prev != null && prev.paragraphIndex == segment.paragraphIndex) {
            require(prev.end <= segment.start) {
                "Projected speech segments overlap at paragraph ${segment.paragraphIndex}: " +
                    "${prev.start}-${prev.end} vs ${segment.start}-${segment.end}"
            }
        }
        previous = segment
    }
}

private fun subtractRange(
    segment: ChapterSpeechSegment,
    paragraphIndex: Int,
    cutStart: Int,
    cutEnd: Int,
    analysisId: String,
): List<ChapterSpeechSegment> {
    if (segment.paragraphIndex != paragraphIndex ||
        segment.end <= cutStart || segment.start >= cutEnd
    ) {
        return listOf(rekey(segment, analysisId))
    }
    val result = ArrayList<ChapterSpeechSegment>(2)
    if (segment.start < cutStart) {
        result += slice(segment, segment.start, cutStart, analysisId)
    }
    if (segment.end > cutEnd) {
        result += slice(segment, cutEnd, segment.end, analysisId)
    }
    return result
}

private fun rekey(segment: ChapterSpeechSegment, analysisId: String): ChapterSpeechSegment {
    if (segment.analysisId == analysisId) return segment
    return segment.copy(
        id = SpeechIdentity.segmentId(
            analysisId = analysisId,
            paragraphIndex = segment.paragraphIndex,
            start = segment.start,
            end = segment.end,
        ),
        analysisId = analysisId,
    )
}

private fun slice(
    segment: ChapterSpeechSegment,
    newStart: Int,
    newEnd: Int,
    analysisId: String,
): ChapterSpeechSegment {
    val offsetStart = newStart - segment.start
    val offsetEnd = newEnd - segment.start
    if (segment.analysisId == analysisId &&
        offsetStart == 0 &&
        offsetEnd == segment.text.length
    ) {
        return segment
    }
    return segment.copy(
        id = SpeechIdentity.segmentId(
            analysisId = analysisId,
            paragraphIndex = segment.paragraphIndex,
            start = newStart,
            end = newEnd,
        ),
        analysisId = analysisId,
        start = newStart,
        end = newEnd,
        chapterPosition = segment.chapterPosition + offsetStart,
        text = segment.text.substring(offsetStart, offsetEnd),
    )
}
