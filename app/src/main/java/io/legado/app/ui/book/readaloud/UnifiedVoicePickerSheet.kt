package io.legado.app.ui.book.readaloud

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.R
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.help.readaloud.playback.PreviewAudioPlayer
import io.legado.app.help.readaloud.playback.isReadAloudGatewayConfigured
import io.legado.app.help.readaloud.playback.resolveSelectableReadAloudGateway
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioPreviewState
import io.legado.app.ui.book.readaloud.cloudtts.buildManualFishAudioVoiceItem
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceBrowserUi
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceError
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceFilter
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioVoiceItemUi
import io.legado.app.ui.book.readaloud.player.isReadAloudVoiceSelected
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.SearchBar
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.alert.AppAlertDialog
import io.legado.app.ui.widget.components.modalBottomSheet.AppModalBottomSheet
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.utils.GSON
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import org.koin.compose.koinInject
import java.io.File

@Stable
data class UnifiedVoiceOptionUi(
    val id: String,
    val name: String,
    val subtitle: String = "",
    val sampleAudioUrl: String? = null,
    val isGlobalDefault: Boolean = false,
    val selected: Boolean = false,
    val selectable: Boolean = true,
    /** 所属网关是否通过 isReadAloudGatewayConfigured；不可用时禁止选用并引导配置网关。 */
    val engineConfigured: Boolean = true,
)

@Stable
data class UnifiedOnlineVoicesUi(
    val query: String = "",
    val filter: FishAudioVoiceFilter = FishAudioVoiceFilter.ChinesePopular,
    val items: ImmutableList<FishAudioVoiceItemUi> = persistentListOf(),
    val addedVoiceIds: ImmutableSet<String> = persistentSetOf(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val error: FishAudioVoiceError? = null,
    val previewVoiceId: String? = null,
    val previewState: FishAudioPreviewState = FishAudioPreviewState.Idle,
)

@Stable
data class UnifiedVoicePickerUiState(
    val visible: Boolean = false,
    val showFollowGlobal: Boolean = true,
    val followGlobal: Boolean = false,
    val globalDefaultVoiceName: String = "",
    val savedVoices: ImmutableList<UnifiedVoiceOptionUi> = persistentListOf(),
    val online: UnifiedOnlineVoicesUi = UnifiedOnlineVoicesUi(),
    val savedPreviewVoiceId: String? = null,
    val savedPreviewPlaying: Boolean = false,
    val gatewayConfigured: Boolean = true,
    val globalDefaultSpeakerId: String? = null,
)

enum class UnifiedVoicePickerTab { Mine, Online }

sealed interface UnifiedVoicePickerIntent {
    data object Dismiss : UnifiedVoicePickerIntent
    data object FollowGlobalSelected : UnifiedVoicePickerIntent
    data class SelectSavedVoice(val voiceId: String) : UnifiedVoicePickerIntent
    data class SelectOnlineVoice(val item: FishAudioVoiceItemUi) : UnifiedVoicePickerIntent
    data class ToggleSavedPreview(val voiceId: String) : UnifiedVoicePickerIntent
    data class QueryChanged(val query: String) : UnifiedVoicePickerIntent
    data class SelectFilter(val filter: FishAudioVoiceFilter) : UnifiedVoicePickerIntent
    data object Retry : UnifiedVoicePickerIntent
    data object LoadMore : UnifiedVoicePickerIntent
    data class ToggleOnlinePreview(val voiceId: String) : UnifiedVoicePickerIntent
    data class SelectTab(val tab: UnifiedVoicePickerTab) : UnifiedVoicePickerIntent
    data object OpenGatewaySettings : UnifiedVoicePickerIntent
}

@Stable
data class UnifiedVoicePickerData(
    val savedVoices: ImmutableList<ReadAloudVoice> = persistentListOf(),
    val selectedVoiceId: String? = null,
    val followsGlobal: Boolean = true,
    val globalDefaultVoiceId: String? = null,
    val globalDefaultVoiceName: String = "",
    val globalDefaultSpeakerId: String? = null,
    val fishEngine: CloudTtsEngine? = null,
    val configuredEngineIds: ImmutableSet<String> = persistentSetOf(),
)

internal fun FishAudioVoiceBrowserUi.toUnifiedOnlineVoicesUi(): UnifiedOnlineVoicesUi =
    UnifiedOnlineVoicesUi(
        query = query,
        filter = filter,
        items = items,
        addedVoiceIds = addedVoiceIds,
        loading = loading,
        loadingMore = loadingMore,
        hasMore = hasMore,
        error = error,
        previewVoiceId = previewVoiceId,
        previewState = previewState,
    )

internal fun sampleAudioUrlOf(voice: ReadAloudVoice): String? = runCatching {
    GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)?.sampleAudioUrl
}.getOrNull()?.takeIf { it.isNotBlank() }

internal fun buildUnifiedVoicePickerData(
    bookUrl: String,
    bookTtsEngine: String?,
    voices: List<ReadAloudVoice>,
    bindings: List<BookVoiceBinding>,
    settings: ReadAloudSettings,
    engines: List<CloudTtsEngine>,
): UnifiedVoicePickerData {
    val cloudVoices = voices.filter { it.engineType == ReadAloudVoice.ENGINE_CLOUD }
    val narratorBinding = bindings.firstOrNull {
        it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR &&
            it.subjectId == BookVoiceBinding.SUBJECT_NARRATOR
    } ?: bindings.firstOrNull { it.subjectType == BookVoiceBinding.SUBJECT_NARRATOR }
    val effectiveEngine = bookTtsEngine?.takeIf { it.isNotBlank() } ?: settings.ttsEngine
    val selectedId = narratorBinding?.voiceId?.takeIf { id -> cloudVoices.any { it.id == id } }
        ?: cloudVoices.firstOrNull {
            isReadAloudVoiceSelected(it, narratorVoiceId = null, currentEngine = effectiveEngine)
        }?.id
    val globalDefault = cloudVoices.firstOrNull {
        isReadAloudVoiceSelected(it, narratorVoiceId = null, currentEngine = settings.ttsEngine)
    }
    val followsGlobal = narratorBinding == null &&
        (bookTtsEngine.isNullOrBlank() || bookTtsEngine == settings.ttsEngine)
    val fishEngine = resolveSelectableReadAloudGateway(
        engines = engines,
        settingsTtsEngine = settings.ttsEngine,
        bookTtsEngine = bookTtsEngine,
    )
    val configuredEngineIds = engines
        .asSequence()
        .filter(::isReadAloudGatewayConfigured)
        .map { it.id }
        .toSet()
        .toImmutableSet()
    return UnifiedVoicePickerData(
        savedVoices = cloudVoices.toImmutableList(),
        selectedVoiceId = selectedId,
        followsGlobal = followsGlobal,
        globalDefaultVoiceId = globalDefault?.id,
        globalDefaultVoiceName = globalDefault?.displayName.orEmpty(),
        globalDefaultSpeakerId = globalDefault?.speakerId?.takeIf { it.isNotBlank() },
        fishEngine = fishEngine,
        configuredEngineIds = configuredEngineIds,
    )
}

@Composable
fun rememberUnifiedVoicePickerData(
    bookUrl: String,
    bookTtsEngine: String?,
): UnifiedVoicePickerData {
    val voiceGateway: ReadAloudVoiceGateway = koinInject()
    val settingsGateway: ReadAloudSettingsGateway = koinInject()
    val engineGateway: CloudTtsEngineGateway = koinInject()
    val data by produceState(
        initialValue = UnifiedVoicePickerData(),
        key1 = bookUrl,
        key2 = bookTtsEngine,
        key3 = voiceGateway,
    ) {
        val bindingsFlow = if (bookUrl.isBlank()) {
            flowOf(emptyList<BookVoiceBinding>())
        } else {
            voiceGateway.observeBindings(bookUrl)
        }
        combine(
            voiceGateway.observeVoices(),
            bindingsFlow,
            settingsGateway.settings,
            engineGateway.observeAllReadOnly(),
        ) { voices, bindings, settings, engines ->
            buildUnifiedVoicePickerData(
                bookUrl = bookUrl,
                bookTtsEngine = bookTtsEngine,
                voices = voices,
                bindings = bindings,
                settings = settings,
                engines = engines,
            )
        }.collect { value = it }
    }
    return data
}

internal fun ReadAloudVoice.toUnifiedVoiceOption(
    selectedVoiceId: String?,
    globalDefaultVoiceId: String?,
    engineConfigured: Boolean = true,
): UnifiedVoiceOptionUi = UnifiedVoiceOptionUi(
    id = id,
    name = displayName.ifBlank { speakerId },
    subtitle = engineId.takeIf { it.isNotBlank() }?.let { "Fish Audio" }.orEmpty(),
    sampleAudioUrl = sampleAudioUrlOf(this),
    isGlobalDefault = id == globalDefaultVoiceId,
    selected = id == selectedVoiceId,
    selectable = enabled && available && !excluded && engineConfigured,
    engineConfigured = engineConfigured,
)

@Stable
class SavedVoicePreviewController internal constructor(
    private val player: PreviewAudioPlayer,
) {
    var voiceId by mutableStateOf<String?>(null)
        private set
    var playing by mutableStateOf(false)
        private set

    init {
        player.onStarted = { playing = true }
        player.onCompleted = {
            playing = false
            voiceId = null
        }
        player.onError = {
            playing = false
            voiceId = null
        }
    }

    fun toggle(option: UnifiedVoiceOptionUi) {
        if (voiceId == option.id) {
            player.stop()
            playing = false
            voiceId = null
            return
        }
        val url = option.sampleAudioUrl?.takeIf { it.isNotBlank() } ?: return
        voiceId = option.id
        playing = false
        player.play(url)
    }

    fun stop() {
        player.stop()
        playing = false
        voiceId = null
    }

    fun release() {
        player.stop()
        player.release()
    }
}

@Composable
fun rememberSavedVoicePreviewController(): SavedVoicePreviewController {
    val context = LocalContext.current
    val controller = remember {
        SavedVoicePreviewController(
            PreviewAudioPlayer(File(context.applicationContext.cacheDir, "voice_picker_preview"))
        )
    }
    DisposableEffect(controller) { onDispose { controller.release() } }
    return controller
}

@Composable
fun UnifiedVoicePickerSheet(
    state: UnifiedVoicePickerUiState,
    onIntent: (UnifiedVoicePickerIntent) -> Unit,
    title: String = stringResource(R.string.voice_picker_title),
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val sheetHeight = (screenHeight * 0.85f).coerceAtLeast(420.dp)
    var tab by remember(state.visible) { mutableStateOf(UnifiedVoicePickerTab.Online) }
    val selectTab: (UnifiedVoicePickerTab) -> Unit = { next ->
        tab = next
        onIntent(UnifiedVoicePickerIntent.SelectTab(next))
    }
    AppModalBottomSheet(
        show = state.visible,
        onDismissRequest = { onIntent(UnifiedVoicePickerIntent.Dismiss) },
        title = title,
        animateContentSize = false,
    ) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = 360.dp, max = sheetHeight)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.showFollowGlobal) {
                FollowGlobalRow(
                    followGlobal = state.followGlobal,
                    globalDefaultVoiceName = state.globalDefaultVoiceName,
                    onClick = { onIntent(UnifiedVoicePickerIntent.FollowGlobalSelected) },
                )
            }
            VoicePickerSegmentedTabs(
                selected = tab,
                savedCount = state.savedVoices.size,
                onSelect = selectTab,
            )
            when (tab) {
                UnifiedVoicePickerTab.Mine -> SavedVoiceList(
                    state = state,
                    onIntent = onIntent,
                    onBrowseOnline = { selectTab(UnifiedVoicePickerTab.Online) },
                )

                UnifiedVoicePickerTab.Online -> OnlineVoiceList(
                    state = state.online,
                    gatewayConfigured = state.gatewayConfigured,
                    globalDefaultSpeakerId = state.globalDefaultSpeakerId,
                    onIntent = onIntent,
                )
            }
        }
    }
}

@Composable
private fun FollowGlobalRow(
    followGlobal: Boolean,
    globalDefaultVoiceName: String,
    onClick: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    val label = if (globalDefaultVoiceName.isBlank()) {
        stringResource(R.string.voice_picker_follow_global)
    } else {
        stringResource(
            R.string.voice_picker_follow_global_named,
            globalDefaultVoiceName,
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (followGlobal) colors.primaryContainer else colors.surfaceContainerHigh
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { selected = followGlobal }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (followGlobal) Icons.Default.CheckCircle else Icons.Default.PlayArrow,
            contentDescription = null,
            tint = if (followGlobal) colors.onPrimaryContainer else colors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        AppText(
            text = label,
            modifier = Modifier.weight(1f),
            style = LegadoTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (followGlobal) colors.onPrimaryContainer else colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (followGlobal) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(colors.surface.copy(alpha = 0.6f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                AppText(
                    text = stringResource(R.string.voice_picker_current_effective),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun VoicePickerSegmentedTabs(
    selected: UnifiedVoicePickerTab,
    savedCount: Int,
    onSelect: (UnifiedVoicePickerTab) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .border(1.dp, colors.outline, RoundedCornerShape(50)),
    ) {
        VoicePickerTabButton(
            text = stringResource(R.string.voice_picker_my_voices, savedCount),
            selected = selected == UnifiedVoicePickerTab.Mine,
            onClick = { onSelect(UnifiedVoicePickerTab.Mine) },
            modifier = Modifier.weight(1f),
        )
        VoicePickerTabButton(
            text = stringResource(R.string.voice_picker_online),
            selected = selected == UnifiedVoicePickerTab.Online,
            onClick = { onSelect(UnifiedVoicePickerTab.Online) },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun VoicePickerTabButton(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 48.dp)
            .background(if (selected) colors.secondaryContainer else Color.Transparent)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(
            text = text,
            style = LegadoTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) colors.onSecondaryContainer else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SavedVoiceList(
    state: UnifiedVoicePickerUiState,
    onIntent: (UnifiedVoicePickerIntent) -> Unit,
    onBrowseOnline: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    if (state.savedVoices.isEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            AppText(
                text = stringResource(R.string.voice_picker_empty_saved),
                style = LegadoTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )
            VoicePickerSelectButton(
                enabled = true,
                onClick = onBrowseOnline,
                label = stringResource(R.string.voice_picker_browse_online),
                modifier = Modifier.testTag("voice_picker_browse_online"),
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 460.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(state.savedVoices, key = { "saved:${it.id}" }) { option ->
            SavedVoiceRow(
                option = option,
                followGlobal = state.showFollowGlobal && state.followGlobal,
                previewing = state.savedPreviewVoiceId == option.id &&
                    state.savedPreviewPlaying,
                onPreview = { onIntent(UnifiedVoicePickerIntent.ToggleSavedPreview(option.id)) },
                onSelect = { onIntent(UnifiedVoicePickerIntent.SelectSavedVoice(option.id)) },
                onConfigureGateway = {
                    onIntent(UnifiedVoicePickerIntent.OpenGatewaySettings)
                },
            )
        }
    }
}

@Composable
private fun SavedVoiceRow(
    option: UnifiedVoiceOptionUi,
    followGlobal: Boolean,
    previewing: Boolean,
    onPreview: () -> Unit,
    onSelect: () -> Unit,
    onConfigureGateway: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppText(
                    text = option.name,
                    style = LegadoTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (option.isGlobalDefault) {
                    VoicePickerBadge(stringResource(R.string.voice_picker_global_default))
                }
            }
            if (option.subtitle.isNotBlank()) {
                AppText(
                    text = option.subtitle,
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            if (!option.engineConfigured) {
                AppText(
                    text = stringResource(R.string.voice_picker_saved_gateway_unavailable),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    color = colors.error,
                    maxLines = 2,
                )
            }
        }
        val previewLabel = stringResource(
            if (previewing) R.string.voice_picker_audition_stop
            else R.string.voice_picker_audition
        )
        VoicePickerIconButton(
            onClick = onPreview,
            enabled = option.sampleAudioUrl != null && option.selectable,
            contentDescription = previewLabel,
            modifier = Modifier.testTag("saved_preview_${option.id}"),
        ) {
            Icon(
                imageVector = when {
                    option.sampleAudioUrl == null -> Icons.Default.VolumeOff
                    previewing -> Icons.Default.GraphicEq
                    else -> Icons.Default.PlayArrow
                },
                contentDescription = null,
                tint = if (previewing) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        val neutralGlobal = followGlobal && option.isGlobalDefault
        when {
            !option.engineConfigured -> VoicePickerSelectButton(
                enabled = true,
                onClick = onConfigureGateway,
                label = stringResource(R.string.voice_picker_configure_gateway),
                modifier = Modifier.testTag("saved_configure_gateway_${option.id}"),
            )
            neutralGlobal -> {
                // 跟随全局时列表项只保留中性「全局默认」标签，避免与上方跟随行双高亮。
            }
            option.selected -> Row(
                modifier = Modifier
                    .sizeIn(minWidth = 76.dp, minHeight = 48.dp)
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
                AppText(
                    text = stringResource(R.string.voice_picker_selected),
                    style = LegadoTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.primary,
                )
            }
            else -> VoicePickerSelectButton(
                enabled = option.selectable,
                onClick = onSelect,
            )
        }
    }
}

@Composable
private fun OnlineVoiceList(
    state: UnifiedOnlineVoicesUi,
    gatewayConfigured: Boolean,
    globalDefaultSpeakerId: String?,
    onIntent: (UnifiedVoicePickerIntent) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    var manualDialogVisible by remember { mutableStateOf(false) }
    var manualId by remember { mutableStateOf("") }
    var manualName by remember { mutableStateOf("") }
    var manualInvalid by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!gatewayConfigured) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.secondaryContainer)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppText(
                    text = stringResource(R.string.voice_picker_gateway_missing),
                    modifier = Modifier.weight(1f),
                    style = LegadoTheme.typography.bodySmall,
                    color = colors.onSecondaryContainer,
                )
                VoicePickerSelectButton(
                    enabled = true,
                    onClick = { onIntent(UnifiedVoicePickerIntent.OpenGatewaySettings) },
                    label = stringResource(R.string.voice_picker_configure_gateway),
                    modifier = Modifier.testTag("voice_picker_configure_gateway"),
                )
            }
        }
        SearchBar(
            modifier = Modifier.fillMaxWidth(),
            query = state.query,
            onQueryChange = { onIntent(UnifiedVoicePickerIntent.QueryChanged(it)) },
            placeholder = stringResource(R.string.voice_picker_search_placeholder),
            autoFocus = false,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .widthIn(min = 96.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .border(1.dp, colors.outlineVariant, RoundedCornerShape(50))
                    .clickable(role = Role.Button) {
                        manualDialogVisible = true
                        manualInvalid = false
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("voice_picker_manual_id_toggle"),
                contentAlignment = Alignment.Center,
            ) {
                AppText(
                    text = stringResource(R.string.voice_picker_manual_id),
                    style = LegadoTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurface,
                    maxLines = 1,
                )
            }
        }
        if (manualDialogVisible) {
            AppAlertDialog(
                show = true,
                onDismissRequest = {
                    manualDialogVisible = false
                    manualInvalid = false
                },
                title = stringResource(R.string.voice_picker_manual_dialog_title),
                content = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppTextField(
                            value = manualId,
                            onValueChange = {
                                manualId = it
                                manualInvalid = false
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("voice_picker_manual_id_field"),
                            label = stringResource(R.string.fish_tts_manual_voice_id_label),
                            placeholderText = stringResource(
                                R.string.fish_tts_manual_voice_id_placeholder
                            ),
                            singleLine = true,
                        )
                        AppTextField(
                            value = manualName,
                            onValueChange = { manualName = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("voice_picker_manual_name_field"),
                            label = stringResource(R.string.fish_tts_manual_voice_name_label),
                            singleLine = true,
                        )
                        if (manualInvalid) {
                            AppText(
                                text = stringResource(R.string.fish_tts_manual_voice_id_invalid),
                                style = LegadoTheme.typography.labelSmall,
                                color = colors.error,
                            )
                        }
                    }
                },
                confirmText = stringResource(R.string.voice_picker_select),
                confirmEnabled = manualId.isNotBlank(),
                onConfirm = {
                    val item = buildManualFishAudioVoiceItem(manualId, manualName)
                    if (item == null) {
                        manualInvalid = true
                    } else {
                        manualDialogVisible = false
                        manualId = ""
                        manualName = ""
                        manualInvalid = false
                        onIntent(UnifiedVoicePickerIntent.SelectOnlineVoice(item))
                    }
                },
                dismissText = stringResource(R.string.fish_tts_manual_voice_cancel),
                onDismiss = {
                    manualDialogVisible = false
                    manualId = ""
                    manualName = ""
                    manualInvalid = false
                },
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FishAudioVoiceFilter.entries.forEach { filter ->
                val selected = state.filter == filter
                val label = stringResource(filter.labelRes())
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (selected) colors.secondaryContainer else colors.surface
                        )
                        .border(
                            1.dp,
                            if (selected) colors.secondaryContainer else colors.outlineVariant,
                            RoundedCornerShape(8.dp),
                        )
                        .clickable(role = Role.Tab) {
                            onIntent(UnifiedVoicePickerIntent.SelectFilter(filter))
                        }
                        .semantics { this.selected = selected }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AppText(
                        text = label,
                        style = LegadoTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        val error = state.error
        when {
            state.loading && state.items.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AppText(
                        text = stringResource(R.string.voice_picker_loading),
                        style = LegadoTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            error != null && state.items.isEmpty() -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppText(
                        text = stringResource(R.string.voice_picker_error),
                        style = LegadoTheme.typography.bodyMedium,
                        color = colors.error,
                    )
                    VoicePickerSelectButton(
                        enabled = true,
                        onClick = { onIntent(UnifiedVoicePickerIntent.Retry) },
                        label = stringResource(R.string.voice_picker_retry),
                    )
                }
            }

            state.items.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    AppText(
                        text = stringResource(R.string.voice_picker_no_online),
                        style = LegadoTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            else -> {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.items, key = { "online:${it.id}" }) { item ->
                        OnlineVoiceRow(
                            item = item,
                            isAdded = item.id in state.addedVoiceIds,
                            isGlobalDefault = item.id == globalDefaultSpeakerId,
                            previewing = state.previewVoiceId == item.id &&
                                state.previewState != FishAudioPreviewState.Idle,
                            previewLoading = state.previewVoiceId == item.id &&
                                state.previewState == FishAudioPreviewState.Loading,
                            onPreview = {
                                onIntent(UnifiedVoicePickerIntent.ToggleOnlinePreview(item.id))
                            },
                            onSelect = {
                                onIntent(UnifiedVoicePickerIntent.SelectOnlineVoice(item))
                            },
                        )
                    }
                    if (state.loadingMore) {
                        item(key = "online:loading_more") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                AppText(
                                    text = stringResource(R.string.voice_picker_loading),
                                    style = LegadoTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    } else if (state.hasMore) {
                        item(key = "online:load_more") {
                            VoicePickerSelectButton(
                                enabled = true,
                                onClick = { onIntent(UnifiedVoicePickerIntent.LoadMore) },
                                label = stringResource(R.string.voice_picker_load_more),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnlineVoiceRow(
    item: FishAudioVoiceItemUi,
    isAdded: Boolean,
    isGlobalDefault: Boolean,
    previewing: Boolean,
    previewLoading: Boolean,
    onPreview: () -> Unit,
    onSelect: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppText(
                    text = item.displayName,
                    style = LegadoTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isGlobalDefault) {
                    VoicePickerBadge(stringResource(R.string.voice_picker_global_default))
                } else if (isAdded) {
                    VoicePickerBadge(stringResource(R.string.voice_picker_added))
                }
            }
            val traits = buildList {
                if (item.narratorScore >= 60) add(stringResource(R.string.voice_picker_filter_narrator))
                if (item.voiceGender.equals("male", ignoreCase = true)) {
                    add(stringResource(R.string.voice_picker_filter_male))
                } else if (item.voiceGender.equals("female", ignoreCase = true)) {
                    add(stringResource(R.string.voice_picker_filter_female))
                }
                item.timbreTags.take(2).forEach(::add)
            }
            if (traits.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    traits.forEach { trait -> VoicePickerBadge(trait) }
                }
            }
        }
        val previewLabel = stringResource(
            when {
                previewLoading -> R.string.voice_picker_loading
                previewing -> R.string.voice_picker_audition_stop
                else -> R.string.voice_picker_audition
            }
        )
        VoicePickerIconButton(
            onClick = onPreview,
            enabled = item.sampleAudioUrl != null,
            contentDescription = previewLabel,
            modifier = Modifier.testTag("online_preview_${item.id}"),
        ) {
            Icon(
                imageVector = when {
                    item.sampleAudioUrl == null -> Icons.Default.VolumeOff
                    previewing -> Icons.Default.Stop
                    else -> Icons.Default.PlayArrow
                },
                contentDescription = null,
                tint = if (previewing) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
        }
        VoicePickerSelectButton(
            enabled = true,
            onClick = onSelect,
            label = stringResource(R.string.voice_picker_select),
        )
    }
}

@Composable
private fun VoicePickerIconButton(
    onClick: () -> Unit,
    enabled: Boolean,
    contentDescription: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .size(48.dp)
            .semantics { this.contentDescription = contentDescription },
    ) {
        content()
    }
}

@Composable
private fun VoicePickerSelectButton(
    enabled: Boolean,
    onClick: () -> Unit,
    label: String = stringResource(R.string.voice_picker_select),
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .background(if (enabled) colors.primary else colors.surfaceContainerHigh)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        AppText(
            text = label,
            style = LegadoTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = if (enabled) colors.onPrimary else colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun VoicePickerBadge(text: String) {
    val colors = LegadoTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.surfaceContainer)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        AppText(
            text = text,
            style = LegadoTheme.typography.labelSmall,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

private fun FishAudioVoiceFilter.labelRes(): Int = when (this) {
    FishAudioVoiceFilter.ChinesePopular -> R.string.voice_picker_filter_popular
    FishAudioVoiceFilter.Role -> R.string.voice_picker_filter_role
    FishAudioVoiceFilter.Narrator -> R.string.voice_picker_filter_narrator
    FishAudioVoiceFilter.Male -> R.string.voice_picker_filter_male
    FishAudioVoiceFilter.Female -> R.string.voice_picker_filter_female
}
