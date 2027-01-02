package io.legado.app.ui.book.readaloud.global

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.R
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.GlobalVoiceBinding
import io.legado.app.ui.book.readaloud.UnifiedVoiceOptionUi
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerIntent
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerSheet
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerTab
import io.legado.app.ui.book.readaloud.UnifiedVoicePickerUiState
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserIntent
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserMode
import io.legado.app.ui.book.readaloud.cloudtts.rememberFishAudioVoiceBrowserController
import io.legado.app.ui.book.readaloud.rememberSavedVoicePreviewController
import io.legado.app.ui.book.readaloud.toUnifiedOnlineVoicesUi
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.button.SecondaryButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import androidx.compose.ui.platform.LocalContext
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalDefaultCastingScreen(
    state: GlobalDefaultCastingUiState,
    onIntent: (GlobalDefaultCastingIntent) -> Unit,
    effects: Flow<GlobalDefaultCastingEffect>,
    onBack: () -> Unit,
    onOpenGlobalSettings: () -> Unit = {},
    fishEngine: CloudTtsEngine? = null,
    configuredEngineIds: ImmutableSet<String> = persistentSetOf(),
) {
    val context = LocalContext.current
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()

    LaunchedEffect(effects) {
        effects.collectLatest { effect ->
            when (effect) {
                is GlobalDefaultCastingEffect.ShowToast -> context.toastOnUi(effect.message)
            }
        }
    }

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.global_default_casting_title),
                navigationIcon = { TopBarNavigationButton(onClick = onBack) },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("global_default_casting_list"),
            contentPadding = adaptiveContentPadding(
                top = paddingValues.calculateTopPadding(),
                bottom = paddingValues.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "summary", contentType = "intro") {
                AppText(
                    text = stringResource(R.string.global_default_casting_screen_summary),
                    style = LegadoTheme.typography.bodyMedium,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    softWrap = true,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            items(
                items = state.slots,
                key = { it.subject },
                contentType = { "global_casting_slot" },
            ) { slot ->
                GlobalCastingSlotCard(
                    slot = slot,
                    onOpenPicker = { onIntent(GlobalDefaultCastingIntent.OpenPicker(slot.subject)) },
                    onClear = { onIntent(GlobalDefaultCastingIntent.ClearSlotVoice(slot.subject)) },
                )
            }
        }
    }

    GlobalDefaultVoicePicker(
        state = state,
        onIntent = onIntent,
        onOpenGlobalSettings = onOpenGlobalSettings,
        fishEngine = fishEngine,
        configuredEngineIds = configuredEngineIds,
    )
}

@Composable
private fun GlobalCastingSlotCard(
    slot: GlobalDefaultCastingSlotUi,
    onOpenPicker: () -> Unit,
    onClear: () -> Unit,
) {
    val title = globalSlotTitle(slot.subject)
    val clearDesc = stringResource(R.string.global_default_casting_clear_desc, title)
    val voiceText = when {
        slot.hasBinding && slot.voiceAvailable -> slot.voiceName.ifBlank {
            stringResource(R.string.voice_not_assigned)
        }
        slot.hasBinding && slot.voiceName.isNotBlank() -> {
            stringResource(R.string.voice_unavailable_named, slot.voiceName)
        }
        slot.hasBinding -> stringResource(R.string.voice_unavailable)
        else -> stringResource(R.string.voice_not_assigned)
    }
    GlassCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("global_casting_slot_${slot.subject}"),
        onClick = onOpenPicker,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = {
                    AppIcon(
                        imageVector = if (slot.subject == GlobalVoiceBinding.SUBJECT_NARRATOR) {
                            Icons.AutoMirrored.Filled.MenuBook
                        } else {
                            Icons.Default.RecordVoiceOver
                        },
                        contentDescription = null,
                    )
                },
                supportingContent = {
                    AppText(
                        text = voiceText,
                        style = LegadoTheme.typography.bodySmall,
                        color = if (slot.hasBinding && !slot.voiceAvailable) {
                            LegadoTheme.colorScheme.error
                        } else {
                            LegadoTheme.colorScheme.primary
                        },
                        softWrap = true,
                        modifier = Modifier.testTag("global_slot_voice_${slot.subject}"),
                    )
                },
            ) {
                AppText(text = title, softWrap = true)
            }
            if (slot.subject != GlobalVoiceBinding.SUBJECT_NARRATOR && slot.hasBinding) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End),
                ) {
                    SecondaryButton(
                        onClick = onClear,
                        text = stringResource(R.string.clear),
                        modifier = Modifier
                            .testTag("clear_global_slot_${slot.subject}")
                            .semantics { contentDescription = clearDesc },
                    )
                }
            }
        }
    }
}

@Composable
private fun globalSlotTitle(subject: String): String = stringResource(
    when (subject) {
        GlobalVoiceBinding.SUBJECT_NARRATOR -> R.string.global_default_casting_slot_narrator
        GlobalVoiceBinding.SUBJECT_UNKNOWN_MALE -> R.string.global_default_casting_slot_male
        GlobalVoiceBinding.SUBJECT_UNKNOWN_FEMALE -> R.string.global_default_casting_slot_female
        else -> R.string.global_default_casting_slot_unknown
    }
)

@Composable
private fun GlobalDefaultVoicePicker(
    state: GlobalDefaultCastingUiState,
    onIntent: (GlobalDefaultCastingIntent) -> Unit,
    onOpenGlobalSettings: () -> Unit,
    fishEngine: CloudTtsEngine?,
    configuredEngineIds: Set<String>,
) {
    val editingSubject = state.editingSubject
    val targetSlot = state.slots.firstOrNull { it.subject == editingSubject }
    val previewController = rememberSavedVoicePreviewController()
    val browserScope = rememberCoroutineScope()
    val browserController = rememberFishAudioVoiceBrowserController(
        scope = browserScope,
        searchVoices = io.legado.app.help.readaloud.playback.FishAudioVoiceSearch.search,
    )
    val browserState by browserController.state.collectAsStateWithLifecycle()

    LaunchedEffect(editingSubject, fishEngine?.id) {
        val engine = fishEngine
        if (editingSubject != null && engine != null) {
            browserController.open(
                engine = engine,
                mode = FishAudioVoiceBrowserMode.SelectAndLock,
            )
        } else {
            browserController.dismiss()
            previewController.stop()
        }
    }

    val pickerOptions = remember(state.voices, targetSlot?.voiceId, configuredEngineIds) {
        state.voices.map { voice ->
            val engineConfigured = voice.engineId in configuredEngineIds
            UnifiedVoiceOptionUi(
                id = voice.id,
                name = voice.name,
                subtitle = voice.engineName,
                sampleAudioUrl = voice.sampleAudioUrl,
                isGlobalDefault = false,
                selected = targetSlot?.voiceId == voice.id,
                selectable = voice.selectable && engineConfigured,
                engineConfigured = engineConfigured,
            )
        }.toImmutableList()
    }

    UnifiedVoicePickerSheet(
        state = UnifiedVoicePickerUiState(
            visible = editingSubject != null,
            showFollowGlobal = false,
            followGlobal = false,
            savedVoices = pickerOptions,
            online = browserState.toUnifiedOnlineVoicesUi(),
            savedPreviewVoiceId = previewController.voiceId,
            savedPreviewPlaying = previewController.playing,
            gatewayConfigured = fishEngine != null,
        ),
        title = targetSlot?.let { globalSlotTitle(it.subject) }
            ?: stringResource(R.string.voice_picker_title),
        onIntent = { intent ->
            val subject = editingSubject
            when (intent) {
                UnifiedVoicePickerIntent.Dismiss -> {
                    onIntent(GlobalDefaultCastingIntent.ClosePicker)
                }
                UnifiedVoicePickerIntent.FollowGlobalSelected -> {
                    onIntent(GlobalDefaultCastingIntent.ClosePicker)
                }
                is UnifiedVoicePickerIntent.SelectSavedVoice -> {
                    if (subject != null) {
                        onIntent(
                            GlobalDefaultCastingIntent.SetSlotVoice(subject, intent.voiceId)
                        )
                    }
                }
                is UnifiedVoicePickerIntent.SelectOnlineVoice -> {
                    val engine = fishEngine
                    if (subject != null && engine != null) {
                        onIntent(
                            GlobalDefaultCastingIntent.AddAndSelectFishVoice(
                                subject = subject,
                                engineId = engine.id,
                                descriptor = intent.item.descriptor,
                            )
                        )
                    } else {
                        onIntent(GlobalDefaultCastingIntent.ClosePicker)
                        onOpenGlobalSettings()
                    }
                }
                is UnifiedVoicePickerIntent.ToggleSavedPreview -> {
                    pickerOptions.firstOrNull { it.id == intent.voiceId }?.let {
                        previewController.toggle(it)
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
                    onIntent(GlobalDefaultCastingIntent.ClosePicker)
                    onOpenGlobalSettings()
                }
            }
        },
    )
}
