package io.legado.app.ui.book.readaloud.casting

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

@Stable
data class BookVoiceCastingUiState(
    val bookUrl: String,
    val isLoading: Boolean = true,
    val items: ImmutableList<VoiceCastingItemUi> = persistentListOf(),
    val voices: ImmutableList<VoiceOptionUi> = persistentListOf(),
    val canMergeCharacters: Boolean = false,
    val mergeFlow: MergeCharactersFlowUi? = null,
)

@Stable
data class MergeCharactersFlowUi(
    val sourceId: String = "",
    val targetId: String = "",
    val confirming: Boolean = false,
    val isMerging: Boolean = false,
)

@Stable
data class VoiceCastingItemUi(
    val subjectType: String,
    val subjectId: String,
    val kind: CastingSubjectKind,
    val name: String,
    val description: String = "",
    /**
     * 档案里的角色键原值（`male_lead` 这一类英文常量），配音页按它决定整张卡的档次外观。
     *
     * [description] 是它的中文名，两者一起给是因为页面既要说出来，也要按男女主/男女配分档。
     */
    val role: String = "",
    val avatarUri: String? = null,
    val hasBinding: Boolean = false,
    val voiceId: String = "",
    val voiceName: String = "",
    val voiceAvailable: Boolean = false,
    /** 未做单书覆盖时，跟随全局该槽位的全局默认音色名（仅展示，不写入本书绑定）。 */
    val globalVoiceName: String = "",
    /** 是否为活跃具名角色，可作为合并角色的源/目标候选。 */
    val canMerge: Boolean = false,
    val chapterCount: Int = 0,
    val lineCount: Int = 0,
    /** 拖动排序位（0 = 没排过，按男女主/男女配的档次默认放置）。 */
    val sortOrder: Int = 0,
)

@Stable
data class VoiceOptionUi(
    val id: String,
    val name: String,
    val engineType: String,
    /** 引擎显示名（查不到时退回原始 engineId）。 */
    val engineName: String,
    val engineId: String = "",
    val selectable: Boolean,
    val sampleAudioUrl: String? = null,
)

enum class CastingSubjectKind {
    Narrator,
    UnknownMale,
    UnknownFemale,
    Unknown,
    Character,
}

sealed interface BookVoiceCastingIntent {
    data object Refresh : BookVoiceCastingIntent

    /** 旁白行展开编辑后保存的音色；空串 = 取消绑定，回到朗读引擎自己的默认发音人。 */
    data class SetNarratorVoice(val voiceId: String) : BookVoiceCastingIntent

    /** 设置旁白或通用角色定位槽位的单书音色覆盖。 */
    data class SetSlotVoice(val subjectType: String, val voiceId: String) : BookVoiceCastingIntent

    /** 删除指定槽位的单书绑定，恢复跟随全局默认音色。 */
    data class RestoreFollowGlobal(
        val subjectType: String,
        val subjectId: String,
    ) : BookVoiceCastingIntent

    data object OpenMergeCharacters : BookVoiceCastingIntent
    data object DismissMergeCharacters : BookVoiceCastingIntent
    data class SelectMergeSource(val characterId: String) : BookVoiceCastingIntent
    data class SelectMergeTarget(val characterId: String) : BookVoiceCastingIntent
    data object ProceedToMergeConfirm : BookVoiceCastingIntent
    data object ConfirmMergeCharacters : BookVoiceCastingIntent

    /** 人物拖动排序：松手时把当前显示顺序（角色 id）整表写回。 */
    data class SaveCharacterOrder(val characterIds: List<String>) : BookVoiceCastingIntent

    /** 卡片菜单里直接换头像：写进人物档案，空串 = 不用头像。 */
    data class SetAvatar(val characterId: String, val avatarUri: String) : BookVoiceCastingIntent

    /**
     * 从 Fish 在线音色选择器选用并锁定：先确保该音色写入音色池（保留完整 traitsJson 与
     * sampleAudioUrl），再为目标角色/旁白写入 locked=true、source=user 的绑定。
     */
    data class AddAndLockFishAudioVoice(
        val subjectType: String,
        val subjectId: String,
        val engineId: String,
        val descriptor: CloudTtsVoiceDescriptor,
    ) : BookVoiceCastingIntent

    /** 统一音色选择器选用已保存音色并锁定到目标角色/旁白。 */
    data class LockSavedVoice(
        val subjectType: String,
        val subjectId: String,
        val voiceId: String,
    ) : BookVoiceCastingIntent
}

sealed interface BookVoiceCastingEffect {
    data class ShowToast(val message: String) : BookVoiceCastingEffect
}
