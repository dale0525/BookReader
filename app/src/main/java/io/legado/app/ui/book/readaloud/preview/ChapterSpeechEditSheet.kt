package io.legado.app.ui.book.readaloud.preview

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.modalBottomSheet.MochiSheetLayout
import kotlinx.collections.immutable.ImmutableList

// 设计稿 8 槽位映射到一期真实 SpeechEmotion 枚举，不新增枚举值：
// happy→Cheerful、sad→Sad、angry→Angry、whispering→Whispering、
// laughing→Cheerful、sighing→Calm、surprised→Surprised、nervous→Fearful；
// 另保留 Neutral（可选无情绪）与 Disgusted（真实枚举）。
private val SheetEmotionOptions = listOf(
    SpeechEmotion.Neutral,
    SpeechEmotion.Cheerful,
    SpeechEmotion.Sad,
    SpeechEmotion.Angry,
    SpeechEmotion.Whispering,
    SpeechEmotion.Fearful,
    SpeechEmotion.Surprised,
    SpeechEmotion.Disgusted,
    SpeechEmotion.Calm,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChapterSpeechEditSheet(
    editing: ChapterSpeechEditUi?,
    characters: ImmutableList<SpeechPreviewCharacterUi>,
    enableSpeechEmotion: Boolean,
    onDismiss: () -> Unit,
    onIntent: (ChapterSpeechPreviewIntent) -> Unit,
) {
    AppModalBottomSheet(
        data = editing,
        onDismissRequest = onDismiss,
        title = stringResource(R.string.speech_preview_sheet_title),
        endAction = {
            MediumTonalButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize(),
                icon = Icons.Default.Close,
                contentDescription = stringResource(R.string.speech_preview_sheet_close),
            )
        },
        mochiLayout = MochiSheetLayout.Compact,
    ) { current ->
        val colors = LegadoTheme.colorScheme
        var showNewCharacter by remember(current.segmentId) { mutableStateOf(false) }
        var newCharacterName by remember(current.segmentId) { mutableStateOf("") }
        val canSave = current.roleType != SpeechRoleType.Unknown &&
            (current.roleType == SpeechRoleType.Narrator || current.characterId != null)
        val currentEmotion = SpeechEmotion.fromStorage(current.emotion)
        val newCharacterFieldLabel = stringResource(R.string.speech_preview_sheet_new_character_field)

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = colors.surfaceContainer,
            ) {
                Text(
                    text = current.text,
                    style = LegadoTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }

            Text(
                text = stringResource(R.string.speech_preview_sheet_speaker_section),
                style = LegadoTheme.typography.titleMediumEmphasized,
                color = colors.onSurface,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SpeechSheetChip(
                    label = stringResource(R.string.speech_preview_sheet_speaker_narrator),
                    selected = current.roleType == SpeechRoleType.Narrator,
                    onClick = {
                        onIntent(
                            ChapterSpeechPreviewIntent.SelectSpeaker(
                                roleType = SpeechRoleType.Narrator,
                            )
                        )
                    },
                )
                SpeechSheetChip(
                    label = stringResource(R.string.speech_preview_sheet_speaker_thought),
                    selected = current.roleType == SpeechRoleType.Thought,
                    onClick = {
                        onIntent(
                            ChapterSpeechPreviewIntent.SelectSpeaker(
                                roleType = SpeechRoleType.Thought,
                                characterId = current.characterId,
                                characterName = current.characterName,
                            )
                        )
                    },
                )
                characters.forEach { character ->
                    val voiceLabel = character.voiceName.ifBlank {
                        stringResource(R.string.speech_preview_voice_unbound)
                    }
                    val label = stringResource(
                        R.string.speech_preview_character_with_voice,
                        character.name,
                        voiceLabel,
                    )
                    val selected = current.roleType in setOf(
                        SpeechRoleType.Character,
                        SpeechRoleType.Thought,
                    ) && current.characterId == character.id
                    SpeechSheetChip(
                        label = label,
                        selected = selected,
                        onClick = {
                            val roleType = if (current.roleType == SpeechRoleType.Thought) {
                                SpeechRoleType.Thought
                            } else {
                                SpeechRoleType.Character
                            }
                            onIntent(
                                ChapterSpeechPreviewIntent.SelectSpeaker(
                                    roleType = roleType,
                                    characterId = character.id,
                                    characterName = character.name,
                                )
                            )
                        },
                    )
                }
                SpeechSheetChip(
                    label = stringResource(R.string.speech_preview_sheet_add_character),
                    selected = false,
                    onClick = { showNewCharacter = !showNewCharacter },
                )
            }

            if (showNewCharacter) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppTextField(
                        value = newCharacterName,
                        onValueChange = { newCharacterName = it },
                        modifier = Modifier
                            .weight(1f)
                            .semantics { contentDescription = newCharacterFieldLabel },
                        label = newCharacterFieldLabel,
                        placeholderText = stringResource(
                            R.string.speech_preview_sheet_new_character_hint
                        ),
                        singleLine = true,
                        backgroundColor = colors.surfaceContainer,
                    )
                    val confirmText = stringResource(
                        R.string.speech_preview_sheet_new_character_confirm
                    )
                    MediumTonalButton(
                        onClick = {
                            val name = newCharacterName.trim()
                            if (name.isNotEmpty()) {
                                onIntent(ChapterSpeechPreviewIntent.CreateCharacter(name))
                                newCharacterName = ""
                                showNewCharacter = false
                            }
                        },
                        modifier = Modifier.minimumInteractiveComponentSize(),
                        enabled = newCharacterName.trim().isNotEmpty(),
                        text = confirmText,
                        contentDescription = confirmText,
                    )
                }
            }

            Text(
                text = stringResource(R.string.speech_preview_sheet_emotion_section),
                style = LegadoTheme.typography.titleMediumEmphasized,
                color = colors.onSurface,
            )
            if (!enableSpeechEmotion) {
                Text(
                    text = stringResource(R.string.speech_preview_sheet_emotion_disabled),
                    style = LegadoTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SheetEmotionOptions.forEach { emotion ->
                    SpeechSheetChip(
                        label = speechEmotionLabel(emotion),
                        selected = enableSpeechEmotion && currentEmotion == emotion,
                        enabled = enableSpeechEmotion,
                        onClick = {
                            onIntent(
                                ChapterSpeechPreviewIntent.SelectEmotion(
                                    emotion.storageValue
                                )
                            )
                        },
                    )
                }
            }

            val saveText = stringResource(R.string.speech_preview_sheet_save_lock)
            MediumTonalButton(
                onClick = {
                    if (canSave) {
                        onIntent(ChapterSpeechPreviewIntent.SaveSegmentEdit)
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize(),
                enabled = canSave,
                text = saveText,
                contentDescription = saveText,
            )
            Text(
                text = stringResource(R.string.speech_preview_sheet_lock_hint),
                style = LegadoTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SpeechSheetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    val colors = LegadoTheme.colorScheme
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.minimumInteractiveComponentSize(),
        label = {
            Text(
                text = label,
                style = LegadoTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
            )
        },
        leadingIcon = if (selected) {
            {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else {
            null
        },
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                !enabled -> colors.outlineVariant.copy(alpha = 0.38f)
                selected -> colors.primary
                else -> colors.outlineVariant
            },
        ),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Color.Transparent,
            labelColor = colors.onSurfaceVariant,
            iconColor = colors.onSurfaceVariant,
            disabledContainerColor = Color.Transparent,
            disabledLabelColor = colors.onSurfaceVariant.copy(alpha = 0.38f),
            selectedContainerColor = colors.primaryContainer,
            selectedLabelColor = colors.onPrimaryContainer,
            selectedLeadingIconColor = colors.onPrimaryContainer,
        ),
    )
}
