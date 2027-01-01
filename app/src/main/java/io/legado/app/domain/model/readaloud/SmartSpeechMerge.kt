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
 * - 合并文本使用真实 `\n` 分隔，总长度不超过软上限；
 * - 单段本身超过上限时保持原样，绝不截断；
 * - 保持 `chapterEnd == chapterStart + text.length`，并按需顺移后续重叠坐标。
 */
fun mergeSmartSpeechUnits(
    items: List<SpeechPlanItem>,
    targetMaxChars: Int = SMART_SPEECH_MERGE_TARGET_MAX_CHARS,
): List<SpeechPlanItem> {
    if (items.isEmpty()) return items
    val groups = mutableListOf<MutableList<SpeechPlanItem>>()
    val groupLengths = mutableListOf<Int>()
    for (item in items) {
        val current = groups.lastOrNull()
        val currentLength = groupLengths.lastOrNull() ?: 0
        if (current != null && canMergeSmartUnits(current.last(), item, currentLength, targetMaxChars)) {
            current += item
            groupLengths[groupLengths.lastIndex] = currentLength + 1 + item.segment.text.length
        } else {
            groups += mutableListOf(item)
            groupLengths += item.segment.text.length
        }
    }
    val result = ArrayList<SpeechPlanItem>(groups.size)
    var previousEnd = -1
    groups.forEachIndexed { index, group ->
        val first = group.first()
        val mergedText = if (group.size == 1) {
            first.segment.text
        } else {
            group.joinToString("\n") { it.segment.text }
        }
        val originalStart = first.segment.chapterPosition
        val start = if (previousEnd >= 0 && originalStart < previousEnd) {
            previousEnd
        } else {
            originalStart
        }
        val segment = if (group.size == 1 && start == originalStart) {
            first.segment
        } else {
            first.segment.copy(
                chapterPosition = start,
                text = mergedText,
                end = first.segment.start + mergedText.length,
            )
        }
        val mergedIds = if (group.size == 1) {
            first.sourceSegmentIds
        } else {
            group.flatMap { it.sourceSegmentIds }
        }
        result += first.copy(segment = segment, sourceSegmentIds = mergedIds)
        previousEnd = start + mergedText.length
    }
    return result
}

private fun canMergeSmartUnits(
    left: SpeechPlanItem,
    right: SpeechPlanItem,
    leftGroupLength: Int,
    targetMaxChars: Int,
): Boolean {
    val a = left.segment
    val b = right.segment
    if (a.userLocked || b.userLocked) return false
    if (a.text.isEmpty() || b.text.isEmpty()) return false
    if (leftGroupLength + 1 + b.text.length > targetMaxChars) return false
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
