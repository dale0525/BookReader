package io.legado.app.ui.book.readaloud.casting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.LegadoTheme.composeEngine
import io.legado.app.ui.theme.ComposeEngine
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * 「合并角色」选择弹窗 + 后果确认弹窗。
 *
 * 两个弹窗都用 [AppAlertDialog] 的 `content`（内部滚动）与底部固定操作按钮区，
 * 长角色名与大字号下按钮不会被挤出屏幕或遮挡。
 */
@Composable
fun MergeCharactersDialogs(
    state: BookVoiceCastingUiState,
    onIntent: (BookVoiceCastingIntent) -> Unit,
) {
    val flow = state.mergeFlow ?: return
    val candidates = state.items.filter {
        it.kind == CastingSubjectKind.Character && it.canMerge && it.name.isNotBlank()
    }.toImmutableList()
    val couiContentScroll = if (composeEngine == ComposeEngine.Coui) {
        Modifier.verticalScroll(rememberScrollState())
    } else {
        Modifier
    }
    if (!flow.confirming) {
        val canProceed = flow.sourceId.isNotBlank() &&
            flow.targetId.isNotBlank() &&
            flow.sourceId != flow.targetId
        AppAlertDialog(
            show = true,
            onDismissRequest = { onIntent(BookVoiceCastingIntent.DismissMergeCharacters) },
            title = stringResource(R.string.merge_characters_entry),
            confirmText = stringResource(R.string.next),
            confirmEnabled = canProceed && !flow.isMerging,
            onConfirm = { onIntent(BookVoiceCastingIntent.ProceedToMergeConfirm) },
            dismissText = stringResource(R.string.cancel),
            onDismiss = if (flow.isMerging) null else {
                { onIntent(BookVoiceCastingIntent.DismissMergeCharacters) }
            },
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth().then(couiContentScroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!state.canMergeCharacters) {
                        AppText(
                            text = stringResource(R.string.merge_characters_unavailable_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    AppText(
                        text = stringResource(R.string.merge_characters_source_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = LegadoTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("merge_source_label"),
                    )
                    MergeCandidateList(
                        candidates = candidates,
                        selectedId = flow.sourceId,
                        tagPrefix = "merge_source_",
                        onSelect = {
                            onIntent(BookVoiceCastingIntent.SelectMergeSource(it))
                        },
                    )
                    AppText(
                        text = stringResource(R.string.merge_characters_target_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = LegadoTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .testTag("merge_target_label"),
                    )
                    MergeCandidateList(
                        candidates = candidates.filter { it.subjectId != flow.sourceId }.toImmutableList(),
                        selectedId = flow.targetId,
                        tagPrefix = "merge_target_",
                        onSelect = {
                            onIntent(BookVoiceCastingIntent.SelectMergeTarget(it))
                        },
                    )
                }
            },
        )
    } else {
        val sourceName = candidates.firstOrNull { it.subjectId == flow.sourceId }?.name
            ?: flow.sourceId
        val targetName = candidates.firstOrNull { it.subjectId == flow.targetId }?.name
            ?: flow.targetId
        val consequences = listOf(
            stringResource(R.string.merge_characters_consequence_1),
            stringResource(R.string.merge_characters_consequence_2),
            stringResource(R.string.merge_characters_consequence_3),
            stringResource(R.string.merge_characters_consequence_4),
        )
        AppAlertDialog(
            show = true,
            onDismissRequest = {
                if (!flow.isMerging) onIntent(BookVoiceCastingIntent.DismissMergeCharacters)
            },
            title = stringResource(R.string.merge_characters_confirm_title),
            confirmText = stringResource(
                if (flow.isMerging) R.string.merge_characters_merging
                else R.string.merge_characters_confirm_action
            ),
            confirmEnabled = !flow.isMerging,
            onConfirm = { onIntent(BookVoiceCastingIntent.ConfirmMergeCharacters) },
            dismissText = stringResource(R.string.cancel),
            onDismiss = if (flow.isMerging) null else {
                { onIntent(BookVoiceCastingIntent.DismissMergeCharacters) }
            },
            content = {
                Column(
                    modifier = Modifier.fillMaxWidth().then(couiContentScroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppText(
                        text = stringResource(
                            R.string.merge_characters_confirm_summary,
                            sourceName,
                            targetName,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = LegadoTheme.colorScheme.onSurface,
                        softWrap = true,
                        modifier = Modifier.testTag("merge_confirm_summary"),
                    )
                    consequences.forEachIndexed { index, line ->
                        AppText(
                            text = line,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (index == 3) {
                                LegadoTheme.colorScheme.error
                            } else {
                                LegadoTheme.colorScheme.onSurfaceVariant
                            },
                            softWrap = true,
                            modifier = Modifier.testTag("merge_consequence_${index + 1}"),
                        )
                    }
                }
            },
        )
    }
}

@Composable
private fun MergeCandidateList(
    candidates: ImmutableList<VoiceCastingItemUi>,
    selectedId: String,
    tagPrefix: String,
    onSelect: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .selectableGroup()
            .heightIn(max = 180.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        candidates.forEach { candidate ->
            val selected = candidate.subjectId == selectedId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelect(candidate.subjectId) },
                    )
                    .testTag("$tagPrefix${candidate.subjectId}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                RadioButton(
                    selected = selected,
                    onClick = null,
                )
                AppText(
                    text = candidate.name,
                    style = MaterialTheme.typography.bodyMedium,
                    softWrap = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
