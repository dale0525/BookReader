package io.legado.app.ui.book.readaloud.global

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.ui.book.readaloud.casting.CastingSubjectKind
import io.legado.app.ui.book.readaloud.casting.VoiceOptionUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/** 全局默认人物配音的 4 个固定槽位；通用槽位沿用 T3 的 `(subject, subject)` 键名约定。 */
val GlobalDefaultCastingSubjects: List<String> = listOf(
    GlobalVoiceBinding.SUBJECT_NARRATOR,
    GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
    GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
    GlobalVoiceBinding.SUBJECT_UNKNOWN,
)

@Stable
data class GlobalDefaultCastingSlotUi(
    val subject: String,
    val kind: CastingSubjectKind,
    val hasBinding: Boolean = false,
    val voiceId: String = "",
    val voiceName: String = "",
    val voiceAvailable: Boolean = false,
)

@Stable
data class GlobalDefaultCastingUiState(
    val isLoading: Boolean = true,
    val slots: ImmutableList<GlobalDefaultCastingSlotUi> = persistentListOf(
        GlobalDefaultCastingSlotUi(
            GlobalVoiceBinding.SUBJECT_NARRATOR,
            CastingSubjectKind.Narrator,
        ),
        GlobalDefaultCastingSlotUi(
            GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE,
            CastingSubjectKind.UnknownMale,
        ),
        GlobalDefaultCastingSlotUi(
            GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE,
            CastingSubjectKind.UnknownFemale,
        ),
        GlobalDefaultCastingSlotUi(
            GlobalVoiceBinding.SUBJECT_UNKNOWN,
            CastingSubjectKind.Unknown,
        ),
    ),
    val voices: ImmutableList<VoiceOptionUi> = persistentListOf(),
    val editingSubject: String? = null,
)

sealed interface GlobalDefaultCastingIntent {
    data object Refresh : GlobalDefaultCastingIntent
    data class OpenPicker(val subject: String) : GlobalDefaultCastingIntent
    data object ClosePicker : GlobalDefaultCastingIntent
    data class SetSlotVoice(val subject: String, val voiceId: String) : GlobalDefaultCastingIntent
    data class AddAndSelectFishVoice(
        val subject: String,
        val engineId: String,
        val descriptor: CloudTtsVoiceDescriptor,
    ) : GlobalDefaultCastingIntent
    data class ClearSlotVoice(val subject: String) : GlobalDefaultCastingIntent
}

sealed interface GlobalDefaultCastingEffect {
    data class ShowToast(val message: String) : GlobalDefaultCastingEffect
}
