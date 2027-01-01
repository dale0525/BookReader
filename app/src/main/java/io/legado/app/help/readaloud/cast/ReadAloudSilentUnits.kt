package io.legado.app.help.readaloud.cast

import io.legado.app.domain.model.readaloud.SpeechPlanItem
import io.legado.app.feature.reader.core.readaloud.isBlankReadAloudUnit

/**
 * 丢掉「没有可发音字符」的朗读单元，返回（留下的单元，丢掉的个数）。
 *
 * 这种单元送进引擎要么得到无声音频，要么被云端引擎直接拒掉。判据是 [isBlankReadAloudUnit]，
 * 与朗读单元集合、送引擎前的判空同源。单元身上挂的音效不丢：并给下一个单元（章末则并回最后一个）。
 */
internal fun dropSilentUnits(
    items: List<SpeechPlanItem>,
): Pair<List<SpeechPlanItem>, Int> {
    val kept = ArrayList<SpeechPlanItem>(items.size)
    var blankSound = ""
    var dropped = 0
    items.forEach { item ->
        if (item.segment.text.isBlankReadAloudUnit()) {
            blankSound = mergeSoundEffect(blankSound, item.soundEffect)
            dropped++
            return@forEach
        }
        kept += if (blankSound.isEmpty()) {
            item
        } else {
            item.copy(soundEffect = mergeSoundEffect(blankSound, item.soundEffect))
        }
        blankSound = ""
    }
    if (blankSound.isNotEmpty() && kept.isNotEmpty()) {
        val last = kept.lastIndex
        kept[last] = kept[last].copy(
            soundEffect = mergeSoundEffect(kept[last].soundEffect, blankSound)
        )
    }
    return kept to dropped
}

internal fun mergeSoundEffect(left: String, right: String): String =
    (left.split(SOUND_SEPARATOR) + right.split(SOUND_SEPARATOR))
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(SOUND_SEPARATOR)

internal const val SOUND_SEPARATOR = "\n"
