package io.legado.app.ui.book.readaloud.preview

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.ReadAloudEngineSelection
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.lib.dialogs.SelectItem
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

enum class SpeechPreviewFilter {
    All,
    AiInferred,
    Pending,
    Locked,
}

@Stable
data class SpeechPreviewSegmentUi(
    val id: String,
    val paragraphIndex: Int,
    val start: Int,
    val end: Int,
    val chapterPosition: Int,
    val text: String,
    val roleType: SpeechRoleType,
    val characterId: String?,
    val characterName: String,
    val emotion: String,
    val source: SpeechResolutionSource,
    val userLocked: Boolean,
    val voiceId: String,
    val voiceName: String,
)

/**
 * 未确认归属：完全未知的段落，以及标为角色却没有任何角色 id/名字的未归属台词。
 */
internal val SpeechPreviewSegmentUi.needsConfirmation: Boolean
    get() = roleType == SpeechRoleType.Unknown ||
        (roleType == SpeechRoleType.Character &&
            characterId.isNullOrBlank() &&
            characterName.isBlank())

/**
 * 锁定保存情绪：只有开启情绪演绎（用户能编辑情绪 chip）时才采用编辑值；
 * 关闭时原样保留该段在库里的原始情绪，绝不用投影后的 neutral 覆盖。
 */
internal fun resolveEmotionForLock(
    enableSpeechEmotion: Boolean,
    editedEmotion: String,
    originalEmotion: String,
): String = if (enableSpeechEmotion) {
    SpeechEmotion.fromStorage(editedEmotion).storageValue
} else {
    SpeechEmotion.fromStorage(originalEmotion).storageValue
}

/**
 * 单句试听音色解析：段/角色权威绑定 → 旁白绑定 → 全局默认音色（朗读设置里选中的音色），
 * 没有任何匹配时返回 null 交给界面提示，绝不盲取首个启用音色。
 */
internal fun resolveAuditionVoice(
    segment: SpeechPreviewSegmentUi,
    bindings: Map<Pair<String, String>, BookVoiceBinding>,
    voices: Map<String, ReadAloudVoice>,
    globalDefaultTtsEngine: String? = null,
): ReadAloudVoice? {
    fun usable(id: String?): ReadAloudVoice? = id
        ?.takeIf { it.isNotBlank() }
        ?.let(voices::get)
        ?.takeIf { it.enabled && it.available && !it.excluded }

    val characterBindingVoiceId = if (segment.roleType in setOf(
            SpeechRoleType.Character,
            SpeechRoleType.Thought,
        )
    ) {
        segment.characterId?.takeIf { it.isNotBlank() }
            ?.let { bindings[BookVoiceBinding.SUBJECT_CHARACTER to it]?.voiceId }
    } else {
        null
    }
    return usable(segment.voiceId)
        ?: usable(characterBindingVoiceId)
        ?: usable(
            bindings[BookVoiceBinding.SUBJECT_NARRATOR to BookVoiceBinding.SUBJECT_NARRATOR]?.voiceId
        )
        ?: resolveGlobalDefaultVoice(voices.values, globalDefaultTtsEngine)
}

private fun resolveGlobalDefaultVoice(
    voices: Collection<ReadAloudVoice>,
    ttsEngine: String?,
): ReadAloudVoice? {
    if (ttsEngine.isNullOrBlank()) return null
    val candidates = voices.filter { it.enabled && it.available && !it.excluded }
    candidates.firstOrNull {
        it.engineType == ReadAloudVoice.ENGINE_HTTP &&
            it.engineId == ttsEngine &&
            it.speakerId.isBlank()
    }?.let { return it }
    val cloudSelection = GSON.fromJsonObject<ReadAloudEngineSelection>(ttsEngine).getOrNull()
    if (cloudSelection != null && cloudSelection.engineType == ReadAloudVoice.ENGINE_CLOUD) {
        val cloudEngineType = cloudSelection.engineType
        val cloudEngineId = cloudSelection.engineId
        val cloudSpeakerId = cloudSelection.speakerId
        candidates.firstOrNull {
            it.engineType == cloudEngineType &&
                it.engineId == cloudEngineId &&
                it.speakerId == cloudSpeakerId
        }?.let { return it }
    }
    val systemVoiceId = GSON.fromJsonObject<SelectItem<String>>(ttsEngine).getOrNull()?.value
    if (systemVoiceId != null) {
        candidates.firstOrNull {
            it.engineType == ReadAloudVoice.ENGINE_SYSTEM && it.engineId == systemVoiceId
        }?.let { return it }
    }
    return null
}

@Stable
data class SpeechPreviewCharacterUi(
    val id: String,
    val name: String,
    val voiceId: String = "",
    val voiceName: String = "",
)

@Stable
data class ChapterSpeechEditUi(
    val segmentId: String,
    val text: String,
    val roleType: SpeechRoleType,
    val characterId: String?,
    val characterName: String,
    val emotion: String,
)

@Stable
data class SpeechPreviewDegradeUi(
    val reason: SpeechAiDegradeReason,
)

@Stable
data class ChapterSpeechPreviewUiState(
    val chapterTitle: String = "",
    val isLoading: Boolean = true,
    val isAnalyzing: Boolean = false,
    val loadFailed: Boolean = false,
    val segments: ImmutableList<SpeechPreviewSegmentUi> = persistentListOf(),
    val filter: SpeechPreviewFilter = SpeechPreviewFilter.All,
    val characters: ImmutableList<SpeechPreviewCharacterUi> = persistentListOf(),
    val enableSpeechEmotion: Boolean = true,
    val editing: ChapterSpeechEditUi? = null,
    val degrade: SpeechPreviewDegradeUi? = null,
    val loadingSegmentId: String? = null,
    val playingSegmentId: String? = null,
    val initialSegmentId: String? = null,
    val initialParagraphIndex: Int? = null,
    val preCache: ChapterPreCacheState = ChapterPreCacheState(),
) {
    val countAll: Int get() = segments.size
    val countAiInferred: Int get() = segments.count { it.source == SpeechResolutionSource.Ai }
    val countPending: Int get() = segments.count { it.needsConfirmation }
    val countLocked: Int get() = segments.count { it.userLocked }

    fun filteredSegments(): List<SpeechPreviewSegmentUi> = when (filter) {
        SpeechPreviewFilter.All -> segments
        SpeechPreviewFilter.AiInferred -> segments.filter {
            it.source == SpeechResolutionSource.Ai
        }
        SpeechPreviewFilter.Pending -> segments.filter { it.needsConfirmation }
        SpeechPreviewFilter.Locked -> segments.filter { it.userLocked }
    }
}

sealed interface ChapterSpeechPreviewIntent {
    data object RetryLoad : ChapterSpeechPreviewIntent
    data object ReanalyzeWithAi : ChapterSpeechPreviewIntent
    data object RetryAiAnalysis : ChapterSpeechPreviewIntent
    data object OpenSettings : ChapterSpeechPreviewIntent
    data class SelectFilter(val filter: SpeechPreviewFilter) : ChapterSpeechPreviewIntent
    data class OpenSegmentEditor(val segmentId: String) : ChapterSpeechPreviewIntent
    data object DismissSegmentEditor : ChapterSpeechPreviewIntent
    data class SelectSpeaker(
        val roleType: SpeechRoleType,
        val characterId: String? = null,
        val characterName: String = "",
    ) : ChapterSpeechPreviewIntent
    data class SelectEmotion(val emotion: String) : ChapterSpeechPreviewIntent
    data class CreateCharacter(val name: String) : ChapterSpeechPreviewIntent
    data object SaveSegmentEdit : ChapterSpeechPreviewIntent
    data class ToggleAudition(val segmentId: String) : ChapterSpeechPreviewIntent
    data class PreCacheChapter(val includeNextChapter: Boolean = false) : ChapterSpeechPreviewIntent
    data object CancelPreCacheChapter : ChapterSpeechPreviewIntent
}

sealed interface ChapterSpeechPreviewEffect {
    data class ShowToast(val message: String) : ChapterSpeechPreviewEffect
    data object OpenSettings : ChapterSpeechPreviewEffect
}
