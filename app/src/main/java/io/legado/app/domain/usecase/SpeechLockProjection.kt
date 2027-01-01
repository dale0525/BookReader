package io.legado.app.domain.usecase

import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.ReadAloudSplitSymbol
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenter

/**
 * 跨划分方式兼容的 Rule resolverVersion 候选。
 *
 * R2 把旧 `default` 映射到 `smart_merge`、旧 `symbols` 映射到 `sentence`，并删除了
 * `paragraph` / `page` 模式；缓存键里仍保留旧 policy.identifier，因此切换/升级后必须
 * 主动探测这些兼容版本的 Rule 分析行，才能把用户锁定按正文范围投影到新分析行。
 */
internal fun compatibleRuleResolverVersions(policy: ContentSplitPolicy): List<String> {
    val sentenceEnds = ReadAloudSplitSymbol.sentenceEnds
    val symbolVariants = LinkedHashSet<Set<Char>>()
    symbolVariants.add(sentenceEnds)
    symbolVariants.add(policy.symbols)
    symbolVariants.add(emptySet())
    // 旧「按符号」模式可能持久化过任意子集；覆盖常见句末标点子集与单标点，生产批量查询不依赖此列表。
    val ends = sentenceEnds.toList()
    for (mask in 1 until (1 shl ends.size)) {
        symbolVariants.add(ends.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet())
    }
    ReadAloudSplitSymbol.entries.forEach { symbolVariants.add(setOf(it.symbol)) }
    val allSymbols = ReadAloudSplitSymbol.entries.map { it.symbol }
    for (i in allSymbols.indices) {
        for (j in i + 1 until allSymbols.size) {
            symbolVariants.add(setOf(allSymbols[i], allSymbols[j]))
        }
    }
    val modeValues = listOf("smart_merge", "sentence", "default", "paragraph", "page", "symbols")
    val identifiers = LinkedHashSet<String>()
    identifiers += policy.identifier
    identifiers += ContentSplitPolicy(
        mode = ReadAloudContentSplitMode.SmartMerge,
        symbols = sentenceEnds,
        allowRoleSplits = true,
    ).identifier
    identifiers += ContentSplitPolicy(
        mode = ReadAloudContentSplitMode.Sentence,
        symbols = sentenceEnds,
        allowRoleSplits = true,
    ).identifier
    for (mode in modeValues) {
        for (allowRoleSplits in listOf(true, false)) {
            for (symbols in symbolVariants) {
                identifiers += buildString {
                    append(mode)
                    append(':')
                    append(if (allowRoleSplits) '1' else '0')
                    append(':')
                    append(symbols.sorted().joinToString(""))
                }
            }
        }
    }
    return identifiers.map { "${RuleBasedSpeechSegmenter.VERSION}:$it" }.distinct()
}

/**
 * 读取当前章节所有可投影的 userLocked 段：
 * - 生产仓储一次查出同 contentHash 的所有分析行；
 * - 测试/简化网关未实现批量查询时，按兼容的 Rule resolverVersion 逐个探测。
 *
 * 每个锁都必须通过当前段落文本范围校验（paragraphIndex/start/end 与 text 完全一致），
 * 防止正文改动后把旧锁错误投影到错位的文本上。
 */
internal suspend fun ChapterSpeechGateway.loadProjectableUserLocks(
    bookUrl: String,
    chapterIndex: Int,
    contentHash: String,
    paragraphs: List<CanonicalSpeechParagraph>,
    policy: ContentSplitPolicy,
): List<ChapterSpeechSegment> {
    val analyses: List<ChapterSpeechAnalysis> = getAnalysesForChapter(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        contentHash = contentHash,
    ) ?: compatibleRuleResolverVersions(policy).mapNotNull { version ->
        getAnalysis(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = version,
        )
    }
    val seen = HashSet<String>()
    val locks = ArrayList<ChapterSpeechSegment>()
    for (analysis in analyses) {
        if (!seen.add(analysis.id)) continue
        getSegments(analysis.id).forEach { segment ->
            if (!segment.userLocked) return@forEach
            val paragraph = paragraphs.firstOrNull { it.index == segment.paragraphIndex }
                ?: return@forEach
            if (segment.start < 0 || segment.end <= segment.start ||
                segment.end > paragraph.text.length
            ) {
                return@forEach
            }
            if (paragraph.text.substring(segment.start, segment.end) != segment.text) {
                return@forEach
            }
            locks += segment
        }
    }
    return locks
}

/**
 * 把通过文本校验的 userLocked 段按正文范围投影到 [baseSegments]：
 * 重叠的新锁优先（updatedAt 更新者胜出），旧锁被裁切或替换，未锁定段被切分；
 * 最终所有段重新挂到当前 [analysisId]，保证无重叠、不丢字。
 */
internal fun projectUserLocksOnto(
    baseSegments: List<ChapterSpeechSegment>,
    locks: List<ChapterSpeechSegment>,
    analysisId: String,
    paragraphs: List<CanonicalSpeechParagraph>,
): List<ChapterSpeechSegment> {
    if (locks.isEmpty()) return baseSegments
    val verified = locks.mapNotNull { lock ->
        val paragraph = paragraphs.firstOrNull { it.index == lock.paragraphIndex } ?: return@mapNotNull null
        if (lock.start < 0 || lock.end <= lock.start || lock.end > paragraph.text.length) {
            return@mapNotNull null
        }
        if (paragraph.text.substring(lock.start, lock.end) != lock.text) {
            return@mapNotNull null
        }
        lock.copy(chapterPosition = paragraph.chapterPosition + lock.start)
    }.sortedWith(
        compareByDescending<ChapterSpeechSegment> { it.updatedAt }
            .thenByDescending { it.createdAt },
    )
    if (verified.isEmpty()) return baseSegments
    val accepted = ArrayList<ChapterSpeechSegment>()
    for (lock in verified) {
        var pieces = listOf(lock)
        for (existing in accepted) {
            pieces = pieces.flatMap { piece ->
                subtractRange(
                    segment = piece,
                    paragraphIndex = existing.paragraphIndex,
                    cutStart = existing.start,
                    cutEnd = existing.end,
                    analysisId = analysisId,
                )
            }
        }
        pieces.forEach { piece ->
            accepted += rekey(piece, analysisId)
        }
    }
    var remaining = baseSegments
    for (lock in accepted) {
        remaining = remaining.flatMap { segment ->
            subtractRange(
                segment = segment,
                paragraphIndex = lock.paragraphIndex,
                cutStart = lock.start,
                cutEnd = lock.end,
                analysisId = analysisId,
            )
        }
    }
    val combined = accepted + remaining
    val sorted = combined.sortedWith(
        compareBy(ChapterSpeechSegment::paragraphIndex, ChapterSpeechSegment::start),
    )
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
    return sorted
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
