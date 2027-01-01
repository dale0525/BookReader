package io.legado.app.domain.model.readaloud

/** 智能合并的目标软上限（含单元之间的真实换行分隔符）。 */
const val SMART_SPEECH_MERGE_TARGET_MAX_CHARS: Int = 250

/**
 * 播放队列/合成计划层的智能合并：把相邻、同说话人、同音色、同情绪且未锁定的朗读单元
 * 合并成不超过 [targetMaxChars] 的合成单元。
 *
 * 规则（Plan A）：
 * - 仅在计划层合并，不修改 `chapter_speech_segments` 的精准落库与用户锁定；
 * - 相邻片段必须说话人/角色归属、解析后音色（含降级链）与情绪一致；
 * - 任意一端 `userLocked = true` 都不合并（锁定段与锁定段也不互相合并）；
 * - 合并文本使用原章节文本中的真实分隔符（例如段落间 `\n` / `\n\n`），分隔符也计入软上限；
 * - 绝不移动任何片段的 `chapterPosition`；合并结果严格对应
 *   `[first.chapterPosition, last.chapterPosition + last.text.length)`；
 * - 原章节文本缺失但存在非零间隔、片段重叠或坐标非法时保持独立块，不猜测分隔符；
 * - 单段本身超过上限时保持原样，绝不截断。
 */
fun mergeSmartSpeechUnits(
    items: List<SpeechPlanItem>,
    targetMaxChars: Int = SMART_SPEECH_MERGE_TARGET_MAX_CHARS,
    chapterText: String? = null,
): List<SpeechPlanItem> {
    if (items.isEmpty()) return items
    val result = ArrayList<SpeechPlanItem>(items.size)
    var group = mutableListOf<SpeechPlanItem>()
    val groupText = StringBuilder()
    var groupLength = 0
    var groupLast: SpeechPlanItem? = null

    fun flushGroup() {
        if (group.isEmpty()) return
        val first = group.first()
        if (group.size == 1) {
            result += first
        } else {
            val mergedText = groupText.toString()
            val mergedSegment = first.segment.copy(
                text = mergedText,
                end = first.segment.start + mergedText.length,
            )
            result += first.copy(
                segment = mergedSegment,
                sourceSegmentIds = group.flatMap { it.sourceSegmentIds },
                sourceSegments = group.flatMap(::sourceSegmentsOf),
            )
        }
        group = mutableListOf()
        groupText.clear()
        groupLength = 0
        groupLast = null
    }

    for (item in items) {
        val last = groupLast
        if (last == null) {
            group += item
            groupText.append(item.segment.text)
            groupLength = groupText.length
            groupLast = item
            continue
        }
        val gapText = mergeGapText(last, item, chapterText)
        if (gapText != null &&
            canMergeSmartUnits(last, item, groupLength, gapText.length, targetMaxChars)
        ) {
            group += item
            groupText.append(gapText).append(item.segment.text)
            groupLength = groupText.length
            groupLast = item
        } else {
            flushGroup()
            group += item
            groupText.append(item.segment.text)
            groupLength = groupText.length
            groupLast = item
        }
    }
    flushGroup()
    return result
}

private fun mergeGapText(
    left: SpeechPlanItem,
    right: SpeechPlanItem,
    chapterText: String?,
): String? {
    if (!isValidSegment(left.segment, chapterText) || !isValidSegment(right.segment, chapterText)) {
        return null
    }
    val leftEnd = left.segment.chapterPosition + left.segment.text.length
    val rightStart = right.segment.chapterPosition
    if (rightStart < leftEnd) return null
    val gapLength = rightStart - leftEnd
    if (gapLength == 0) return ""
    val original = chapterText ?: return null
    if (leftEnd < 0 || rightStart > original.length) return null
    return original.substring(leftEnd, rightStart)
}

private fun isValidSegment(segment: ChapterSpeechSegment, chapterText: String?): Boolean {
    if (segment.text.isEmpty()) return false
    if (segment.start < 0 || segment.end < segment.start) return false
    if (segment.end - segment.start != segment.text.length) return false
    if (segment.chapterPosition < 0) return false
    if (chapterText != null) {
        val chapterEnd = segment.chapterPosition + segment.text.length
        if (chapterEnd > chapterText.length) return false
        if (chapterText.substring(segment.chapterPosition, chapterEnd) != segment.text) return false
    }
    return true
}

private fun sourceSegmentsOf(item: SpeechPlanItem): List<ChapterSpeechSegment> {
    if (item.sourceSegments.isNotEmpty()) return item.sourceSegments
    val ids = item.sourceSegmentIds
    return if (ids.isEmpty()) {
        listOf(item.segment)
    } else {
        ids.map { id ->
            if (id == item.segment.id) item.segment else item.segment.copy(id = id)
        }
    }
}

private fun canMergeSmartUnits(
    left: SpeechPlanItem,
    right: SpeechPlanItem,
    leftGroupLength: Int,
    gapLength: Int,
    targetMaxChars: Int,
): Boolean {
    val a = left.segment
    val b = right.segment
    if (a.userLocked || b.userLocked) return false
    if (a.text.isEmpty() || b.text.isEmpty()) return false
    if (gapLength < 0) return false
    if (leftGroupLength + gapLength + b.text.length > targetMaxChars) return false
    if (right.soundEffect.isNotEmpty()) return false
    if (a.roleType != b.roleType) return false
    if (a.characterId != b.characterId) return false
    if (a.characterId == null && a.characterName != b.characterName) return false
    if (normalizeEmotion(a.emotion) != normalizeEmotion(b.emotion)) return false
    if (left.voice?.id != right.voice?.id) return false
    if (left.fallbackVoices.map { it.id } != right.fallbackVoices.map { it.id }) return false
    if (left.characterPerformance != right.characterPerformance) return false
    return true
}

private fun normalizeEmotion(value: String): String {
    val trimmed = value.trim().lowercase()
    return if (trimmed.isEmpty() || trimmed == SpeechEmotion.Neutral.storageValue) "" else trimmed
}
