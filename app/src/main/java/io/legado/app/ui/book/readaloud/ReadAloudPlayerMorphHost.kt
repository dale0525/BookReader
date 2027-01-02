package io.legado.app.ui.book.readaloud

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.serialization.NavKeySerializer
import io.legado.app.R
import io.legado.app.core.ui.player.PlayerMorphAppearance
import io.legado.app.core.ui.player.PlayerMorphHost
import io.legado.app.help.IntentHelp
import io.legado.app.model.ReadAloud
import io.legado.app.ui.book.read.ReadAloudStartRequestBus
import io.legado.app.ui.book.read.sheet.ReadAloudNumberConfigSheet
import io.legado.app.ui.book.read.sheet.asReadBookUiState
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsTab
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserIntent
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserMode
import io.legado.app.ui.book.readaloud.cloudtts.rememberFishAudioVoiceBrowserController
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerIntent
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerSheet
import io.legado.app.ui.book.readaloud.sheet.BookReadAloudSheetHost
import io.legado.app.ui.book.readaloud.sheet.BookReadAloudSheetIntent
import io.legado.app.ui.book.readaloud.sheet.BookReadAloudSheetUiState
import io.legado.app.ui.book.readaloud.sheet.rememberBookCastCount
import io.legado.app.ui.book.readaloud.rememberSavedVoicePreviewController
import io.legado.app.ui.book.readaloud.rememberUnifiedVoicePickerData
import io.legado.app.ui.book.readaloud.toUnifiedVoiceOption
import io.legado.app.ui.book.readaloud.toUnifiedOnlineVoicesUi
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerIntent
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerTab
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerUiState
import io.legado.app.help.readaloud.playback.FishAudioVoiceSearch
import kotlinx.collections.immutable.toImmutableList
import io.legado.app.ui.book.readaloud.morph.ReadAloudMorphState
import io.legado.app.ui.book.readaloud.player.ReadAloudConfigOption
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerConfigHostAction
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerEffect
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerPreCacheBridge
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerScreenContent
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerUiState
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerViewModel
import io.legado.app.ui.book.readaloud.player.applyReadBookConfigIntent
import io.legado.app.ui.book.readaloud.player.rememberPlayerThemeOverride
import io.legado.app.ui.main.MainNavRouteTracker
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.koin.compose.koinInject

internal data class ReadAloudConfigReturn(
    val origin: List<NavKey>,
    val subRoute: NavKey,
) {
    fun isInSubRoute(backStack: List<NavKey>): Boolean =
        backStack.getOrNull(origin.size) == subRoute && backStack.take(origin.size) == origin

    companion object {
        private val keysSerializer = ListSerializer(NavKeySerializer<NavKey>())
        val Saver = Saver<ReadAloudConfigReturn?, String>(
            save = { pending ->
                pending?.let { Json.encodeToString(keysSerializer, it.origin + it.subRoute) }
            },
            restore = { saved ->
                runCatching {
                    val keys = Json.decodeFromString(keysSerializer, saved)
                    ReadAloudConfigReturn(keys.dropLast(1), keys.last())
                }.getOrNull()
            },
        )
    }
}

/** 朗读特有的设置与经典控制；几何、封面和返回手势由共用宿主处理。 */
@Composable
fun ReadAloudPlayerMorphHost(
    playerViewModel: ReadAloudPlayerViewModel,
    playerState: ReadAloudPlayerUiState,
    morph: ReadAloudMorphState,
    visible: Boolean,
    awaitCapsuleAnchor: Boolean = false,
    predictiveBackEnabled: Boolean = true,
    onDismiss: () -> Unit,
    onRestore: () -> Unit,
    onSwitchToClassic: (bookUrl: String) -> Unit,
    onOpenTtsEnginesAndVoices: (bookUrl: String, initialTab: Int?) -> Unit,
    onOpenTtsCache: () -> Unit,
    onOpenBookVoiceCasting: (bookUrl: String) -> Unit,
    onOpenChapterSpeechPreview: (
        bookUrl: String,
        chapterIndex: Int,
        segmentId: String?,
        initialParagraphIndex: Int?,
    ) -> Unit = { _, _, _, _ -> },
    onOpenAiSettings: () -> Unit = {},
    onOpenGlobalReadAloudSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val navRouteTracker: MainNavRouteTracker = koinInject()
    val navBackStack by navRouteTracker.backStack.collectAsStateWithLifecycle()
    val settingsState by playerViewModel.readAloudSettings.collectAsStateWithLifecycle()
    val bridgePreCache by ReadAloudPlayerPreCacheBridge.preCache.collectAsStateWithLifecycle()
    val bridgeSlowFree by ReadAloudPlayerPreCacheBridge.slowFreeFishModel.collectAsStateWithLifecycle()
    val screenState = playerState.copy(
        preCache = bridgePreCache.stateFor(playerState.bookUrl, playerState.chapterIndex),
        isSlowFreeFishModel = bridgeSlowFree,
    )
    LaunchedEffect(playerState.bookUrl, playerState.chapterIndex) {
        if (playerState.bookUrl.isNotBlank() && playerState.chapterIndex >= 0) {
            ReadAloud.probeChapterCache(context, playerState.bookUrl, playerState.chapterIndex)
        }
    }
    var configVisible by rememberSaveable { mutableStateOf(false) }
    /**
     * 朗读设置停在哪个 tab（0=常规，1=引擎与音色，2=角色与配乐）。存在宿主而不是弹层里：
     * 压进整屏页会拆掉弹层那层 composition，`rememberPagerState` 的初值回到 0，
     * 回来就落在常规 tab。
     */
    var configTab by rememberSaveable { mutableIntStateOf(0) }
    // 播放器重新展开后再显示设置，展开期间系统返回仍由播放器接管。
    var configWaitsForPlayer by rememberSaveable { mutableStateOf(false) }
    var pendingConfigReturn by rememberSaveable(stateSaver = ReadAloudConfigReturn.Saver) {
        mutableStateOf<ReadAloudConfigReturn?>(null)
    }
    var activeNumberConfig by rememberSaveable {
        mutableStateOf<ReadAloudPlayerConfigHostAction?>(null)
    }
    val expanded by remember { derivedStateOf { morph.expanded } }
    val currentDismiss by rememberUpdatedState(onDismiss)
    val currentRestore by rememberUpdatedState(onRestore)
    val currentSwitch by rememberUpdatedState(onSwitchToClassic)
    val currentOpenTtsEnginesAndVoices by rememberUpdatedState(onOpenTtsEnginesAndVoices)
    val currentOpenTtsCache by rememberUpdatedState(onOpenTtsCache)
    val currentOpenBookVoiceCasting by rememberUpdatedState(onOpenBookVoiceCasting)
    val currentOpenChapterSpeechPreview by rememberUpdatedState(onOpenChapterSpeechPreview)
    val currentOpenAiSettings by rememberUpdatedState(onOpenAiSettings)
    val currentOpenGlobalReadAloudSettings by rememberUpdatedState(onOpenGlobalReadAloudSettings)
    val currentVisible by rememberUpdatedState(visible)

    suspend fun collapsePlayer() {
        configVisible = false
        activeNumberConfig = null
        morph.animateTo(0f)
        currentDismiss()
    }

    suspend fun dismissPlayerForStartReadAloud() {
        pendingConfigReturn = null
        configWaitsForPlayer = false
        if (shouldCollapseReadAloudPlayerForStart(
                visible = currentVisible,
                expanded = expanded,
                configVisible = configVisible,
                hasActiveNumberConfig = activeNumberConfig != null,
            )
        ) {
            collapsePlayer()
        } else {
            configVisible = false
            activeNumberConfig = null
        }
    }

    LaunchedEffect(Unit) {
        ReadAloudStartRequestBus.events.collect {
            dismissPlayerForStartReadAloud()
        }
    }

    fun navigateFromPlayer(action: () -> Unit) {
        scope.launch {
            val origin = navRouteTracker.backStack.value
            // 先推目的地再收播放器：等收完再推，中间会露出阅读页一帧
            action()
            val destination = navRouteTracker.backStack.value
            if (destination == origin) return@launch
            pendingConfigReturn = if (configVisible && destination.dropLast(1) == origin) {
                ReadAloudConfigReturn(origin, destination.last())
            } else null
            if (pendingConfigReturn == null) {
                collapsePlayer()
            } else {
                configVisible = false
                activeNumberConfig = null
            }
        }
    }

    fun showNumberConfig(action: ReadAloudPlayerConfigHostAction) {
        configVisible = false
        activeNumberConfig = action
    }

    fun openSpeechPreviewFromState() {
        navigateFromPlayer {
            val state = playerViewModel.uiState.value
            currentOpenChapterSpeechPreview(
                state.bookUrl,
                state.chapterIndex,
                state.currentSegmentId.ifBlank { null },
                // canonical 段落索引作为跨版本稳定回退定位；绝不拿过滤后的展示行号冒充
                state.currentParagraphIndex.takeIf { it >= 0 },
            )
        }
    }

    fun handleHostAction(action: ReadAloudPlayerConfigHostAction) {
        when (action) {
            ReadAloudPlayerConfigHostAction.OpenTtsEnginesAndVoices -> navigateFromPlayer {
                currentOpenTtsEnginesAndVoices(
                    playerViewModel.uiState.value.bookUrl,
                    CloudTtsTab.Voices.ordinal,
                )
            }

            ReadAloudPlayerConfigHostAction.OpenTtsEngines -> navigateFromPlayer {
                currentOpenTtsEnginesAndVoices(
                    playerViewModel.uiState.value.bookUrl,
                    CloudTtsTab.Engines.ordinal,
                )
            }

            ReadAloudPlayerConfigHostAction.OpenTtsCache -> navigateFromPlayer {
                currentOpenTtsCache()
            }

            ReadAloudPlayerConfigHostAction.OpenBookVoiceCasting -> navigateFromPlayer {
                currentOpenBookVoiceCasting(playerViewModel.uiState.value.bookUrl)
            }

            ReadAloudPlayerConfigHostAction.OpenChapterSpeechPreview -> openSpeechPreviewFromState()

            ReadAloudPlayerConfigHostAction.OpenAiSettings -> navigateFromPlayer {
                currentOpenAiSettings()
            }

            ReadAloudPlayerConfigHostAction.OpenPreDownloadNumPicker,
            ReadAloudPlayerConfigHostAction.OpenPreSynthesisConcurrencyPicker,
            ReadAloudPlayerConfigHostAction.OpenParagraphIntervalPicker,
            ReadAloudPlayerConfigHostAction.OpenCacheKeepChaptersPicker -> showNumberConfig(action)
        }
    }

    LaunchedEffect(expanded, visible) {
        if (!visible) {
            configWaitsForPlayer = false
            configVisible = false
            activeNumberConfig = null
        } else if (expanded) {
            if (configWaitsForPlayer) {
                configWaitsForPlayer = false
                configVisible = true
            }
        } else if (!configWaitsForPlayer) {
            configVisible = false
            activeNumberConfig = null
        }
    }
    LaunchedEffect(navBackStack, visible, pendingConfigReturn) {
        val pending = pendingConfigReturn ?: return@LaunchedEffect
        if (ReadAloudStartRequestBus.hasPending()) {
            dismissPlayerForStartReadAloud()
            return@LaunchedEffect
        }
        if (navBackStack.isEmpty()) return@LaunchedEffect
        when {
            navBackStack == pending.origin -> {
                // 快速返回时收起动画可能还在运行，等播放器关闭后再展开。
                if (visible) {
                    collapsePlayer()
                } else {
                    pendingConfigReturn = null
                    configWaitsForPlayer = true
                    currentRestore()
                }
            }
            pending.isInSubRoute(navBackStack) -> {
                // 重建可能发生在退场动画中途，恢复后仍须先让出子页。
                if (visible) collapsePlayer()
            }
            // 登录页和人物详情等嵌套页仍在此次设置流程中。
            else -> pendingConfigReturn = null
        }
    }
    LaunchedEffect(playerViewModel) {
        playerViewModel.effects.collect { effect ->
            when (effect) {
                ReadAloudPlayerEffect.ReturnToClassic -> {
                    pendingConfigReturn = null
                    configWaitsForPlayer = false
                    collapsePlayer()
                    currentSwitch(playerViewModel.uiState.value.bookUrl)
                }

                ReadAloudPlayerEffect.TtsCacheCleared ->
                    context.toastOnUi(R.string.clear_cache_success)

                is ReadAloudPlayerEffect.ShowError -> {
                    if (playerViewModel.claimShowErrorEffect(effect)) {
                        context.toastOnUi(resources.getString(effect.messageRes))
                    }
                }
            }
        }
    }
    val playerVoicePickerData = rememberUnifiedVoicePickerData(
        bookUrl = playerState.bookUrl,
        bookTtsEngine = playerState.activeEngine,
    )
    val playerVoicePreviewController = rememberSavedVoicePreviewController()
    val playerVoiceBrowserScope = rememberCoroutineScope()
    val playerVoiceBrowserController = rememberFishAudioVoiceBrowserController(
        scope = playerVoiceBrowserScope,
        searchVoices = FishAudioVoiceSearch.search,
    )
    val playerVoiceBrowserState by playerVoiceBrowserController.state
        .collectAsStateWithLifecycle()
    val playerVoiceSheetVisible = expanded && playerState.activeSheet == ReadAloudPlayerSheet.Voice
    LaunchedEffect(playerVoiceSheetVisible, playerVoicePickerData.fishEngine?.id) {
        val engine = playerVoicePickerData.fishEngine
        if (playerVoiceSheetVisible && engine != null) {
            playerVoiceBrowserController.open(
                engine = engine,
                mode = FishAudioVoiceBrowserMode.SelectAndLock,
                addedVoiceIds = playerVoicePickerData.savedVoices
                    .mapTo(mutableSetOf()) { it.speakerId },
            )
        } else {
            playerVoiceBrowserController.dismiss()
            playerVoicePreviewController.stop()
        }
    }
    val playerVoiceSelectedSavedId = if (playerVoicePickerData.followsGlobal) {
        null
    } else {
        playerVoicePickerData.selectedVoiceId
    }
    val playerVoicePickerState = UnifiedVoicePickerUiState(
        visible = playerVoiceSheetVisible,
        showFollowGlobal = true,
        followGlobal = playerVoicePickerData.followsGlobal,
        globalDefaultVoiceName = playerVoicePickerData.globalDefaultVoiceName,
        savedVoices = playerVoicePickerData.savedVoices.map { voice ->
            voice.toUnifiedVoiceOption(
                selectedVoiceId = playerVoiceSelectedSavedId,
                globalDefaultVoiceId = playerVoicePickerData.globalDefaultVoiceId,
                engineConfigured = voice.engineId in playerVoicePickerData.configuredEngineIds,
            )
        }.toImmutableList(),
        online = playerVoiceBrowserState.toUnifiedOnlineVoicesUi(),
        savedPreviewVoiceId = playerVoicePreviewController.voiceId,
        savedPreviewPlaying = playerVoicePreviewController.playing,
        gatewayConfigured = playerVoicePickerData.fishEngine != null,
        globalDefaultSpeakerId = playerVoicePickerData.globalDefaultSpeakerId,
    )
    val playerCastCount = rememberBookCastCount(playerState.bookUrl)

    PlayerMorphHost(
        appearance = PlayerMorphAppearance(
            playerState.bookName, playerState.author, playerState.coverPath,
            playerState.sourceOrigin, playerState.bgMode,
        ),
        playerTheme = rememberPlayerThemeOverride(playerState),
        morph = morph,
        visible = visible,
        awaitCapsuleAnchor = awaitCapsuleAnchor,
        predictiveBackEnabled = predictiveBackEnabled,
        backEnabled = !configVisible && activeNumberConfig == null &&
                playerState.activeSheet == null,
        onDismiss = onDismiss,
    ) { onCollapse ->
        ReadAloudPlayerScreenContent(
            state = screenState,
            onIntent = playerViewModel::onIntent,
            onBack = onCollapse,
            onOpenConfig = { configVisible = true },
            onOpenSpeechPreview = { openSpeechPreviewFromState() },
            onRetryAiAnalysis = { ReadAloud.retryAiAnalysis(context) },
            onOpenAiSettings = {
                navigateFromPlayer { currentOpenAiSettings() }
            },
            onOpenVoiceCasting = {
                navigateFromPlayer {
                    currentOpenBookVoiceCasting(playerViewModel.uiState.value.bookUrl)
                }
            },
            onPreCacheChapter = {
                ReadAloud.preCacheChapter(
                    context,
                    screenState.bookUrl,
                    screenState.chapterIndex,
                    touchChapterAccess = true,
                )
            },
            onCancelPreCache = { ReadAloud.cancelPreCacheChapter(context) },
            onClearPreCache = {
                ReadAloud.clearChapterCache(
                    context,
                    screenState.bookUrl,
                    screenState.chapterIndex,
                )
            },
            voicePickerState = playerVoicePickerState,
            onVoicePickerIntent = { intent ->
                when (intent) {
                    UnifiedVoicePickerIntent.Dismiss ->
                        playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                    UnifiedVoicePickerIntent.FollowGlobalSelected -> {
                        playerViewModel.selectBookNarratorVoice(playerState.bookUrl, null)
                        playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                    }
                    is UnifiedVoicePickerIntent.SelectSavedVoice -> {
                        playerViewModel.selectBookNarratorVoice(
                            playerState.bookUrl,
                            intent.voiceId,
                        )
                        playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                    }
                    is UnifiedVoicePickerIntent.SelectOnlineVoice -> {
                        val engineId = playerVoicePickerData.fishEngine?.id
                        if (!engineId.isNullOrBlank()) {
                            playerViewModel.selectBookNarratorFishVoice(
                                playerState.bookUrl,
                                engineId,
                                intent.item.descriptor,
                            )
                            playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                        } else {
                            playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                            navigateFromPlayer { currentOpenGlobalReadAloudSettings() }
                        }
                    }
                    is UnifiedVoicePickerIntent.ToggleSavedPreview -> {
                        val option = playerVoicePickerData.savedVoices
                            .firstOrNull { it.id == intent.voiceId }
                        if (option != null) {
                            playerVoicePreviewController.toggle(
                                option.toUnifiedVoiceOption(
                                    selectedVoiceId = playerVoiceSelectedSavedId,
                                    globalDefaultVoiceId = playerVoicePickerData.globalDefaultVoiceId,
                                    engineConfigured = option.engineId in playerVoicePickerData.configuredEngineIds,
                                )
                            )
                        }
                    }
                    is UnifiedVoicePickerIntent.QueryChanged ->
                        playerVoiceBrowserController.onIntent(
                            FishAudioVoiceBrowserIntent.QueryChanged(intent.query)
                        )
                    is UnifiedVoicePickerIntent.SelectFilter ->
                        playerVoiceBrowserController.onIntent(
                            FishAudioVoiceBrowserIntent.SelectFilter(intent.filter)
                        )
                    UnifiedVoicePickerIntent.Retry ->
                        playerVoiceBrowserController.onIntent(FishAudioVoiceBrowserIntent.Retry)
                    UnifiedVoicePickerIntent.LoadMore ->
                        playerVoiceBrowserController.onIntent(FishAudioVoiceBrowserIntent.LoadMore)
                    is UnifiedVoicePickerIntent.ToggleOnlinePreview ->
                        playerVoiceBrowserController.onIntent(
                            FishAudioVoiceBrowserIntent.TogglePreview(intent.voiceId)
                        )
                    is UnifiedVoicePickerIntent.SelectTab -> {
                        if (intent.tab == UnifiedVoicePickerTab.Mine) {
                            playerVoiceBrowserController.stopPreview()
                        } else {
                            playerVoicePreviewController.stop()
                        }
                    }
                    UnifiedVoicePickerIntent.OpenGatewaySettings -> {
                        playerViewModel.onIntent(ReadAloudPlayerIntent.DismissSheet)
                        navigateFromPlayer { currentOpenGlobalReadAloudSettings() }
                    }
                }
            },
        )
    }
    LaunchedEffect(expanded, configVisible, playerState.bookUrl, playerState.chapterIndex) {
        if (expanded && configVisible &&
            playerState.bookUrl.isNotBlank() && playerState.chapterIndex >= 0
        ) {
            ReadAloud.probeChapterCache(
                context,
                playerState.bookUrl,
                playerState.chapterIndex,
            )
        }
    }
    BookReadAloudSheetHost(
        state = BookReadAloudSheetUiState(
            visible = expanded && configVisible,
            bookName = playerState.bookName,
            chapterIndex = playerState.chapterIndex,
            castCount = playerCastCount,
            preCache = screenState.preCache,
            speed = playerState.speed,
            timerMode = playerState.timerMode,
            timerMinutes = playerState.timerMinutes,
            timerChapters = playerState.timerChapters,
            finishCurrentChapterAfterTimer = playerState.finishCurrentChapterAfterTimer,
            isFullscreenHost = true,
        ),
        bookUrl = playerState.bookUrl,
        bookTtsEngine = playerState.activeEngine,
        onIntent = { intent ->
            when (intent) {
                BookReadAloudSheetIntent.Dismiss -> configVisible = false
                BookReadAloudSheetIntent.OpenNarratorPicker -> Unit
                BookReadAloudSheetIntent.OpenVoiceCasting -> navigateFromPlayer {
                    currentOpenBookVoiceCasting(playerViewModel.uiState.value.bookUrl)
                }
                BookReadAloudSheetIntent.OpenSpeechPreview -> openSpeechPreviewFromState()
                BookReadAloudSheetIntent.PreCacheChapter -> {
                    if (playerState.bookUrl.isNotBlank() && playerState.chapterIndex >= 0) {
                        ReadAloud.preCacheChapter(
                            context,
                            playerState.bookUrl,
                            playerState.chapterIndex,
                            touchChapterAccess = true,
                        )
                    }
                }
                BookReadAloudSheetIntent.CancelPreCache ->
                    ReadAloud.cancelPreCacheChapter(context)
                BookReadAloudSheetIntent.ClearChapterCache -> {
                    if (playerState.bookUrl.isNotBlank() && playerState.chapterIndex >= 0) {
                        ReadAloud.clearChapterCache(
                            context,
                            playerState.bookUrl,
                            playerState.chapterIndex,
                        )
                    }
                }
                is BookReadAloudSheetIntent.SetSpeed ->
                    playerViewModel.onIntent(ReadAloudPlayerIntent.SetSpeed(intent.value))
                is BookReadAloudSheetIntent.SetTimerMode ->
                    playerViewModel.onIntent(ReadAloudPlayerIntent.SetTimerMode(intent.value))
                is BookReadAloudSheetIntent.SetTimerMinutes ->
                    playerViewModel.onIntent(ReadAloudPlayerIntent.SetTimer(intent.value))
                is BookReadAloudSheetIntent.SetTimerChapters ->
                    playerViewModel.onIntent(ReadAloudPlayerIntent.SetTimerChapters(intent.value))
                is BookReadAloudSheetIntent.SetFinishCurrentChapterAfterTimer ->
                    playerViewModel.onIntent(
                        ReadAloudPlayerIntent.SetFinishCurrentChapterAfterTimer(intent.value)
                    )
                BookReadAloudSheetIntent.OpenFullscreenPlayer -> {
                    configVisible = false
                }
                BookReadAloudSheetIntent.SwitchToClassicPanel -> {
                    configVisible = false
                    playerViewModel.onIntent(ReadAloudPlayerIntent.SwitchToClassic)
                }
                BookReadAloudSheetIntent.OpenGlobalSettings -> navigateFromPlayer {
                    currentOpenGlobalReadAloudSettings()
                }
            }
        },
        onSelectFollowGlobal = {
            playerViewModel.selectBookNarratorVoice(playerState.bookUrl, null)
        },
        onSelectSavedVoice = { voiceId ->
            playerViewModel.selectBookNarratorVoice(playerState.bookUrl, voiceId)
        },
        onSelectOnlineVoice = { engineId, descriptor ->
            playerViewModel.selectBookNarratorFishVoice(
                playerState.bookUrl,
                engineId,
                descriptor,
            )
        },
        onOpenGlobalSettings = {
            navigateFromPlayer { currentOpenGlobalReadAloudSettings() }
        },
    )

    val dismissNumberConfig = {
        activeNumberConfig = null
        configVisible = true
    }
    ReadAloudNumberConfigSheet(
        show = expanded &&
                activeNumberConfig == ReadAloudPlayerConfigHostAction.OpenPreDownloadNumPicker,
        title = stringResource(R.string.read_aloud_preload),
        description = stringResource(
            R.string.read_aloud_preload_summary,
            settingsState.preDownloadNum,
        ),
        value = settingsState.preDownloadNum,
        defaultValue = 10,
        valueRange = 0f..100f,
        onValueChange = {
            playerViewModel.onConfigIntent(ReadAloudConfigOption.PreDownloadNum, intValue = it)
        },
        onDismissRequest = dismissNumberConfig,
    )
    ReadAloudNumberConfigSheet(
        show = expanded && activeNumberConfig ==
                ReadAloudPlayerConfigHostAction.OpenPreSynthesisConcurrencyPicker,
        title = stringResource(R.string.tts_pre_synthesis_concurrency),
        description = stringResource(
            R.string.tts_pre_synthesis_concurrency_summary,
            settingsState.preSynthesisConcurrency,
        ),
        value = settingsState.preSynthesisConcurrency,
        defaultValue = 3,
        valueRange = 1f..8f,
        onValueChange = {
            playerViewModel.onConfigIntent(
                ReadAloudConfigOption.PreSynthesisConcurrency,
                intValue = it,
            )
        },
        onDismissRequest = dismissNumberConfig,
    )
    ReadAloudNumberConfigSheet(
        show = expanded &&
                activeNumberConfig == ReadAloudPlayerConfigHostAction.OpenParagraphIntervalPicker,
        title = stringResource(R.string.tts_paragraph_interval),
        description = stringResource(
            R.string.tts_paragraph_interval_summary,
            settingsState.readAloudParagraphInterval,
        ),
        value = settingsState.readAloudParagraphInterval,
        defaultValue = 0,
        valueRange = 0f..5000f,
        onValueChange = {
            playerViewModel.onConfigIntent(ReadAloudConfigOption.ParagraphInterval, intValue = it)
        },
        onDismissRequest = dismissNumberConfig,
    )
    ReadAloudNumberConfigSheet(
        show = expanded &&
                activeNumberConfig == ReadAloudPlayerConfigHostAction.OpenCacheKeepChaptersPicker,
        title = stringResource(R.string.audio_cache_clean_time),
        description = stringResource(
            R.string.audio_cache_clean_time_summary,
            settingsState.audioCacheKeepChapters,
        ),
        value = settingsState.audioCacheKeepChapters,
        defaultValue = io.legado.app.domain.model.settings.ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT,
        valueRange = io.legado.app.domain.model.settings.ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN.toFloat()..
            io.legado.app.domain.model.settings.ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX.toFloat(),
        onValueChange = {
            playerViewModel.onConfigIntent(ReadAloudConfigOption.AudioCacheKeepChapters, intValue = it)
        },
        onDismissRequest = dismissNumberConfig,
    )
}
