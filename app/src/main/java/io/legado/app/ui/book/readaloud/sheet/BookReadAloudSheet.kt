package io.legado.app.ui.book.readaloud.sheet

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.RateReview
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.R
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.ui.book.readaloud.ReadAloudTimerConfig
import io.legado.app.ui.book.readaloud.ReadAloudTimerSheet
import io.legado.app.ui.book.readaloud.player.READ_ALOUD_SPEED_MAX
import io.legado.app.ui.book.readaloud.player.READ_ALOUD_SPEED_MIN
import io.legado.app.ui.book.readaloud.player.formatReadAloudSpeedLabel
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.player.PlayerAdjustmentSlider
import io.legado.app.ui.widget.components.text.AppText
import kotlin.math.roundToInt

@Stable
data class BookReadAloudSheetUiState(
    val visible: Boolean = false,
    val bookName: String = "",
    val chapterIndex: Int = 0,
    val narratorVoiceName: String = "",
    val narratorFollowsGlobal: Boolean = true,
    val globalDefaultVoiceName: String = "",
    val isFullscreenHost: Boolean = false,
    val castCount: Int = 0,
    val preCache: ChapterPreCacheState = ChapterPreCacheState(),
    val speed: Int = 10,
    val timerMode: String = ReadAloudTimerMode.Minute.storageValue,
    val timerMinutes: Int = 0,
    val timerChapters: Int = 0,
    val finishCurrentChapterAfterTimer: Boolean = false,
)

sealed interface BookReadAloudSheetIntent {
    data object Dismiss : BookReadAloudSheetIntent
    data object OpenNarratorPicker : BookReadAloudSheetIntent
    data object OpenVoiceCasting : BookReadAloudSheetIntent
    data object OpenSpeechPreview : BookReadAloudSheetIntent
    data class PreCacheChapter(val includeNextChapter: Boolean) : BookReadAloudSheetIntent
    data object CancelPreCache : BookReadAloudSheetIntent
    data class SetSpeed(val value: Int) : BookReadAloudSheetIntent
    data class SetTimerMode(val value: String) : BookReadAloudSheetIntent
    data class SetTimerMinutes(val value: Int) : BookReadAloudSheetIntent
    data class SetTimerChapters(val value: Int) : BookReadAloudSheetIntent
    data class SetFinishCurrentChapterAfterTimer(val value: Boolean) : BookReadAloudSheetIntent
    data object OpenFullscreenPlayer : BookReadAloudSheetIntent
    data object SwitchToClassicPanel : BookReadAloudSheetIntent
    data object OpenGlobalSettings : BookReadAloudSheetIntent
}

@Composable
fun BookReadAloudSheet(
    state: BookReadAloudSheetUiState,
    onIntent: (BookReadAloudSheetIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    var includeNext by remember(state.visible, state.preCache.chapterIndex) {
        mutableStateOf(state.preCache.includeNextChapter)
    }
    var speedSheetVisible by remember { mutableStateOf(false) }
    var timerSheetVisible by remember { mutableStateOf(false) }
    AppModalBottomSheet(
        show = state.visible,
        onDismissRequest = { onIntent(BookReadAloudSheetIntent.Dismiss) },
        title = stringResource(R.string.book_read_aloud_title),
        animateContentSize = false,
    ) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            if (state.bookName.isNotBlank()) {
                AppText(
                    text = state.bookName,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
            SheetGroupTitle(stringResource(R.string.book_read_aloud_group_book))
            BookSheetRow(
                icon = Icons.Default.RecordVoiceOver,
                title = stringResource(R.string.book_read_aloud_narrator_voice),
                trailing = if (state.narratorFollowsGlobal) {
                    state.globalDefaultVoiceName.takeIf { it.isNotBlank() }?.let {
                        stringResource(R.string.book_read_aloud_follow_global_named, it)
                    } ?: stringResource(R.string.book_read_aloud_follow_global)
                } else {
                    state.narratorVoiceName.ifBlank {
                        stringResource(R.string.book_read_aloud_global_default_label)
                    }
                },
                testTag = "book_sheet_narrator",
                onClick = { onIntent(BookReadAloudSheetIntent.OpenNarratorPicker) },
            )
            BookSheetRow(
                icon = Icons.Default.Groups,
                title = stringResource(R.string.book_read_aloud_cast_table),
                trailing = stringResource(R.string.book_read_aloud_cast_count, state.castCount),
                testTag = "book_sheet_cast",
                onClick = { onIntent(BookReadAloudSheetIntent.OpenVoiceCasting) },
            )
            val chapterBlocks = if (state.preCache.totalCount > 0) {
                stringResource(
                    R.string.book_read_aloud_chapter_blocks,
                    state.chapterIndex + 1,
                    state.preCache.totalCount,
                )
            } else {
                stringResource(R.string.book_read_aloud_chapter_only, state.chapterIndex + 1)
            }
            BookSheetRow(
                icon = Icons.Default.RateReview,
                title = stringResource(R.string.book_read_aloud_preview),
                trailing = chapterBlocks,
                testTag = "book_sheet_preview",
                onClick = { onIntent(BookReadAloudSheetIntent.OpenSpeechPreview) },
            )

            SheetGroupTitle(stringResource(R.string.book_read_aloud_group_cache))
            PreCacheCard(
                state = state,
                includeNext = includeNext,
                onIncludeNextChange = { includeNext = it },
                onIntent = onIntent,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuickControlCard(
                    icon = Icons.Default.Speed,
                    title = stringResource(R.string.book_read_aloud_speed),
                    value = "${formatReadAloudSpeedLabel(state.speed)}x",
                    valueColor = LegadoTheme.colorScheme.primary,
                    testTag = "book_sheet_speed",
                    onClick = { speedSheetVisible = true },
                    modifier = Modifier.weight(1f),
                )
                QuickControlCard(
                    icon = Icons.Default.Timer,
                    title = stringResource(R.string.book_read_aloud_timer),
                    value = timerSummary(state),
                    valueColor = LegadoTheme.colorScheme.onSurfaceVariant,
                    testTag = "book_sheet_timer",
                    onClick = { timerSheetVisible = true },
                    modifier = Modifier.weight(1f),
                )
            }
            BookSheetRow(
                icon = Icons.Default.OpenInFull,
                title = stringResource(
                    if (state.isFullscreenHost) {
                        R.string.book_read_aloud_classic_panel
                    } else {
                        R.string.book_read_aloud_fullscreen_player
                    }
                ),
                trailing = "",
                testTag = "book_sheet_fullscreen",
                onClick = {
                    onIntent(
                        if (state.isFullscreenHost) {
                            BookReadAloudSheetIntent.SwitchToClassicPanel
                        } else {
                            BookReadAloudSheetIntent.OpenFullscreenPlayer
                        }
                    )
                },
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .height(1.dp)
                    .background(LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
            )
            BookSheetRow(
                icon = Icons.Default.Tune,
                title = stringResource(R.string.book_read_aloud_global_settings),
                summary = stringResource(R.string.book_read_aloud_global_settings_summary),
                trailing = "",
                testTag = "book_sheet_global_settings",
                onClick = { onIntent(BookReadAloudSheetIntent.OpenGlobalSettings) },
            )
        }
    }
    val speedPreview = remember(state.speed) { mutableFloatStateOf(state.speed.toFloat()) }
    AppModalBottomSheet(
        show = speedSheetVisible,
        onDismissRequest = { speedSheetVisible = false },
        title = stringResource(R.string.read_aloud_adjust_speed),
    ) {
        PlayerAdjustmentSlider(
            title = stringResource(R.string.read_aloud_adjust_speed),
            value = speedPreview.floatValue.coerceIn(
                READ_ALOUD_SPEED_MIN.toFloat(),
                READ_ALOUD_SPEED_MAX.toFloat(),
            ),
            valueLabel = "${formatReadAloudSpeedLabel(speedPreview.floatValue.roundToInt())}x",
            startLabel = stringResource(R.string.fast_rewind),
            endLabel = stringResource(R.string.fast_forward),
            onValueChange = { speedPreview.floatValue = it },
            onValueChangeFinished = {
                onIntent(
                    BookReadAloudSheetIntent.SetSpeed(speedPreview.floatValue.roundToInt())
                )
                speedSheetVisible = false
            },
            valueRange = READ_ALOUD_SPEED_MIN.toFloat()..READ_ALOUD_SPEED_MAX.toFloat(),
            steps = READ_ALOUD_SPEED_MAX - READ_ALOUD_SPEED_MIN - 1,
        )
    }
    ReadAloudTimerSheet(
        show = timerSheetVisible,
        config = ReadAloudTimerConfig(
            mode = ReadAloudTimerMode.fromStorage(state.timerMode),
            minutes = state.timerMinutes,
            chapters = state.timerChapters,
            finishCurrentChapterAfterTimer = state.finishCurrentChapterAfterTimer,
        ),
        onDismissRequest = { timerSheetVisible = false },
        onSetMode = {
            onIntent(BookReadAloudSheetIntent.SetTimerMode(it.storageValue))
        },
        onSetMinutes = { onIntent(BookReadAloudSheetIntent.SetTimerMinutes(it)) },
        onSetChapters = { onIntent(BookReadAloudSheetIntent.SetTimerChapters(it)) },
        onSetFinishCurrentChapterAfterTimer = {
            onIntent(BookReadAloudSheetIntent.SetFinishCurrentChapterAfterTimer(it))
        },
    )
}

@Composable
private fun SheetGroupTitle(text: String) {
    AppText(
        text = text,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp),
        style = LegadoTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = LegadoTheme.colorScheme.primary,
    )
}

@Composable
private fun BookSheetRow(
    icon: ImageVector,
    title: String,
    trailing: String,
    testTag: String,
    onClick: () -> Unit,
    summary: String? = null,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            AppText(
                text = title,
                style = LegadoTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 1,
            )
            if (!summary.isNullOrBlank()) {
                AppText(
                    text = summary,
                    modifier = Modifier.padding(top = 2.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        if (trailing.isNotBlank()) {
            AppText(
                text = trailing,
                style = LegadoTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Icon(
            imageVector = Icons.Default.ChevronRight,
            contentDescription = null,
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun PreCacheCard(
    state: BookReadAloudSheetUiState,
    includeNext: Boolean,
    onIncludeNextChange: (Boolean) -> Unit,
    onIntent: (BookReadAloudSheetIntent) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    val preCache = state.preCache
    val running = preCache.status == ChapterPreCacheStatus.Running
    val total = preCache.totalCount
    val progress = if (total > 0) {
        (preCache.cachedCount.toFloat() / total).coerceIn(0f, 1f)
    } else {
        0f
    }
    val completed = preCache.status == ChapterPreCacheStatus.Completed
    val statusText = when {
        running -> stringResource(
            R.string.book_read_aloud_precache_progress,
            preCache.cachedCount,
            total,
        )
        completed -> if (total > 0) {
            stringResource(
                R.string.book_read_aloud_precache_done_progress,
                preCache.cachedCount,
                total,
            )
        } else {
            stringResource(R.string.book_read_aloud_precache_done)
        }
        total > 0 -> stringResource(
            R.string.book_read_aloud_precache_progress,
            preCache.cachedCount,
            total,
        )
        else -> stringResource(R.string.book_read_aloud_precache_idle)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerLow)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            AppText(
                text = stringResource(R.string.book_read_aloud_precache),
                style = LegadoTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            AppText(
                text = statusText,
                style = LegadoTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
            )
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(50)),
            color = colors.primary,
            trackColor = colors.outlineVariant.copy(alpha = 0.75f),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (running) colors.surfaceContainerHigh else colors.primary)
                    .clickable(role = Role.Button) {
                        if (running) {
                            onIntent(BookReadAloudSheetIntent.CancelPreCache)
                        } else {
                            onIntent(BookReadAloudSheetIntent.PreCacheChapter(includeNext))
                        }
                    }
                    .padding(horizontal = 18.dp, vertical = 8.dp)
                    .testTag("book_sheet_precache_action"),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = stringResource(
                        when {
                            running -> R.string.book_read_aloud_precache_cancel
                            completed -> R.string.book_read_aloud_precache_recache
                            else -> R.string.book_read_aloud_precache_action
                        }
                    ),
                    style = LegadoTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = if (running) colors.onSurface else colors.onPrimary,
                )
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .toggleable(
                        value = includeNext,
                        role = Role.Checkbox,
                        onValueChange = onIncludeNextChange,
                    )
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Checkbox(
                    checked = includeNext,
                    onCheckedChange = null,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                )
                AppText(
                    text = stringResource(R.string.book_read_aloud_precache_next),
                    style = LegadoTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 2,
                )
            }
        }
    }
}

@Composable
private fun QuickControlCard(
    icon: ImageVector,
    title: String,
    value: String,
    valueColor: Color,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerLow)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            AppText(
                text = title,
                style = LegadoTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
        }
        AppText(
            text = value,
            style = LegadoTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
        )
    }
}

@Composable
private fun timerSummary(state: BookReadAloudSheetUiState): String {
    val mode = ReadAloudTimerMode.fromStorage(state.timerMode)
    return when {
        mode == ReadAloudTimerMode.Chapter && state.timerChapters > 0 ->
            stringResource(R.string.timer_chapters, state.timerChapters)
        mode == ReadAloudTimerMode.Minute && state.timerMinutes > 0 ->
            stringResource(R.string.timer_m, state.timerMinutes)
        else -> stringResource(R.string.book_read_aloud_timer_off)
    }
}
