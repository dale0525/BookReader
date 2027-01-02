package io.legado.app.ui.book.readaloud.global

import android.content.ClipData
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.FishAudioVoiceSearch
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerIntent
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerSheet
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerTab
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerUiState
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsDialog
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsEffect
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsIntent
import io.legado.app.ui.book.readaloud.cloudtts.CloudTtsViewModel
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserIntent
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserMode
import io.legado.app.ui.book.readaloud.cloudtts.rememberFishAudioVoiceBrowserController
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerEffect
import io.legado.app.ui.book.readaloud.player.ReadAloudPlayerViewModel
import io.legado.app.ui.book.readaloud.rememberSavedVoicePreviewController
import io.legado.app.ui.book.readaloud.rememberUnifiedVoicePickerData
import io.legado.app.ui.book.readaloud.toUnifiedVoiceOption
import io.legado.app.ui.book.readaloud.toUnifiedOnlineVoicesUi
import io.legado.app.ui.book.read.sheet.ReadAloudNumberConfigSheet
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.koin.androidx.compose.koinViewModel

@Composable
fun GlobalReadAloudSettingsRouteScreen(
    onBackClick: () -> Unit,
    onOpenVoiceLibrary: () -> Unit,
    onOpenAiSettings: () -> Unit,
    onOpenTtsCache: () -> Unit,
    onOpenGlobalDefaultCasting: () -> Unit = {},
) {
    val viewModel: GlobalReadAloudSettingsViewModel = koinViewModel()
    val cloudTtsViewModel: CloudTtsViewModel = koinViewModel()
    val playerViewModel: ReadAloudPlayerViewModel = koinInject()
    val baseState by viewModel.uiState.collectAsStateWithLifecycle()
    val cloudState by cloudTtsViewModel.uiState.collectAsStateWithLifecycle()
    val state = baseState.copy(fish = cloudState.fishAudio)
    var pickerVisible by remember { mutableStateOf(false) }
    var numberSheet by remember { mutableStateOf<NumberSheetKind?>(null) }
    var focusGatewayRequest by remember { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val effectScope = rememberCoroutineScope()
    LaunchedEffect(cloudTtsViewModel) {
        cloudTtsViewModel.effects.collect { effect ->
            when (effect) {
                is CloudTtsEffect.ShowToast -> snackbarHostState.showSnackbar(effect.message)
                is CloudTtsEffect.CopyText -> {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText("cloud_tts_error", effect.text))
                    )
                    snackbarHostState.showSnackbar(effect.message)
                }
                else -> Unit
            }
        }
    }
    val activeCloudError = cloudState.activeDialog as? CloudTtsDialog.Error
    LaunchedEffect(activeCloudError?.message) {
        val message = activeCloudError?.message ?: return@LaunchedEffect
        effectScope.launch { snackbarHostState.showSnackbar(message) }
        cloudTtsViewModel.onIntent(CloudTtsIntent.DismissError)
    }
    LaunchedEffect(playerViewModel) {
        playerViewModel.effects.collect { effect ->
            when (effect) {
                is ReadAloudPlayerEffect.ShowError -> {
                    if (playerViewModel.claimShowErrorEffect(effect)) {
                        snackbarHostState.showSnackbar(resources.getString(effect.messageRes))
                    }
                }
                else -> Unit
            }
        }
    }
    val pickerData = rememberUnifiedVoicePickerData(bookUrl = "", bookTtsEngine = null)
    val previewController = rememberSavedVoicePreviewController()
    val browserScope = rememberCoroutineScope()
    val browserController = rememberFishAudioVoiceBrowserController(
        scope = browserScope,
        searchVoices = FishAudioVoiceSearch.search,
    )
    val browserState by browserController.state.collectAsStateWithLifecycle()
    LaunchedEffect(pickerVisible, pickerData.fishEngine?.id) {
        val engine = pickerData.fishEngine
        if (pickerVisible && engine != null) {
            browserController.open(
                engine = engine,
                mode = FishAudioVoiceBrowserMode.SelectAndLock,
                addedVoiceIds = pickerData.savedVoices.mapTo(mutableSetOf()) { it.speakerId },
            )
        } else {
            browserController.dismiss()
            previewController.stop()
        }
    }
    GlobalReadAloudSettingsScreen(
        state = state,
        onBackClick = onBackClick,
        snackbarHostState = snackbarHostState,
        focusGatewayRequest = focusGatewayRequest,
        onIntent = { intent ->
            when (intent) {
                is GlobalReadAloudSettingsIntent.UpdateBaseUrl ->
                    cloudTtsViewModel.onIntent(CloudTtsIntent.UpdateFishAudioBaseUrl(intent.value))
                is GlobalReadAloudSettingsIntent.UpdateApiKey ->
                    cloudTtsViewModel.onIntent(CloudTtsIntent.UpdateFishAudioApiKey(intent.value))
                is GlobalReadAloudSettingsIntent.SelectModel ->
                    cloudTtsViewModel.onIntent(CloudTtsIntent.SelectFishAudioModel(intent.model))
                is GlobalReadAloudSettingsIntent.SetCustomModelExpanded ->
                    cloudTtsViewModel.onIntent(
                        CloudTtsIntent.SetFishAudioCustomModelExpanded(intent.expanded)
                    )
                GlobalReadAloudSettingsIntent.TestConnection ->
                    cloudTtsViewModel.onIntent(CloudTtsIntent.TestFishAudioConnection)
                GlobalReadAloudSettingsIntent.OpenNarratorPicker -> {
                    pickerVisible = true
                }
                GlobalReadAloudSettingsIntent.OpenVoiceLibrary -> onOpenVoiceLibrary()
                GlobalReadAloudSettingsIntent.OpenGlobalDefaultCasting -> onOpenGlobalDefaultCasting()
                GlobalReadAloudSettingsIntent.OpenAiModel -> onOpenAiSettings()
                GlobalReadAloudSettingsIntent.OpenCacheManagement -> {
                    viewModel.onIntent(intent)
                    onOpenTtsCache()
                }
                GlobalReadAloudSettingsIntent.OpenPreDownloadNumPicker -> {
                    numberSheet = NumberSheetKind.PreDownload
                }
                GlobalReadAloudSettingsIntent.OpenParagraphIntervalPicker -> {
                    numberSheet = NumberSheetKind.ParagraphInterval
                }
                GlobalReadAloudSettingsIntent.OpenCacheKeepChaptersPicker -> {
                    numberSheet = NumberSheetKind.CacheKeepChapters
                }
                GlobalReadAloudSettingsIntent.FocusGatewayConfig -> {
                    focusGatewayRequest += 1
                    viewModel.onIntent(intent)
                }
                else -> viewModel.onIntent(intent)
            }
        },
    )
    when (numberSheet) {
        NumberSheetKind.PreDownload -> {
            ReadAloudNumberConfigSheet(
                show = true,
                title = stringResource(R.string.global_read_aloud_preload),
                description = stringResource(R.string.global_read_aloud_preload_summary),
                value = state.preDownloadNum,
                defaultValue = 10,
                valueRange = ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MIN.toFloat()..
                    ReadAloudSettings.AUDIO_PRE_DOWNLOAD_NUM_MAX.toFloat(),
                onValueChange = {
                    viewModel.onIntent(GlobalReadAloudSettingsIntent.SetPreDownloadNum(it))
                },
                onDismissRequest = { numberSheet = null },
            )
        }
        NumberSheetKind.ParagraphInterval -> {
            ReadAloudNumberConfigSheet(
                show = true,
                title = stringResource(R.string.global_read_aloud_paragraph_interval),
                description = stringResource(R.string.global_read_aloud_paragraph_interval_summary),
                value = state.paragraphInterval,
                defaultValue = 0,
                valueRange = 0f..2000f,
                onValueChange = {
                    viewModel.onIntent(GlobalReadAloudSettingsIntent.SetParagraphInterval(it))
                },
                onDismissRequest = { numberSheet = null },
            )
        }
        NumberSheetKind.CacheKeepChapters -> {
            ReadAloudNumberConfigSheet(
                show = true,
                title = stringResource(R.string.audio_cache_clean_time),
                description = stringResource(
                    R.string.audio_cache_clean_time_summary,
                    state.cacheKeepChapters,
                ),
                value = state.cacheKeepChapters,
                defaultValue = ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT,
                valueRange = ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MIN.toFloat()..
                    ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_MAX.toFloat(),
                onValueChange = {
                    viewModel.onIntent(GlobalReadAloudSettingsIntent.SetCacheKeepChapters(it))
                },
                onDismissRequest = { numberSheet = null },
            )
        }
        null -> Unit
    }
    UnifiedVoicePickerSheet(
        state = UnifiedVoicePickerUiState(
            visible = pickerVisible,
            showFollowGlobal = false,
            followGlobal = false,
            globalDefaultVoiceName = pickerData.globalDefaultVoiceName,
            savedVoices = pickerData.savedVoices.map { voice ->
                voice.toUnifiedVoiceOption(
                    selectedVoiceId = pickerData.selectedVoiceId,
                    globalDefaultVoiceId = pickerData.globalDefaultVoiceId,
                    engineConfigured = voice.engineId in pickerData.configuredEngineIds,
                )
            }.toImmutableList(),
            online = browserState.toUnifiedOnlineVoicesUi(),
            savedPreviewVoiceId = previewController.voiceId,
            savedPreviewPlaying = previewController.playing,
            gatewayConfigured = pickerData.fishEngine != null,
            globalDefaultSpeakerId = pickerData.globalDefaultSpeakerId,
        ),
        title = stringResource(R.string.voice_picker_title_global),
        onIntent = { intent ->
            when (intent) {
                UnifiedVoicePickerIntent.Dismiss -> pickerVisible = false
                UnifiedVoicePickerIntent.FollowGlobalSelected -> Unit
                is UnifiedVoicePickerIntent.SelectSavedVoice -> {
                    playerViewModel.selectGlobalDefaultVoice(intent.voiceId)
                    pickerVisible = false
                }
                is UnifiedVoicePickerIntent.SelectOnlineVoice -> {
                    val engineId = pickerData.fishEngine?.id
                    if (!engineId.isNullOrBlank()) {
                        playerViewModel.selectGlobalDefaultFishVoice(
                            engineId,
                            intent.item.descriptor,
                        )
                        pickerVisible = false
                    } else {
                        pickerVisible = false
                        focusGatewayRequest += 1
                        viewModel.onIntent(GlobalReadAloudSettingsIntent.FocusGatewayConfig)
                    }
                }
                is UnifiedVoicePickerIntent.ToggleSavedPreview -> {
                    val option = pickerData.savedVoices.firstOrNull { it.id == intent.voiceId }
                    if (option != null) {
                        previewController.toggle(
                            option.toUnifiedVoiceOption(
                                selectedVoiceId = pickerData.selectedVoiceId,
                                globalDefaultVoiceId = pickerData.globalDefaultVoiceId,
                                engineConfigured = option.engineId in pickerData.configuredEngineIds,
                            )
                        )
                    }
                }
                is UnifiedVoicePickerIntent.QueryChanged ->
                    browserController.onIntent(FishAudioVoiceBrowserIntent.QueryChanged(intent.query))
                is UnifiedVoicePickerIntent.SelectFilter ->
                    browserController.onIntent(FishAudioVoiceBrowserIntent.SelectFilter(intent.filter))
                UnifiedVoicePickerIntent.Retry ->
                    browserController.onIntent(FishAudioVoiceBrowserIntent.Retry)
                UnifiedVoicePickerIntent.LoadMore ->
                    browserController.onIntent(FishAudioVoiceBrowserIntent.LoadMore)
                is UnifiedVoicePickerIntent.ToggleOnlinePreview ->
                    browserController.onIntent(
                        FishAudioVoiceBrowserIntent.TogglePreview(intent.voiceId)
                    )
                is UnifiedVoicePickerIntent.SelectTab -> {
                    if (intent.tab == UnifiedVoicePickerTab.Mine) {
                        browserController.stopPreview()
                    } else {
                        previewController.stop()
                    }
                }
                UnifiedVoicePickerIntent.OpenGatewaySettings -> {
                    pickerVisible = false
                    focusGatewayRequest += 1
                    viewModel.onIntent(GlobalReadAloudSettingsIntent.FocusGatewayConfig)
                }
            }
        },
    )
}

private enum class NumberSheetKind { PreDownload, ParagraphInterval, CacheKeepChapters }
