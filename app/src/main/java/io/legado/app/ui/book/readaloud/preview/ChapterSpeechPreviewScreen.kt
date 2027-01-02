package io.legado.app.ui.book.readaloud.preview

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.domain.model.readaloud.SpeechAiDegradeReason
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.help.readaloud.playback.isChapterAudioCached
import io.legado.app.ui.theme.LegadoTheme
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.progressIndicator.AppCircularProgressIndicator
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.icon.AppIcons
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChapterSpeechPreviewScreen(
    bookUrl: String,
    chapterIndex: Int,
    initialSegmentId: String? = null,
    initialParagraphIndex: Int? = null,
    onBackClick: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onStartReadAloud: (bookUrl: String, chapterIndex: Int, chapterPosition: Int) -> Unit =
        { _, _, _ -> },
) {
    ChapterSpeechPreviewRoute(
        bookUrl = bookUrl,
        chapterIndex = chapterIndex,
        initialSegmentId = initialSegmentId,
        initialParagraphIndex = initialParagraphIndex,
        onBackClick = onBackClick,
        onOpenSettings = onOpenSettings,
        onStartReadAloud = onStartReadAloud,
    )
}

@Composable
private fun ChapterSpeechPreviewRoute(
    bookUrl: String,
    chapterIndex: Int,
    initialSegmentId: String?,
    initialParagraphIndex: Int?,
    onBackClick: () -> Unit,
    onOpenSettings: () -> Unit,
    onStartReadAloud: (bookUrl: String, chapterIndex: Int, chapterPosition: Int) -> Unit,
) {
    val viewModel: ChapterSpeechPreviewViewModel = org.koin.androidx.compose.koinViewModel(
        key = "ChapterSpeechPreview:${bookUrl}:$chapterIndex:${initialSegmentId.orEmpty()}:${initialParagraphIndex ?: -1}",
        parameters = {
            org.koin.core.parameter.parametersOf(
                bookUrl,
                chapterIndex,
                initialSegmentId,
                initialParagraphIndex,
            )
        },
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ChapterSpeechPreviewScreen(
        state = state,
        onIntent = viewModel::onIntent,
        effects = viewModel.effects,
        onBackClick = onBackClick,
        onOpenSettings = onOpenSettings,
        onStartReadAloud = { targetChapterIndex, chapterPosition ->
            onStartReadAloud(bookUrl, targetChapterIndex, chapterPosition)
        },
    )
}

/**
 * 纯展示 Screen：供路由与 Robolectric Compose 契约测试复用，不直接访问 ViewModel/Koin。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ChapterSpeechPreviewScreen(
    state: ChapterSpeechPreviewUiState,
    onIntent: (ChapterSpeechPreviewIntent) -> Unit,
    effects: Flow<ChapterSpeechPreviewEffect> = emptyFlow(),
    onBackClick: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onStartReadAloud: (chapterIndex: Int, chapterPosition: Int) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val currentOnStartReadAloud by rememberUpdatedState(onStartReadAloud)
    LaunchedEffect(effects, context) {
        effects.collect { effect ->
            when (effect) {
                is ChapterSpeechPreviewEffect.ShowToast -> context.toastOnUi(effect.message)
                ChapterSpeechPreviewEffect.OpenSettings -> onOpenSettings()
                is ChapterSpeechPreviewEffect.StartReadAloud -> currentOnStartReadAloud(
                    effect.chapterIndex,
                    effect.chapterPosition,
                )
            }
        }
    }

    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()
    val filterItems = listOf(
        SpeechFilterItem(
            filter = SpeechPreviewFilter.All,
            label = stringResource(R.string.speech_preview_filter_all, state.countAll),
        ),
        SpeechFilterItem(
            filter = SpeechPreviewFilter.AiInferred,
            label = stringResource(R.string.speech_preview_filter_ai, state.countAiInferred),
        ),
        SpeechFilterItem(
            filter = SpeechPreviewFilter.Pending,
            label = stringResource(R.string.speech_preview_filter_pending, state.countPending),
        ),
        SpeechFilterItem(
            filter = SpeechPreviewFilter.Locked,
            label = stringResource(R.string.speech_preview_filter_locked, state.countLocked),
        ),
    )
    val aiActionDescription = stringResource(
        if (state.isAnalyzing) R.string.speech_preview_ai_analyzing
        else R.string.speech_preview_ai_reanalyze,
    )
    val filterDescription = stringResource(R.string.speech_preview_filter_content_desc)

    AppScaffold(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        contentWindowInsets = WindowInsets(0),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.speech_preview_title),
                subtitle = state.chapterTitle.takeIf { it.isNotBlank() },
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    TopBarActionButton(
                        onClick = onBackClick,
                        imageVector = AppIcons.Back,
                        contentDescription = stringResource(R.string.back),
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    )
                },
                actions = {
                    if (!state.preCache.isChapterAudioCached) {
                        val preCacheLabel = stringResource(R.string.read_aloud_precache_action)
                        Box(
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .size(48.dp)
                                .semantics { contentDescription = preCacheLabel }
                                .clickable(role = Role.Button) {
                                    onIntent(ChapterSpeechPreviewIntent.PreCacheChapter)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                tint = LegadoTheme.colorScheme.onSurface,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    TopBarActionButton(
                        onClick = {
                            if (!state.isAnalyzing) {
                                onIntent(ChapterSpeechPreviewIntent.ReanalyzeWithAi)
                            }
                        },
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = aiActionDescription,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    )
                },
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding())
                .navigationBarsPadding(),
        ) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = filterDescription },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filterItems, key = { it.filter.name }) { item ->
                    SpeechPreviewFilterChip(
                        label = item.label,
                        selected = state.filter == item.filter,
                        onClick = {
                            onIntent(ChapterSpeechPreviewIntent.SelectFilter(item.filter))
                        },
                    )
                }
            }

            if (!state.isLoading && !state.loadFailed) {
                SpeechPreviewPreCacheRow(
                    preCache = state.preCache,
                    onIntent = onIntent,
                )
            }

            if (state.isAnalyzing) {
                AppLinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .semantics {
                            contentDescription = aiActionDescription
                        },
                )
            }

            val degrade = state.degrade
            if (degrade != null && degrade.reason != SpeechAiDegradeReason.None) {
                SpeechPreviewDegradeBanner(
                    degrade = degrade,
                    onRetry = {
                        onIntent(ChapterSpeechPreviewIntent.RetryAiAnalysis)
                    },
                    onOpenSettings = {
                        onIntent(ChapterSpeechPreviewIntent.OpenSettings)
                    },
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val visibleSegments = state.filteredSegments()
                when {
                    state.isLoading && state.segments.isEmpty() -> {
                        SpeechPreviewLoadingState()
                    }

                    state.loadFailed && state.segments.isEmpty() -> {
                        SpeechPreviewLoadFailedState(
                            onRetry = { onIntent(ChapterSpeechPreviewIntent.RetryLoad) },
                        )
                    }

                    state.segments.isEmpty() -> {
                        SpeechPreviewMessageState(
                            message = stringResource(R.string.speech_preview_empty),
                        )
                    }

                    visibleSegments.isEmpty() -> {
                        SpeechPreviewMessageState(
                            message = stringResource(R.string.speech_preview_filter_empty),
                        )
                    }

                    else -> {
                        val listState = rememberLazyListState()
                        var initialScrollDone by remember { mutableStateOf(false) }
                        val displayGroups = remember(visibleSegments, state.mergeGroups) {
                            buildDisplayGroups(visibleSegments, state.mergeGroups)
                        }
                        LaunchedEffect(state.segments, state.filter, initialScrollDone) {
                            if (initialScrollDone || state.segments.isEmpty()) {
                                return@LaunchedEffect
                            }
                            val visible = state.filteredSegments()
                            val targetId = state.initialSegmentId?.takeIf { id ->
                                visible.any { it.id == id }
                            } ?: state.initialParagraphIndex?.let { paragraph ->
                                visible.firstOrNull { it.paragraphIndex == paragraph }?.id
                            }
                            val target = targetId?.let { id ->
                                displayGroups.indexOfFirst { group ->
                                    group.segments.any { it.id == id }
                                }
                            } ?: -1
                            if (target >= 0) {
                                listState.scrollToItem(target)
                            }
                            initialScrollDone = true
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = listState,
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 4.dp,
                                bottom = 24.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(displayGroups, key = { it.key }) { group ->
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val mergeGroup = group.mergeGroup
                                    if (mergeGroup != null && mergeGroup.segmentIds.size > 1) {
                                        SpeechPreviewMergeGroupHeader(mergeGroup)
                                    }
                                    group.segments.forEach { segment ->
                                        val isPlaying = state.playingSegmentId == segment.id
                                        val isLoadingVoice = state.loadingSegmentId == segment.id
                                        SpeechPreviewSegmentCard(
                                            item = segment,
                                            isPlaying = isPlaying,
                                            isLoadingVoice = isLoadingVoice,
                                            enableSpeechEmotion = state.enableSpeechEmotion,
                                            onClick = {
                                                onIntent(
                                                    ChapterSpeechPreviewIntent.OpenSegmentEditor(
                                                        segment.id
                                                    )
                                                )
                                            },
                                            onAuditionClick = {
                                                onIntent(
                                                    ChapterSpeechPreviewIntent.ToggleAudition(
                                                        segment.id
                                                    )
                                                )
                                            },
                                            onReadFromHereClick = {
                                                onIntent(
                                                    ChapterSpeechPreviewIntent.ReadFromSegment(
                                                        segment.id
                                                    )
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    ChapterSpeechEditSheet(
        editing = state.editing,
        characters = state.characters,
        enableSpeechEmotion = state.enableSpeechEmotion,
        onDismiss = { onIntent(ChapterSpeechPreviewIntent.DismissSegmentEditor) },
        onIntent = onIntent,
    )
}

@Composable
private fun SpeechPreviewPreCacheRow(
    preCache: ChapterPreCacheState,
    onIntent: (ChapterSpeechPreviewIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val status = preCache.status
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            when {
                status == ChapterPreCacheStatus.Running -> {
                    AppLinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        progress = if (preCache.totalCount > 0) {
                            (preCache.cachedCount.toFloat() / preCache.totalCount).coerceIn(0f, 1f)
                        } else {
                            0f
                        },
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(role = Role.Button) {
                                onIntent(ChapterSpeechPreviewIntent.CancelPreCacheChapter)
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            text = stringResource(
                                R.string.read_aloud_precache_running,
                                preCache.cachedCount,
                                preCache.totalCount,
                            ),
                            style = LegadoTheme.typography.labelMedium,
                            color = colors.onSurface,
                        )
                    }
                }

                status == ChapterPreCacheStatus.Failed -> {
                    SpeechPreviewPreCacheMessageAction(
                        message = stringResource(
                            R.string.read_aloud_precache_failed,
                            preCache.failedCount,
                            preCache.cachedCount,
                            preCache.totalCount,
                        ),
                        actionLabel = stringResource(R.string.retry),
                        onAction = { onIntent(ChapterSpeechPreviewIntent.PreCacheChapter) },
                    )
                }

                status == ChapterPreCacheStatus.Cancelled -> {
                    SpeechPreviewPreCacheMessageAction(
                        message = stringResource(
                            R.string.read_aloud_precache_cancelled,
                            preCache.cachedCount,
                            preCache.totalCount,
                        ),
                        actionLabel = stringResource(R.string.retry),
                        onAction = { onIntent(ChapterSpeechPreviewIntent.PreCacheChapter) },
                    )
                }

                preCache.isChapterAudioCached -> {
                    Column(
                        modifier = Modifier.padding(vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = stringResource(
                                R.string.read_aloud_precache_completed,
                                preCache.cachedCount,
                                preCache.totalCount,
                            ),
                            style = LegadoTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        SpeechPreviewPreCacheMessageAction(
                            message = null,
                            actionLabel = stringResource(R.string.read_aloud_precache_clear),
                            onAction = {
                                onIntent(ChapterSpeechPreviewIntent.ClearChapterCache)
                            },
                        )
                    }
                }

                else -> {
                    val label = if (preCache.totalCount > 0) {
                        stringResource(
                            R.string.read_aloud_precache_action_ratio,
                            preCache.cachedCount,
                            preCache.totalCount,
                        )
                    } else {
                        stringResource(R.string.read_aloud_precache_action)
                    }
                    SpeechPreviewPreCacheMessageAction(
                        message = null,
                        actionLabel = label,
                        onAction = { onIntent(ChapterSpeechPreviewIntent.PreCacheChapter) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeechPreviewPreCacheMessageAction(
    message: String?,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (message != null) {
            Text(
                text = message,
                modifier = Modifier.weight(1f),
                style = LegadoTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        if (secondaryLabel != null && onSecondaryAction != null) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable(role = Role.Button, onClick = onSecondaryAction)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = secondaryLabel,
                    style = LegadoTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Box(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(role = Role.Button, onClick = onAction)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = actionLabel,
                style = LegadoTheme.typography.labelMedium,
                color = colors.primary,
                maxLines = 1,
            )
        }
    }
}

private data class SpeechFilterItem(
    val filter: SpeechPreviewFilter,
    val label: String,
)

@Composable
private fun SpeechPreviewFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    FilterChip(
        selected = selected,
        onClick = onClick,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        label = {
            Text(
                text = label,
                style = LegadoTheme.typography.labelMedium,
                maxLines = 1,
                softWrap = false,
            )
        },
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) colors.primary else colors.outlineVariant,
        ),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = colors.surface,
            labelColor = colors.onSurfaceVariant,
            selectedContainerColor = colors.primaryContainer,
            selectedLabelColor = colors.onPrimaryContainer,
        ),
    )
}

@Composable
private fun SpeechPreviewDegradeBanner(
    degrade: SpeechPreviewDegradeUi,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val isDark = LegadoTheme.isDark
    val background = if (isDark) Color(0xFF241E11) else Color(0xFFFFF8E1)
    val border = if (isDark) Color(0xFF6B531D) else Color(0xFFF5C76B)
    val content = if (isDark) Color(0xFFF4C46A) else Color(0xFF6B4E12)
    val message = when (degrade.reason) {
        SpeechAiDegradeReason.NotConfigured ->
            stringResource(R.string.speech_preview_degrade_not_configured)

        SpeechAiDegradeReason.Timeout ->
            stringResource(R.string.speech_preview_degrade_timeout)

        SpeechAiDegradeReason.Failed, SpeechAiDegradeReason.None ->
            stringResource(R.string.speech_preview_degrade_failed)
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(12.dp),
        color = background,
        border = BorderStroke(1.dp, border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = message,
                    style = LegadoTheme.typography.bodySmall,
                    color = content,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = content),
                ) {
                    Text(
                        text = stringResource(R.string.speech_preview_retry),
                        style = LegadoTheme.typography.labelMediumEmphasized,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = content),
                ) {
                    Text(
                        text = stringResource(R.string.speech_preview_check_settings),
                        style = LegadoTheme.typography.labelMediumEmphasized,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeechPreviewLoadingState() {
    val loadingText = stringResource(R.string.speech_preview_loading)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppCircularProgressIndicator(
                modifier = Modifier
                    .size(32.dp)
                    .semantics { contentDescription = loadingText },
            )
            Text(
                text = loadingText,
                style = LegadoTheme.typography.bodyMedium,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SpeechPreviewLoadFailedState(onRetry: () -> Unit) {
    val colors = LegadoTheme.colorScheme
    val retryText = stringResource(R.string.speech_preview_retry)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(32.dp),
            )
            Text(
                text = stringResource(R.string.speech_preview_load_failed),
                style = LegadoTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
            MediumTonalButton(
                onClick = onRetry,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                text = retryText,
                contentDescription = retryText,
            )
        }
    }
}

@Composable
private fun SpeechPreviewMessageState(message: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = message,
            style = LegadoTheme.typography.bodyMedium,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Immutable
private data class SpeechPreviewDisplayGroup(
    val key: String,
    val mergeGroup: SpeechPreviewMergeGroupUi?,
    val segments: ImmutableList<SpeechPreviewSegmentUi>,
)

private fun buildDisplayGroups(
    visibleSegments: List<SpeechPreviewSegmentUi>,
    mergeGroups: List<SpeechPreviewMergeGroupUi>,
): List<SpeechPreviewDisplayGroup> {
    if (mergeGroups.isEmpty()) {
        return visibleSegments.map { segment ->
            SpeechPreviewDisplayGroup(
                key = segment.id,
                mergeGroup = null,
                segments = persistentListOf(segment),
            )
        }
    }
    val visibleById = visibleSegments.associateBy { it.id }
    val consumed = HashSet<String>()
    val result = ArrayList<SpeechPreviewDisplayGroup>(mergeGroups.size + visibleSegments.size)
    for (group in mergeGroups) {
        val members = group.segmentIds.mapNotNull(visibleById::get)
        if (members.isEmpty()) continue
        consumed += members.map { it.id }
        result += SpeechPreviewDisplayGroup(
            key = group.id,
            mergeGroup = group,
            segments = members.toImmutableList(),
        )
    }
    visibleSegments.filter { it.id !in consumed }.forEach { segment ->
        result += SpeechPreviewDisplayGroup(
            key = segment.id,
            mergeGroup = null,
            segments = persistentListOf(segment),
        )
    }
    return result
}

@Composable
private fun SpeechPreviewMergeGroupHeader(group: SpeechPreviewMergeGroupUi) {
    val colors = LegadoTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = colors.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(
                    R.string.speech_preview_merge_group_header,
                    group.segmentIds.size,
                ),
                style = LegadoTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = colors.onPrimaryContainer,
            )
            Text(
                text = group.text,
                modifier = Modifier.weight(1f),
                style = LegadoTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeechPreviewSegmentCard(
    item: SpeechPreviewSegmentUi,
    isPlaying: Boolean,
    isLoadingVoice: Boolean,
    enableSpeechEmotion: Boolean,
    onClick: () -> Unit,
    onAuditionClick: () -> Unit,
    onReadFromHereClick: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    val isDark = LegadoTheme.isDark
    val isPending = item.needsConfirmation
    val isThought = item.roleType == SpeechRoleType.Thought
    val amberBackground = if (isDark) Color(0xFF2A2210) else Color(0xFFFFF8E1)
    val amberBorder = if (isDark) Color(0xFF6B531D) else Color(0xFFF5C76B)
    val amberBadge = if (isDark) Color(0xFF3D3014) else Color(0xFFF5E1B0)
    val amberText = if (isDark) Color(0xFFF4C46A) else Color(0xFF6B4E12)
    val container = when {
        isPending -> amberBackground
        isPlaying -> colors.surface
        isThought -> colors.primaryContainer.copy(alpha = if (isDark) 0.25f else 0.45f)
        else -> colors.surfaceContainer
    }
    val borderColor = when {
        isPending -> amberBorder
        isPlaying -> colors.primary
        isThought -> colors.outlineVariant
        else -> colors.outlineVariant.copy(alpha = 0.6f)
    }
    val borderWidth = if (isPlaying) 2.dp else 1.dp
    val editActionLabel = stringResource(R.string.speech_preview_card_edit_label)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = container,
        border = BorderStroke(borderWidth, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clickable(
                        onClickLabel = editActionLabel,
                        onClick = onClick,
                        role = Role.Button,
                    ),
            ) {
                val speakerLabel = when (item.roleType) {
                    SpeechRoleType.Narrator ->
                        stringResource(R.string.speech_preview_role_narrator)

                    SpeechRoleType.Unknown ->
                        stringResource(R.string.speech_preview_role_pending)

                    SpeechRoleType.Thought -> if (item.characterName.isBlank()) {
                        stringResource(R.string.speech_preview_role_thought_only)
                    } else {
                        stringResource(
                            R.string.speech_preview_role_thought_name,
                            item.characterName,
                        )
                    }

                    SpeechRoleType.Character -> item.characterName.ifBlank {
                        stringResource(R.string.speech_preview_role_pending)
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    SpeechBadge(
                        text = speakerLabel,
                        background = when (item.roleType) {
                            SpeechRoleType.Narrator -> colors.surfaceContainerHigh
                            SpeechRoleType.Unknown -> amberBadge
                            SpeechRoleType.Thought -> colors.primaryContainer
                            SpeechRoleType.Character -> characterBadgeColors(item.characterName).second
                        },
                        contentColor = when (item.roleType) {
                            SpeechRoleType.Narrator -> colors.onSurfaceVariant
                            SpeechRoleType.Unknown -> amberText
                            SpeechRoleType.Thought -> colors.onPrimaryContainer
                            SpeechRoleType.Character -> characterBadgeColors(item.characterName).first
                        },
                    )
                    Text(
                        text = item.voiceName.ifBlank {
                            stringResource(R.string.speech_preview_voice_unbound)
                        },
                        style = LegadoTheme.typography.labelMedium,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val emotion = SpeechEmotion.fromStorage(item.emotion)
                    if (enableSpeechEmotion && emotion != SpeechEmotion.Neutral) {
                        SpeechBadge(
                            text = speechEmotionLabel(emotion),
                            background = colors.secondaryContainer,
                            contentColor = colors.onSecondaryContainer,
                        )
                    }
                    if (item.source != SpeechResolutionSource.User) {
                        Text(
                            text = sourceLabel(item.source),
                            style = LegadoTheme.typography.labelMedium,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    if (item.userLocked) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = colors.primaryContainer,
                            contentColor = colors.onPrimaryContainer,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = null,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = stringResource(R.string.speech_preview_locked),
                                    style = LegadoTheme.typography.labelMedium,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                    }
                }
                if (isPending) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        text = stringResource(R.string.speech_preview_pending_hint),
                        style = LegadoTheme.typography.bodySmall,
                        color = amberText,
                    )
                }
                Spacer(Modifier.size(8.dp))
                Text(
                    text = item.text,
                    style = LegadoTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
                Spacer(Modifier.width(8.dp))
                SpeechAuditionButton(
                    isPlaying = isPlaying,
                    isLoading = isLoadingVoice,
                    onClick = onAuditionClick,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(role = Role.Button, onClick = onReadFromHereClick)
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.speech_preview_read_from_here),
                        style = LegadoTheme.typography.labelMedium,
                        color = colors.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeechBadge(
    text: String,
    background: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = background,
        contentColor = contentColor,
    ) {
        Text(
            text = text,
            style = LegadoTheme.typography.labelMedium,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun SpeechAuditionButton(
    isPlaying: Boolean,
    isLoading: Boolean,
    onClick: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    val description = stringResource(
        when {
            isLoading -> R.string.speech_preview_audition_loading
            isPlaying -> R.string.speech_preview_audition_pause
            else -> R.string.speech_preview_audition_play
        },
    )
    Surface(
        onClick = onClick,
        modifier = Modifier
            .size(48.dp)
            .semantics {
                contentDescription = description
                role = Role.Button
            },
        shape = CircleShape,
        color = if (isPlaying) colors.primary else colors.surfaceContainerHigh,
        contentColor = if (isPlaying) colors.onPrimary else colors.onSurfaceVariant,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isLoading -> AppCircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )

                isPlaying -> Icon(
                    imageVector = Icons.Default.Pause,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )

                else -> Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun speechEmotionLabel(emotion: SpeechEmotion): String = stringResource(
    when (emotion) {
        SpeechEmotion.Neutral -> R.string.speech_preview_emotion_none
        SpeechEmotion.Cheerful -> R.string.speech_preview_emotion_cheerful
        SpeechEmotion.Sad -> R.string.speech_preview_emotion_sad
        SpeechEmotion.Angry -> R.string.speech_preview_emotion_angry
        SpeechEmotion.Whispering -> R.string.speech_preview_emotion_whispering
        SpeechEmotion.Fearful -> R.string.speech_preview_emotion_fearful
        SpeechEmotion.Surprised -> R.string.speech_preview_emotion_surprised
        SpeechEmotion.Disgusted -> R.string.speech_preview_emotion_disgusted
        SpeechEmotion.Calm -> R.string.speech_preview_emotion_calm
    },
)

@Composable
private fun sourceLabel(source: SpeechResolutionSource): String = stringResource(
    when (source) {
        SpeechResolutionSource.Ai -> R.string.speech_preview_source_ai
        SpeechResolutionSource.Rule -> R.string.speech_preview_source_rule
        SpeechResolutionSource.Local -> R.string.speech_preview_source_local
        SpeechResolutionSource.Fallback -> R.string.speech_preview_source_fallback
        SpeechResolutionSource.User -> R.string.speech_preview_source_rule
    },
)

private val CharacterBadgePalette = listOf(
    Color(0xFF1F4E4B) to Color(0xFFBCECE7),
    Color(0xFF3E4A1F) to Color(0xFFDCE7C8),
    Color(0xFF4A3A1F) to Color(0xFFF2E2C4),
    Color(0xFF53301F) to Color(0xFFF3D8C8),
    Color(0xFF3C2B4E) to Color(0xFFE5D6F2),
    Color(0xFF1F3E55) to Color(0xFFCBE3F2),
)

private fun characterBadgeColors(name: String): Pair<Color, Color> {
    val index = (name.hashCode() and Int.MAX_VALUE) % CharacterBadgePalette.size
    return CharacterBadgePalette[index]
}
