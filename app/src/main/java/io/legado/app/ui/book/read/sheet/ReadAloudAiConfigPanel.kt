package io.legado.app.ui.book.read.sheet

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.R
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.TinySwitch
import io.legado.app.ui.widget.components.card.CompactCardCornerRadius
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.text.AppText

/**
 * 统一「AI 多角色朗读」总开关与次级「情绪语气演绎」开关。
 *
 * 总开关关闭时情绪开关置灰禁用，但保留用户原先的选择值，不会反向改写设置。
 */
@Composable
internal fun ReadAloudAiToggleCard(
    useMultiSpeaker: Boolean,
    enableSpeechEmotion: Boolean,
    onUseMultiSpeakerChange: (Boolean) -> Unit,
    onEnableSpeechEmotionChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    NormalCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = CompactCardCornerRadius,
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        ReadAloudAiSwitchRow(
            title = stringResource(R.string.read_aloud_ai_master_title),
            description = stringResource(R.string.read_aloud_ai_master_summary),
            checked = useMultiSpeaker,
            enabled = true,
            onCheckedChange = onUseMultiSpeakerChange,
        )
        ReadAloudAiDivider()
        ReadAloudAiSwitchRow(
            title = stringResource(R.string.read_aloud_ai_emotion_title),
            description = stringResource(R.string.read_aloud_ai_emotion_summary),
            checked = enableSpeechEmotion,
            enabled = useMultiSpeaker,
            onCheckedChange = onEnableSpeechEmotionChange,
        )
    }
}

@Composable
private fun ReadAloudAiSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val alpha = if (enabled) 1f else 0.45f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .alpha(alpha),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = title,
                style = LegadoTheme.typography.titleSmallEmphasized,
                color = LegadoTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AppText(
                text = description,
                style = LegadoTheme.typography.labelSmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        TinySwitch(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clearAndSetSemantics { },
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            includeStateSemantics = false,
        )
    }
}

/** 紧凑 3 行「AI 朗读准备度」单层卡片：只读快照驱动，不触发任何查询写入。 */
@Composable
internal fun ReadAloudAiReadinessCard(
    readiness: ReadAloudAiReadiness,
    onConfigureFish: () -> Unit,
    onSelectNarratorVoice: () -> Unit,
    onConfigureAi: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NormalCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = CompactCardCornerRadius,
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            AppText(
                text = stringResource(R.string.read_aloud_ai_readiness_title),
                style = LegadoTheme.typography.labelSmallEmphasized,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            ReadAloudAiReadinessRow(
                ready = readiness.fishReady && !readiness.fishKeyInvalid,
                error = readiness.fishKeyInvalid,
                title = stringResource(R.string.read_aloud_ai_fish_title),
                summary = when {
                    readiness.fishKeyInvalid -> stringResource(R.string.read_aloud_ai_fish_invalid_key)
                    readiness.fishReady ->
                        stringResource(R.string.read_aloud_ai_fish_ready, readiness.fishModelName)
                    else -> stringResource(R.string.read_aloud_ai_fish_not_ready)
                },
                actionLabel = stringResource(
                    if (readiness.fishReady && !readiness.fishKeyInvalid) {
                        R.string.read_aloud_ai_action_manage
                    } else {
                        R.string.read_aloud_ai_action_configure
                    }
                ),
                actionDescription = stringResource(R.string.read_aloud_ai_cd_configure_fish),
                actionHighlighted = !readiness.fishReady || readiness.fishKeyInvalid,
                onAction = onConfigureFish,
            )
            ReadAloudAiDivider()
            ReadAloudAiReadinessRow(
                ready = readiness.narratorVoiceName.isNotBlank(),
                title = stringResource(R.string.read_aloud_ai_narrator_title),
                summary = readiness.narratorVoiceName.ifBlank {
                    stringResource(R.string.read_aloud_ai_narrator_not_selected)
                },
                actionLabel = stringResource(
                    if (readiness.narratorVoiceName.isNotBlank()) {
                        R.string.read_aloud_ai_action_change
                    } else {
                        R.string.read_aloud_ai_action_select_voice
                    }
                ),
                actionDescription = stringResource(R.string.read_aloud_ai_cd_configure_narrator),
                actionHighlighted = readiness.narratorVoiceName.isBlank(),
                onAction = onSelectNarratorVoice,
            )
            ReadAloudAiDivider()
            ReadAloudAiReadinessRow(
                ready = readiness.aiConfigured,
                title = stringResource(R.string.read_aloud_ai_model_title),
                summary = if (readiness.aiConfigured) {
                    readiness.aiModelName
                } else {
                    stringResource(R.string.read_aloud_ai_model_not_configured)
                },
                actionLabel = stringResource(
                    if (readiness.aiConfigured) R.string.read_aloud_ai_action_manage
                    else R.string.read_aloud_ai_action_configure
                ),
                actionDescription = stringResource(R.string.read_aloud_ai_cd_configure_model),
                actionHighlighted = !readiness.aiConfigured,
                onAction = onConfigureAi,
            )
        }
    }
}

@Composable
private fun ReadAloudAiReadinessRow(
    ready: Boolean,
    title: String,
    summary: String,
    actionLabel: String,
    actionDescription: String,
    actionHighlighted: Boolean,
    onAction: () -> Unit,
    error: Boolean = false,
) {
    val primary = LegadoTheme.colorScheme.primary
    val onSurfaceVariant = LegadoTheme.colorScheme.onSurfaceVariant
    val errorColor = LegadoTheme.colorScheme.error
    val amber = if (LegadoTheme.isDark) Color(0xFFF4C46A) else Color(0xFF8C5000)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(
            imageVector = when {
                error -> Icons.Default.Warning
                ready -> Icons.Filled.CheckCircle
                else -> Icons.Default.Tune
            },
            contentDescription = null,
            tint = when {
                error -> errorColor
                ready -> primary
                else -> amber
            },
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = title,
                style = LegadoTheme.typography.titleSmallEmphasized,
                color = LegadoTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AppText(
                text = summary,
                style = LegadoTheme.typography.labelSmall,
                color = onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ReadAloudAiActionButton(
            text = actionLabel,
            contentDescription = actionDescription,
            highlighted = actionHighlighted,
            onClick = onAction,
        )
    }
}

@Composable
private fun ReadAloudAiActionButton(
    text: String,
    contentDescription: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val color = if (highlighted) {
        LegadoTheme.colorScheme.primary
    } else {
        LegadoTheme.colorScheme.onSurfaceVariant
    }
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .semantics { this.contentDescription = contentDescription },
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = color),
    ) {
        AppText(
            text = text,
            style = LegadoTheme.typography.labelSmallEmphasized,
            color = color,
            maxLines = 1,
        )
    }
}

/** 快捷入口：角色配音表与本章台词纠错，同卡两行以细分割线分隔。 */
@Composable
internal fun ReadAloudAiQuickEntriesCard(
    onOpenVoiceCasting: () -> Unit,
    onOpenSpeechPreview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NormalCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = CompactCardCornerRadius,
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        ReadAloudAiQuickEntryRow(
            title = stringResource(R.string.read_aloud_ai_quick_casting_title),
            summary = stringResource(R.string.read_aloud_ai_quick_casting_summary),
            onClick = onOpenVoiceCasting,
        )
        ReadAloudAiDivider()
        ReadAloudAiQuickEntryRow(
            title = stringResource(R.string.read_aloud_ai_quick_preview_title),
            summary = stringResource(R.string.read_aloud_ai_quick_preview_summary),
            onClick = onOpenSpeechPreview,
        )
    }
}

@Composable
private fun ReadAloudAiQuickEntryRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = title,
                style = LegadoTheme.typography.titleSmallEmphasized,
                color = LegadoTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AppText(
                text = summary,
                style = LegadoTheme.typography.labelSmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AppIcon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = LegadoTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun ReadAloudAiDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 1.dp,
        color = LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
    )
}
