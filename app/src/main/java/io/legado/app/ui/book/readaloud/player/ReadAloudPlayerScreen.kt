package io.legado.app.ui.book.readaloud.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WbTwilight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeProgressive
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import io.legado.app.R
import io.legado.app.constant.ReadAloudBgMode
import io.legado.app.core.ui.player.PlayerMorphAppearance
import io.legado.app.core.ui.player.PlayerMorphCover
import io.legado.app.core.ui.player.TrackPlayerMorphCoverPage
import io.legado.app.domain.model.settings.ReadAloudTimerMode
import io.legado.app.help.readaloud.playback.ChapterPreCacheState
import io.legado.app.help.readaloud.playback.ChapterPreCacheStatus
import io.legado.app.ui.book.readaloud.ReadAloudTimerConfig
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerIntent
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerSheet
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerUiState
import io.legado.app.ui.book.readaloud.ReadAloudTimerSheet
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.hazeStyle.HazeLegado
import io.legado.app.ui.util.rememberBlurBackdrop
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.button.series.MediumPlainButton
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallAnimatedButton
import io.legado.app.ui.widget.components.card.TextCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.player.AnimatedPlayPauseButton
import io.legado.app.ui.widget.components.player.PlayerAdjustmentSlider
import io.legado.app.ui.widget.components.player.PlayerBackground
import io.legado.app.ui.widget.components.player.PlayerProgressSlider
import io.legado.app.ui.widget.components.player.PlayerTocPage
import io.legado.app.ui.widget.components.player.playerBgModeLabel
import io.legado.app.ui.widget.components.progressIndicator.AppLinearProgressIndicator
import io.legado.app.ui.widget.components.text.AppText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurBlendMode
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import androidx.compose.ui.graphics.BlendMode as ComposeBlendMode

@Composable
fun ReadAloudPlayerScreenContent(
    state: ReadAloudPlayerUiState,
    onIntent: (ReadAloudPlayerIntent) -> Unit,
    onBack: () -> Unit,
    onOpenConfig: () -> Unit,
    onOpenSpeechPreview: () -> Unit = {},
    onRetryAiAnalysis: () -> Unit = {},
    onOpenAiSettings: () -> Unit = {},
    onOpenVoiceCasting: () -> Unit = {},
    onPreCacheChapter: (Boolean) -> Unit = {},
    onCancelPreCache: () -> Unit = {},
    voicePickerState: UnifiedVoicePickerUiState = UnifiedVoicePickerUiState(),
    onVoicePickerIntent: (UnifiedVoicePickerIntent) -> Unit = {},
) {
    val horizontalPagerState = rememberPagerState(initialPage = 1, pageCount = { 3 })
    TrackPlayerMorphCoverPage(horizontalPagerState)
    var isTextPageUserScrolling by remember { mutableStateOf(false) }
    val pagerHazeState = remember { HazeState() }
    val hazeEnabled =
        state.bgMode != ReadAloudBgMode.Solid && state.bgMode != ReadAloudBgMode.Transparent
    val textBackdrop = rememberBlurBackdrop()
    val flowingLightActive = state.bgMode == ReadAloudBgMode.FlowingLight
    val flowingTextModifier = if (flowingLightActive && textBackdrop != null) {
        // textureBlur 每次调用都会新建内部 effects lambda，元素 equals 必然失败，
        // 节点会对每次重组重跑一遍效果管线。这里用 remembered 的颜色与 Modifier，
        // 让所有引用它的文本共用同一个元素实例，重组时直接命中 equals 短路。
        val flowingTextColors = BlurDefaults.blurColors(blendColors = flowingTextBlend())
        remember(textBackdrop, flowingTextColors) {
            Modifier.textureBlur(
                backdrop = textBackdrop,
                shape = RoundedCornerShape(4.dp),
                blurRadius = 150f,
                colors = flowingTextColors,
                contentBlendMode = ComposeBlendMode.DstIn,
            )
        }
    } else {
        Modifier
    }
    LaunchedEffect(horizontalPagerState.currentPage) {
        if (horizontalPagerState.currentPage != 2) isTextPageUserScrolling = false
    }
    val density = LocalDensity.current
    var degradeHintVisible by remember { mutableStateOf(false) }
    var degradeHintHeight by remember { mutableStateOf(0.dp) }
    var preCacheChromeHeight by remember { mutableStateOf(0.dp) }
    val pageContentPadding = PaddingValues(
        top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 88.dp +
            (if (degradeHintVisible) degradeHintHeight else 0.dp) + preCacheChromeHeight,
        bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 216.dp,
    )
    val overlayHazeStyle = HazeLegado.ultraThinPlus(
        containerColor = LegadoTheme.colorScheme.surface,
    )
    AppScaffold(
        modifier = Modifier.fillMaxSize(),
        alwaysDrawBehindBars = true,
        disableContentSampling = true,
        contentWindowInsets = WindowInsets(0),
        topBar = {
            val hazeModifier = if (hazeEnabled) {
                Modifier.hazeBlur(
                    input = HazeInput.Sources(pagerHazeState),
                    style = overlayHazeStyle.then {
                        progressive(
                            HazeProgressive.verticalGradient(
                                startIntensity = 1f,
                                endIntensity = 0f,
                            ),
                        )
                    },
                )
            } else {
                Modifier
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RectangleShape)
                    .then(hazeModifier)
                    // 只挡点击；纵向拖动留给 morph 宿主统一接管（见 ReadAloudPlayerMorphHost）。
                    .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                    .windowInsetsPadding(WindowInsets.statusBars),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.Start,
                        ) {
                            AppText(
                                text = state.bookName,
                                style = LegadoTheme.typography.titleMediumEmphasized,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            AppText(
                                text = state.chapterTitle,
                                style = LegadoTheme.typography.labelSmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        MediumTonalButton(
                            onClick = onOpenConfig,
                            icon = Icons.Default.Settings,
                            contentDescription = stringResource(R.string.setting),
                        )
                    }
                    ReadAloudDegradeHintHost(
                        degrade = state.degrade,
                        chapterIndex = state.chapterIndex,
                        onRetry = onRetryAiAnalysis,
                        onOpenAiSettings = onOpenAiSettings,
                        onOpenVoiceCasting = onOpenVoiceCasting,
                        onVisibilityChanged = { degradeHintVisible = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .onSizeChanged { size ->
                                degradeHintHeight = with(density) { size.height.toDp() }
                            }
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .onSizeChanged { size ->
                                preCacheChromeHeight = with(density) { size.height.toDp() }
                            }
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ReadAloudPreCacheHintHost(
                            preCache = state.preCache,
                            chapterIndex = state.chapterIndex,
                            isSlowFreeFishModel = state.isSlowFreeFishModel,
                            onPreCache = { onPreCacheChapter(false) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        ReadAloudPreCacheStatusBar(
                            preCache = state.preCache,
                            onPreCache = onPreCacheChapter,
                            onCancel = onCancelPreCache,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        bottomBar = {
            AnimatedVisibility(
                visible = !isTextPageUserScrolling,
                enter = fadeIn(tween(240)) + slideInVertically(
                    animationSpec = tween(320, easing = FastOutSlowInEasing),
                    initialOffsetY = { it / 5 },
                ),
                exit = fadeOut(tween(180)) + slideOutVertically(
                    animationSpec = tween(240, easing = FastOutSlowInEasing),
                    targetOffsetY = { it / 5 },
                ),
            ) {
                val hazeModifier = if (hazeEnabled) {
                    Modifier.hazeBlur(
                        input = HazeInput.Sources(pagerHazeState),
                        style = overlayHazeStyle.then {
                            progressive(
                                HazeProgressive.verticalGradient(
                                    startIntensity = 0f,
                                    endIntensity = 1f,
                                ),
                            )
                        },
                    )
                } else {
                    Modifier
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RectangleShape)
                        .then(hazeModifier)
                        .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PlayerProgressSlider(
                        modifier = Modifier
                            .padding(horizontal = 24.dp),
                        value = state.chapterPosition.coerceIn(0, state.chapterLength).toFloat(),
                        onValueChange = { onIntent(ReadAloudPlayerIntent.SeekTo(it.toInt())) },
                        valueRange = 0f..state.chapterLength.coerceAtLeast(1).toFloat(),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppText(
                            formatPosition(state.chapterPosition),
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                        AppText(
                            "${(state.chapterPosition * 100 / state.chapterLength.coerceAtLeast(1))}%",
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp, bottom = 4.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MediumPlainButton(
                            onClick = { onIntent(ReadAloudPlayerIntent.PreviousParagraph) },
                            icon = Icons.Default.SkipPrevious,
                            contentDescription = stringResource(R.string.prev_sentence),
                        )
                        MediumTonalButton(
                            onClick = { onIntent(ReadAloudPlayerIntent.PreviousChapter) },
                            icon = Icons.Default.FastRewind,
                            contentDescription = stringResource(R.string.previous_chapter),
                            modifier = Modifier.size(48.dp),
                        )
                        AnimatedPlayPauseButton(
                            isPlaying = !state.isPaused,
                            onClick = { onIntent(ReadAloudPlayerIntent.TogglePause) },
                            contentDescription = stringResource(
                                if (state.isPaused) R.string.resume else R.string.pause
                            ),
                        )
                        MediumTonalButton(
                            onClick = { onIntent(ReadAloudPlayerIntent.NextChapter) },
                            icon = Icons.Default.FastForward,
                            contentDescription = stringResource(R.string.next_chapter),
                            modifier = Modifier.size(48.dp),
                        )
                        MediumPlainButton(
                            onClick = { onIntent(ReadAloudPlayerIntent.NextParagraph) },
                            icon = Icons.Default.SkipNext,
                            contentDescription = stringResource(R.string.next_sentence),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp, horizontal = 16.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        SmallAnimatedButton(
                            containerColor = Color.Transparent,
                            checked = false,
                            icon = Icons.Default.Tune,
                            text = stringResource(R.string.switch_to_classic_read_aloud),
                            contentDescription = stringResource(R.string.switch_to_classic_read_aloud),
                            onCheckedChange = { onIntent(ReadAloudPlayerIntent.SwitchToClassic) },
                        )
                        SmallAnimatedButton(
                            containerColor = Color.Transparent,
                            checked = false,
                            icon = Icons.Default.WbTwilight,
                            text = playerBgModeLabel(state.bgMode),
                            contentDescription = playerBgModeLabel(state.bgMode),
                            onCheckedChange = { onIntent(ReadAloudPlayerIntent.CycleBgMode) },
                        )
                        SmallAnimatedButton(
                            containerColor = Color.Transparent,
                            checked = false,
                            icon = Icons.Default.RecordVoiceOver,
                            text = stringResource(R.string.cloud_tts_step_voice),
                            contentDescription = stringResource(R.string.cloud_tts_step_voice),
                            onCheckedChange = {
                                onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Voice))
                            },
                        )
                        SmallAnimatedButton(
                            containerColor = Color.Transparent,
                            checked = false,
                            icon = Icons.Default.Speed,
                            text = stringResource(R.string.read_aloud_adjust_speed),
                            contentDescription = stringResource(R.string.read_aloud_adjust_speed),
                            onCheckedChange = {
                                onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Speed))
                            },
                        )
                        SmallAnimatedButton(
                            containerColor = Color.Transparent,
                            checked = false,
                            icon = Icons.Default.Timer,
                            text = stringResource(R.string.set_timer),
                            contentDescription = stringResource(R.string.set_timer),
                            onCheckedChange = {
                                onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Timer))
                            },
                        )
                    }
                }
            }
        },
    ) {
        Box(Modifier
            .fillMaxSize()
            .then(if (hazeEnabled) Modifier.hazeSource(pagerHazeState) else Modifier)
        ) {
            PlayerBackground(
                name = state.bookName,
                author = state.author,
                path = state.coverPath,
                sourceOrigin = state.sourceOrigin,
                bgMode = state.bgMode,
                modifier = if (flowingLightActive && textBackdrop != null) {
                    Modifier.layerBackdrop(textBackdrop)
                } else {
                    Modifier
                },
            )
            HorizontalPager(
                state = horizontalPagerState,
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) { page ->
                when (page) {
                    0 -> PlayerTocPage(
                        chapters = state.chapters,
                        currentIndex = state.chapterIndex,
                        isPaused = state.isPaused,
                        onSelect = { onIntent(ReadAloudPlayerIntent.SelectChapter(it)) },
                        contentPadding = pageContentPadding,
                    )

                    1 -> CoverPage(
                        state = state,
                        contentPadding = pageContentPadding,
                        flowingTextModifier = flowingTextModifier,
                        onIntent = onIntent,
                        onOpenSpeechPreview = onOpenSpeechPreview,
                    )
                    else -> ChapterTextPage(
                        state = state,
                        contentPadding = pageContentPadding,
                        flowingTextModifier = flowingTextModifier,
                        onIntent = onIntent,
                        onUserScrollChanged = { isTextPageUserScrolling = it },
                    )
                }
            }
        }
    }

    ReadAloudSpeedSheet(
        show = state.activeSheet == ReadAloudPlayerSheet.Speed,
        state = state,
        onDismissRequest = { onIntent(ReadAloudPlayerIntent.DismissSheet) },
        onIntent = onIntent,
    )
    UnifiedVoicePickerSheet(
        state = voicePickerState,
        title = stringResource(R.string.voice_picker_title_book),
        onIntent = { intent ->
            if (intent == UnifiedVoicePickerIntent.Dismiss) {
                onIntent(ReadAloudPlayerIntent.DismissSheet)
            } else {
                onVoicePickerIntent(intent)
            }
        },
    )
    ReadAloudTimerSheet(
        show = state.activeSheet == ReadAloudPlayerSheet.Timer,
        config = ReadAloudTimerConfig(
            mode = ReadAloudTimerMode.fromStorage(state.timerMode),
            minutes = state.timerMinutes,
            chapters = state.timerChapters,
            finishCurrentChapterAfterTimer = state.finishCurrentChapterAfterTimer,
        ),
        onDismissRequest = { onIntent(ReadAloudPlayerIntent.DismissSheet) },
        onSetMode = { mode ->
            onIntent(ReadAloudPlayerIntent.SetTimerMode(mode.storageValue))
        },
        onSetMinutes = { onIntent(ReadAloudPlayerIntent.SetTimer(it)) },
        onSetChapters = { onIntent(ReadAloudPlayerIntent.SetTimerChapters(it)) },
        onSetFinishCurrentChapterAfterTimer = {
            onIntent(ReadAloudPlayerIntent.SetFinishCurrentChapterAfterTimer(it))
        },
    )
}



@Composable
private fun CoverPage(
    state: ReadAloudPlayerUiState,
    contentPadding: PaddingValues,
    flowingTextModifier: Modifier,
    onIntent: (ReadAloudPlayerIntent) -> Unit,
    onOpenSpeechPreview: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            PlayerMorphCover(
                appearance = PlayerMorphAppearance(
                    state.bookName, state.author, state.coverPath, state.sourceOrigin, state.bgMode,
                ),
                modifier = Modifier
                    .fillMaxWidth(0.52f)
                    .aspectRatio(5f / 7f),
            )
        }
        ReadAloudSpeakerCapsule(
            state = state,
            onOpenSpeechPreview = onOpenSpeechPreview,
            modifier = Modifier.padding(top = 16.dp, bottom = 20.dp),
        )
        AnimatedContent(
            targetState = state.currentText to state.nextText,
            transitionSpec = {
                (
                        fadeIn(
                            tween(400, easing = FastOutSlowInEasing)
                        ) + slideInVertically { it / 3 }
                        ).togetherWith(
                        fadeOut(
                            tween(400, easing = FastOutSlowInEasing)
                        ) + slideOutVertically { -it / 3 }
                    )
            },
            contentAlignment = Alignment.CenterStart,
            label = "cover_text_transition",
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) { (current, next) ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.Center,
            ) {
                AppText(
                    text = current.ifBlank {
                        stringResource(R.string.read_aloud_preparing_content)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(flowingTextModifier),
                    style = LegadoTheme.typography.bodyLargeEmphasized,
                    color = LegadoTheme.colorScheme.onSurface,
                    minLines = 1,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Start,
                )

                if (next.isNotBlank()) {
                    AppText(
                        text = next,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .then(flowingTextModifier),
                        style = LegadoTheme.typography.bodyMedium,
                        color = LegadoTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        minLines = 1,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Start,
                    )
                }
            }
        }
        ReadAloudCoverMetaRow(
            state = state,
            onIntent = onIntent,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}

/** 封面下方的信息胶囊行：新说话人胶囊展示时隐藏重复的旧「说话人 · 音色」胶囊。 */
@Composable
internal fun ReadAloudCoverMetaRow(
    state: ReadAloudPlayerUiState,
    onIntent: (ReadAloudPlayerIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!shouldShowReadAloudSpeakerCapsule(state)) {
            TextCard(
                text = stringResource(
                    R.string.read_aloud_speaker_engine,
                    state.speakerName.ifBlank { stringResource(R.string.voice_role_narrator) },
                    state.engineName.ifBlank { stringResource(R.string.read_aloud_default_tts) },
                ),
                onClick = { onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Voice)) },
            )
        }
        if (state.speed != 5) {
            TextCard(
                text = "${formatReadAloudSpeedLabel(state.speed)}x",
                icon = Icons.Default.Speed,
                onClick = { onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Speed)) },
            )
        }
        val timerRemainingText = when {
            state.timerMode == ReadAloudTimerMode.Chapter.storageValue && state.timerChapters > 0 ->
                stringResource(R.string.timer_chapters, state.timerChapters)

            state.timerMode == ReadAloudTimerMode.Minute.storageValue && state.timerMinutes > 0 ->
                stringResource(R.string.timer_m, state.timerMinutes)

            else -> null
        }
        timerRemainingText?.let { timerText ->
            TextCard(
                text = timerText,
                icon = Icons.Default.Timer,
                onClick = {
                    onIntent(ReadAloudPlayerIntent.OpenSheet(ReadAloudPlayerSheet.Timer))
                },
            )
        }
    }
}

@Composable
private fun ChapterTextPage(
    state: ReadAloudPlayerUiState,
    contentPadding: PaddingValues,
    flowingTextModifier: Modifier,
    onIntent: (ReadAloudPlayerIntent) -> Unit,
    onUserScrollChanged: (Boolean) -> Unit,
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val userScrollGeneration = remember { mutableIntStateOf(0) }
    val currentOnUserScrollChanged by rememberUpdatedState(onUserScrollChanged)
    val userScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    userScrollGeneration.intValue++
                    currentOnUserScrollChanged(true)
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                val releaseGeneration = userScrollGeneration.intValue
                coroutineScope.launch {
                    delay(BOTTOM_BAR_RESTORE_DELAY_MILLIS.milliseconds)
                    if (userScrollGeneration.intValue == releaseGeneration) {
                        currentOnUserScrollChanged(false)
                    }
                }
                return Velocity.Zero
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            userScrollGeneration.intValue++
            currentOnUserScrollChanged(false)
        }
    }

    LaunchedEffect(state.chapterIndex, state.activeTextLine, state.textLines.size) {
        val targetIndex = state.activeTextLine
        if (targetIndex !in state.textLines.indices) return@LaunchedEffect

        snapshotFlow { listState.layoutInfo.viewportSize.height }.first { it > 0 }
        val layoutInfo = listState.layoutInfo
        val viewportHeight = layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset
        val targetDistance = viewportHeight * 0.32f
        val targetOffset = layoutInfo.viewportStartOffset + targetDistance
        val visibleItem = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }

        val scrollDistance = if (visibleItem != null) {
            visibleItem.offset - targetOffset
        } else {
            // Do not animate through the whole chapter. Start close to the target and reveal it
            // with one short movement instead.
            val approachDistance = (viewportHeight * 0.08f).coerceAtLeast(1f)
            listState.scrollToItem(
                index = targetIndex,
                scrollOffset = -(targetDistance + approachDistance).roundToInt(),
            )
            approachDistance
        }
        if (abs(scrollDistance) > 1f) {
            listState.animateScrollBy(
                value = scrollDistance,
                animationSpec = tween(
                    durationMillis = 520,
                    easing = FastOutSlowInEasing,
                ),
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        if (state.textLines.isEmpty()) {
            AppText(
                text = stringResource(R.string.read_aloud_preparing_content),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(contentPadding),
                style = LegadoTheme.typography.bodyLarge,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(userScrollConnection),
                contentPadding = PaddingValues(
                    top = contentPadding.calculateTopPadding(),
                    bottom = contentPadding.calculateBottomPadding(),
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(
                    items = state.textLines,
                    key = { _, line -> line.chapterPosition },
                    contentType = { _, _ -> "read_aloud_text_line" },
                ) { index, line ->
                    val active = index == state.activeTextLine
                    AppText(
                        text = line.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onIntent(ReadAloudPlayerIntent.SeekTo(line.chapterPosition)) }
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                            .then(flowingTextModifier),
                        style = LegadoTheme.typography.titleLargeEmphasized,
                        color = if (active) LegadoTheme.colorScheme.onSurface
                        else LegadoTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadAloudSpeedSheet(
    show: Boolean,
    state: ReadAloudPlayerUiState,
    onDismissRequest: () -> Unit,
    onIntent: (ReadAloudPlayerIntent) -> Unit,
) {
    var speedPreview by remember(state.speed) { mutableFloatStateOf(state.speed.toFloat()) }
    AppModalBottomSheet(
        show = show,
        onDismissRequest = onDismissRequest,
        title = stringResource(R.string.read_aloud_adjust_speed),
    ) {
        PlayerAdjustmentSlider(
            title = stringResource(R.string.read_aloud_adjust_speed),
            value = speedPreview.coerceIn(
                READ_ALOUD_SPEED_MIN.toFloat(),
                READ_ALOUD_SPEED_MAX.toFloat(),
            ),
            valueLabel = "${formatReadAloudSpeedLabel(speedPreview.roundToInt())}x",
            startLabel = stringResource(R.string.fast_rewind),
            endLabel = stringResource(R.string.fast_forward),
            onValueChange = { speedPreview = it },
            onValueChangeFinished = {
                onIntent(ReadAloudPlayerIntent.SetSpeed(speedPreview.roundToInt()))
            },
            valueRange = READ_ALOUD_SPEED_MIN.toFloat()..READ_ALOUD_SPEED_MAX.toFloat(),
            steps = READ_ALOUD_SPEED_MAX - READ_ALOUD_SPEED_MIN - 1,
        )
    }
}

@Composable
private fun formatPosition(value: Int): String = if (value < 1000) {
    stringResource(R.string.read_aloud_position_chars, value)
} else {
    stringResource(R.string.read_aloud_position_kchars, value / 1000f)
}

private const val BOTTOM_BAR_RESTORE_DELAY_MILLIS = 650L

@Composable
private fun flowingTextBlend(): List<BlendColorEntry> {
    val isDark = LegadoTheme.isDark
    return remember(isDark) {
        if (isDark) {
            listOf(
                BlendColorEntry(Color(0xe6a1a1a1), BlurBlendMode.ColorDodge),
                BlendColorEntry(Color(0x4de6e6e6), BlurBlendMode.LinearLight),
                BlendColorEntry(Color(0xff1af500), BlurBlendMode.Lab),
            )
        } else {
            listOf(
                BlendColorEntry(Color(0xcc4a4a4a), BlurBlendMode.ColorBurn),
                BlendColorEntry(Color(0xff4f4f4f), BlurBlendMode.LinearLight),
                BlendColorEntry(Color(0xff1af200), BlurBlendMode.Lab),
            )
        }
    }
}

@Composable
internal fun ReadAloudDegradeHintHost(
    degrade: ReadAloudDegradeUi,
    chapterIndex: Int,
    onRetry: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenVoiceCasting: () -> Unit,
    modifier: Modifier = Modifier,
    onVisibilityChanged: (Boolean) -> Unit = {},
) {
    val key = DegradeHintKey(
        chapterIndex = chapterIndex,
        hasAiDegrade = degrade.hasAiDegrade,
        aiReason = degrade.aiReason,
        aiDetail = degrade.aiDetail,
        aiChapterIndex = degrade.aiChapterIndex,
        hasVoiceFallback = degrade.hasVoiceFallback,
        voiceFallbackNames = degrade.voiceFallbackNames,
    )
    var dismissed by remember(key) { mutableStateOf(false) }
    val visible = !dismissed && (degrade.hasAiDegrade || degrade.hasVoiceFallback)
    val currentOnVisibilityChanged by rememberUpdatedState(onVisibilityChanged)
    LaunchedEffect(visible) { currentOnVisibilityChanged(visible) }
    if (!visible) return
    ReadAloudDegradeHintBar(
        degrade = degrade,
        onDismiss = { dismissed = true },
        onRetry = onRetry,
        onOpenAiSettings = onOpenAiSettings,
        onOpenVoiceCasting = onOpenVoiceCasting,
        modifier = modifier,
    )
}

@Composable
private fun ReadAloudDegradeHintBar(
    degrade: ReadAloudDegradeUi,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenVoiceCasting: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = degradeHintColors()
    val retryLabel = stringResource(R.string.retry)
    val checkSettingsLabel = stringResource(R.string.read_aloud_degrade_check_settings)
    val changeVoiceLabel = stringResource(R.string.read_aloud_degrade_change_voice)
    val message: String
    val actions: List<DegradeHintAction>
    if (degrade.hasAiDegrade) {
        val baseMessage = when (degrade.aiReason) {
            "not_configured" -> stringResource(R.string.read_aloud_degrade_ai_not_configured)
            "timeout" -> stringResource(R.string.read_aloud_degrade_ai_timeout)
            else -> stringResource(R.string.read_aloud_degrade_ai_failed)
        }
        val detail = degrade.aiDetail.trim()
        message = if (detail.isNotEmpty()) {
            stringResource(R.string.read_aloud_degrade_ai_with_detail, baseMessage, detail)
        } else {
            baseMessage
        }
        val retryable = degrade.aiReason == "failed" || degrade.aiReason == "timeout"
        actions = if (retryable) {
            listOf(
                DegradeHintAction(retryLabel, onRetry),
                DegradeHintAction(checkSettingsLabel, onOpenAiSettings),
            )
        } else {
            listOf(DegradeHintAction(checkSettingsLabel, onOpenAiSettings))
        }
    } else {
        val names = degrade.voiceFallbackNames
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        message = if (names.isEmpty()) {
            stringResource(R.string.read_aloud_degrade_voice_fallback_plain)
        } else {
            val separator = stringResource(R.string.read_aloud_degrade_name_separator)
            stringResource(
                R.string.read_aloud_degrade_voice_fallback,
                names.joinToString(separator),
            )
        }
        actions = listOf(DegradeHintAction(changeVoiceLabel, onOpenVoiceCasting))
    }
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = modifier
            .clip(shape)
            .background(colors.container, shape)
            .border(1.dp, colors.border, shape)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            imageVector = Icons.Outlined.Info,
            contentDescription = null,
            tint = colors.content,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(8.dp))
        AppText(
            text = message,
            modifier = Modifier.weight(1f),
            style = LegadoTheme.typography.labelMedium,
            color = colors.content,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        actions.forEach { action ->
            HintTextAction(
                text = action.label,
                color = colors.content,
                onClick = action.onClick,
            )
        }
        HintDismissButton(
            color = colors.content,
            description = stringResource(R.string.read_aloud_degrade_dismiss),
            onClick = onDismiss,
        )
    }
}

@Composable
private fun HintTextAction(
    text: String,
    color: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(
            text = text,
            style = LegadoTheme.typography.labelMediumEmphasized,
            color = color,
            maxLines = 1,
        )
    }
}

@Composable
private fun HintDismissButton(
    color: Color,
    description: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            imageVector = Icons.Default.Close,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** 慢速免费模型未缓存时的温和引导提示：同款 MD3 圆角琥珀条，不阻断播放，用户可逐章关闭。 */
@Composable
internal fun ReadAloudPreCacheHintHost(
    preCache: ChapterPreCacheState,
    chapterIndex: Int,
    isSlowFreeFishModel: Boolean,
    onPreCache: () -> Unit,
    modifier: Modifier = Modifier,
    onVisibilityChanged: (Boolean) -> Unit = {},
) {
    var dismissed by remember(chapterIndex) { mutableStateOf(false) }
    val visible = chapterIndex >= 0 &&
        isSlowFreeFishModel &&
        !preCache.isAllCached &&
        preCache.status != ChapterPreCacheStatus.Running &&
        !dismissed
    val currentOnVisibilityChanged by rememberUpdatedState(onVisibilityChanged)
    LaunchedEffect(visible) { currentOnVisibilityChanged(visible) }
    if (!visible) return
    ReadAloudPreCacheHintBar(
        onDismiss = { dismissed = true },
        onPreCache = onPreCache,
        modifier = modifier,
    )
}

@Composable
private fun ReadAloudPreCacheHintBar(
    onDismiss: () -> Unit,
    onPreCache: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = degradeHintColors()
    val actionLabel = stringResource(R.string.read_aloud_precache_action)
    val dismissDescription = stringResource(R.string.read_aloud_precache_dismiss)
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.container, shape)
            .border(1.dp, colors.border, shape)
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            AppIcon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = colors.content,
                modifier = Modifier
                    .padding(top = 6.dp)
                    .size(16.dp),
            )
            Spacer(Modifier.width(8.dp))
            AppText(
                text = stringResource(R.string.read_aloud_precache_hint_message),
                modifier = Modifier
                    .weight(1f)
                    .padding(top = 4.dp),
                style = LegadoTheme.typography.labelMedium,
                color = colors.content,
            )
            HintDismissButton(
                color = colors.content,
                description = dismissDescription,
                onClick = onDismiss,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            HintTextAction(
                text = actionLabel,
                color = colors.content,
                onClick = onPreCache,
            )
        }
    }
}

/** 整章缓存进度与操作：空闲/运行/完成/失败/取消各有清晰文案与可重试入口。 */
@Composable
internal fun ReadAloudPreCacheStatusBar(
    preCache: ChapterPreCacheState,
    onPreCache: (Boolean) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val status = preCache.status
    val hasContent = status != ChapterPreCacheStatus.Idle ||
        preCache.totalCount > 0 ||
        preCache.cachedCount > 0 ||
        preCache.failedCount > 0
    if (!hasContent) return
    val colors = LegadoTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceContainerHigh.copy(alpha = 0.86f), shape)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.4f), shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when {
            status == ChapterPreCacheStatus.Running -> {
                val progress = if (preCache.totalCount > 0) {
                    (preCache.cachedCount.toFloat() / preCache.totalCount).coerceIn(0f, 1f)
                } else {
                    0f
                }
                AppLinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    progress = progress,
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClick = onCancel)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    AppText(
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
                ReadAloudPreCacheRowWithAction(
                    message = stringResource(
                        R.string.read_aloud_precache_failed,
                        preCache.failedCount,
                        preCache.cachedCount,
                        preCache.totalCount,
                    ),
                    actionLabel = stringResource(R.string.retry),
                    onAction = { onPreCache(false) },
                )
            }

            status == ChapterPreCacheStatus.Cancelled -> {
                ReadAloudPreCacheRowWithAction(
                    message = stringResource(
                        R.string.read_aloud_precache_cancelled,
                        preCache.cachedCount,
                        preCache.totalCount,
                    ),
                    actionLabel = stringResource(R.string.retry),
                    onAction = { onPreCache(false) },
                )
            }

            preCache.isAllCached || status == ChapterPreCacheStatus.Completed -> {
                Column(
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    AppText(
                        text = stringResource(
                            R.string.read_aloud_precache_completed,
                            preCache.cachedCount,
                            preCache.totalCount,
                        ),
                        style = LegadoTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                    if (preCache.includeNextChapter && preCache.nextChapterTotalCount > 0) {
                        AppText(
                            text = stringResource(
                                R.string.read_aloud_precache_next_completed,
                                preCache.nextChapterCachedCount,
                                preCache.nextChapterTotalCount,
                            ),
                            style = LegadoTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (!preCache.includeNextChapter) {
                    ReadAloudPreCacheRowWithAction(
                        message = null,
                        actionLabel = stringResource(R.string.read_aloud_precache_next_chapter),
                        onAction = { onPreCache(true) },
                        tonal = true,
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
                ReadAloudPreCacheRowWithAction(
                    message = null,
                    actionLabel = label,
                    onAction = { onPreCache(false) },
                    secondaryLabel = stringResource(R.string.read_aloud_precache_next_chapter),
                    onSecondaryAction = { onPreCache(true) },
                )
            }
        }
    }
}

@Composable
private fun ReadAloudPreCacheRowWithAction(
    message: String?,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    tonal: Boolean = false,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (message != null) {
            AppText(
                text = message,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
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
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button, onClick = onSecondaryAction)
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = secondaryLabel,
                    style = LegadoTheme.typography.labelMedium,
                    color = colors.primary,
                    maxLines = 1,
                )
            }
        }
        if (tonal) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = actionLabel,
                    style = LegadoTheme.typography.labelMedium,
                    color = colors.primary,
                    maxLines = 1,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.primary)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = actionLabel,
                    style = LegadoTheme.typography.labelMediumEmphasized,
                    color = colors.onPrimary,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 新说话人胶囊的展示判定：封面胶囊行与胶囊自身共用同一口径，避免重复渲染。 */
internal fun shouldShowReadAloudSpeakerCapsule(state: ReadAloudPlayerUiState): Boolean {
    val rawSpeaker = state.speakerName.trim()
    if (rawSpeaker.isEmpty()) return false
    val hasEmotion = state.currentEmotion.trim().isNotEmpty()
    val hasSegment = state.currentSegmentId.isNotBlank()
    if (state.currentVoiceName.trim().isEmpty() && !hasEmotion && !hasSegment) return false
    val isGenericNarrator = rawSpeaker.equals("narrator", ignoreCase = true) ||
        rawSpeaker.equals("unknown", ignoreCase = true)
    return !(isGenericNarrator && !hasEmotion && !hasSegment)
}

@Composable
internal fun ReadAloudSpeakerCapsule(
    state: ReadAloudPlayerUiState,
    onOpenSpeechPreview: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!shouldShowReadAloudSpeakerCapsule(state)) return
    val rawSpeaker = state.speakerName.trim()
    val voiceName = state.currentVoiceName.trim()
    val emotion = state.currentEmotion.trim()
    val speakerName = speakerDisplayName(rawSpeaker)
    val isDark = LegadoTheme.isDark
    val colors = LegadoTheme.colorScheme
    val shape = RoundedCornerShape(50)
    val containerColor = if (isDark) {
        colors.surfaceContainerHigh.copy(alpha = 0.72f)
    } else {
        colors.surface.copy(alpha = 0.78f)
    }
    val borderColor = colors.outlineVariant.copy(alpha = 0.45f)
    val contentColor = colors.onSurface
    val secondaryColor = colors.onSurfaceVariant
    val primaryColor = colors.primary
    val dotColor = remember(rawSpeaker, isDark) {
        val hue = ((rawSpeaker.hashCode() and 0x7fffffff) % 360).toFloat()
        Color.hsl(hue, 0.55f, if (isDark) 0.66f else 0.42f)
    }
    val openLabel = stringResource(R.string.read_aloud_speaker_capsule_action)
    val defaultVoiceLabel = stringResource(R.string.read_aloud_default_tts)
    val capsuleDescription = stringResource(
        R.string.read_aloud_speaker_capsule_cd,
        speakerName,
        voiceName.ifBlank { defaultVoiceLabel },
    )
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = modifier
                .widthIn(max = 340.dp)
                .minimumInteractiveComponentSize()
                .clip(shape)
                .background(containerColor, shape)
                .border(1.dp, borderColor, shape)
                .semantics { contentDescription = capsuleDescription }
                .clickable(
                    role = Role.Button,
                    onClickLabel = openLabel,
                    onClick = onOpenSpeechPreview,
                )
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
            Spacer(Modifier.width(8.dp))
            AppText(
                text = speakerName,
                modifier = Modifier.weight(1f, fill = false),
                style = LegadoTheme.typography.labelMediumEmphasized,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (voiceName.isNotEmpty()) {
                AppText(
                    text = "·",
                    modifier = Modifier.padding(horizontal = 6.dp),
                    style = LegadoTheme.typography.labelSmall,
                    color = secondaryColor,
                )
                AppText(
                    text = voiceName,
                    modifier = Modifier.weight(1f, fill = false),
                    style = LegadoTheme.typography.labelSmall,
                    color = secondaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (state.enableSpeechEmotion && emotion.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                AppText(
                    text = emotionDisplayLabel(emotion),
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(primaryColor.copy(alpha = 0.12f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = LegadoTheme.typography.labelSmallEmphasized,
                    color = primaryColor,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.width(4.dp))
            AppIcon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = secondaryColor,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun speakerDisplayName(raw: String): String {
    val value = raw.trim()
    return when (value.lowercase()) {
        "narrator" -> stringResource(R.string.voice_role_narrator)
        "character" -> stringResource(R.string.read_aloud_speaker_character)
        "thought" -> stringResource(R.string.read_aloud_speaker_thought)
        "unknown" -> stringResource(R.string.read_aloud_speaker_unknown)
        else -> value
    }
}

@Composable
private fun emotionDisplayLabel(raw: String): String {
    val value = raw.trim()
    return when (value.lowercase()) {
        "neutral" -> stringResource(R.string.read_aloud_emotion_neutral)
        "cheerful" -> stringResource(R.string.read_aloud_emotion_cheerful)
        "sad" -> stringResource(R.string.read_aloud_emotion_sad)
        "angry" -> stringResource(R.string.read_aloud_emotion_angry)
        "fearful" -> stringResource(R.string.read_aloud_emotion_fearful)
        "surprised" -> stringResource(R.string.read_aloud_emotion_surprised)
        "disgusted" -> stringResource(R.string.read_aloud_emotion_disgusted)
        "whispering" -> stringResource(R.string.read_aloud_emotion_whispering)
        "calm" -> stringResource(R.string.read_aloud_emotion_calm)
        else -> value
    }
}

@Stable
private data class DegradeHintAction(
    val label: String,
    val onClick: () -> Unit,
)

private data class DegradeHintKey(
    val chapterIndex: Int,
    val hasAiDegrade: Boolean,
    val aiReason: String,
    val aiDetail: String,
    val aiChapterIndex: Int,
    val hasVoiceFallback: Boolean,
    val voiceFallbackNames: List<String>,
)

@Stable
private data class DegradeHintColors(
    val container: Color,
    val border: Color,
    val content: Color,
)

@Composable
private fun degradeHintColors(): DegradeHintColors {
    val isDark = LegadoTheme.isDark
    return remember(isDark) {
        if (isDark) {
            DegradeHintColors(
                container = Color(0xEB2A2210),
                border = Color(0xFF6B531D),
                content = Color(0xFFF4C46A),
            )
        } else {
            DegradeHintColors(
                container = Color(0xEBFFF3D6),
                border = Color(0x66D98A16),
                content = Color(0xFF6E4700),
            )
        }
    }
}




