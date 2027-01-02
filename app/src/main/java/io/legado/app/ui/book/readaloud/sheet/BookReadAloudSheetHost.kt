package io.legado.app.ui.book.readaloud.sheet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.help.readaloud.playback.FishAudioVoiceSearch
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerIntent
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerSheet
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerUiState
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerTab
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserIntent
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserMode
import io.legado.app.ui.book.readaloud.cloudtts.rememberFishAudioVoiceBrowserController
import io.legado.app.ui.book.readaloud.rememberSavedVoicePreviewController
import io.legado.app.ui.book.readaloud.rememberUnifiedVoicePickerData
import io.legado.app.ui.book.readaloud.toUnifiedVoiceOption
import io.legado.app.ui.book.readaloud.toUnifiedOnlineVoicesUi
import kotlinx.collections.immutable.toImmutableList
import org.koin.compose.koinInject

@Composable
fun BookReadAloudSheetHost(
    state: BookReadAloudSheetUiState,
    onIntent: (BookReadAloudSheetIntent) -> Unit,
    bookUrl: String,
    bookTtsEngine: String?,
    onSelectFollowGlobal: () -> Unit,
    onSelectSavedVoice: (String) -> Unit,
    onSelectOnlineVoice: (engineId: String, descriptor: CloudTtsVoiceDescriptor) -> Unit,
    onOpenGlobalSettings: () -> Unit = {},
) {
    var pickerVisible by remember { mutableStateOf(false) }
    val pickerData = rememberUnifiedVoicePickerData(
        bookUrl = bookUrl,
        bookTtsEngine = bookTtsEngine,
    )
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
    val effectiveFollowsGlobal = pickerData.followsGlobal
    val effectiveNarratorName = if (effectiveFollowsGlobal) {
        ""
    } else {
        pickerData.savedVoices.firstOrNull { it.id == pickerData.selectedVoiceId }
            ?.displayName
            .orEmpty()
    }
    val bookKnowledgeGateway: BookKnowledgeGateway = koinInject()
    val activeCharacterCount by produceState(
        initialValue = 0,
        key1 = bookUrl,
        key2 = bookKnowledgeGateway,
    ) {
        if (bookUrl.isBlank()) {
            value = 0
        } else {
            runCatching {
                bookKnowledgeGateway.observeCharacterProfiles(bookUrl).collect { profiles ->
                    value = profiles.count { it.status == BookCharacterProfile.STATUS_ACTIVE }
                }
            }
        }
    }
    val effectiveState = state.copy(
        narratorFollowsGlobal = effectiveFollowsGlobal,
        narratorVoiceName = effectiveNarratorName,
        globalDefaultVoiceName = pickerData.globalDefaultVoiceName,
        castTotalCount = activeCharacterCount,
    )
    BookReadAloudSheet(
        state = effectiveState,
        onIntent = { intent ->
            if (intent == BookReadAloudSheetIntent.OpenNarratorPicker) {
                pickerVisible = true
            } else {
                onIntent(intent)
            }
        },
    )
    val selectedSavedId = if (effectiveFollowsGlobal) null else pickerData.selectedVoiceId
    UnifiedVoicePickerSheet(
        state = UnifiedVoicePickerUiState(
            visible = pickerVisible,
            showFollowGlobal = true,
            followGlobal = effectiveFollowsGlobal,
            globalDefaultVoiceName = pickerData.globalDefaultVoiceName,
            savedVoices = pickerData.savedVoices.map { voice ->
                voice.toUnifiedVoiceOption(
                    selectedVoiceId = selectedSavedId,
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
        title = stringResource(R.string.voice_picker_title_book),
        onIntent = { intent ->
            when (intent) {
                UnifiedVoicePickerIntent.Dismiss -> pickerVisible = false
                UnifiedVoicePickerIntent.FollowGlobalSelected -> {
                    onSelectFollowGlobal()
                    pickerVisible = false
                }
                is UnifiedVoicePickerIntent.SelectSavedVoice -> {
                    onSelectSavedVoice(intent.voiceId)
                    pickerVisible = false
                }
                is UnifiedVoicePickerIntent.SelectOnlineVoice -> {
                    val engineId = pickerData.fishEngine?.id
                    if (!engineId.isNullOrBlank()) {
                        onSelectOnlineVoice(engineId, intent.item.descriptor)
                        pickerVisible = false
                    } else {
                        pickerVisible = false
                        onOpenGlobalSettings()
                    }
                }
                is UnifiedVoicePickerIntent.ToggleSavedPreview -> {
                    val option = pickerData.savedVoices.firstOrNull { it.id == intent.voiceId }
                    if (option != null) {
                        previewController.toggle(
                            option.toUnifiedVoiceOption(
                                selectedVoiceId = selectedSavedId,
                                globalDefaultVoiceId = pickerData.globalDefaultVoiceId,
                                engineConfigured = option.engineId in pickerData.configuredEngineIds,
                            )
                        )
                    }
                }
                is UnifiedVoicePickerIntent.QueryChanged ->
                    browserController.onIntent(
                        FishAudioVoiceBrowserIntent.QueryChanged(intent.query)
                    )
                is UnifiedVoicePickerIntent.SelectFilter ->
                    browserController.onIntent(
                        FishAudioVoiceBrowserIntent.SelectFilter(intent.filter)
                    )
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
                    onOpenGlobalSettings()
                }
            }
        },
    )
}

internal fun countConfiguredBookCharacters(bindings: List<BookVoiceBinding>): Int =
    bindings.asSequence()
        .filter {
            it.subjectType == BookVoiceBinding.SUBJECT_CHARACTER &&
                it.voiceId.isNotBlank()
        }
        .map { it.subjectId }
        .distinct()
        .count()

@Composable
fun rememberBookCastCount(bookUrl: String): Int {
    val voiceGateway: ReadAloudVoiceGateway = koinInject()
    val bindings by produceState(
        initialValue = emptyList<BookVoiceBinding>(),
        key1 = bookUrl,
        key2 = voiceGateway,
    ) {
        if (bookUrl.isBlank()) {
            value = emptyList()
        } else {
            runCatching {
                voiceGateway.observeBindings(bookUrl).collect { value = it }
            }
        }
    }
    return countConfiguredBookCharacters(bindings)
}
