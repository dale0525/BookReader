package io.legado.app.ui.book.readaloud.global

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.R
import io.legado.app.constant.ReadAloudBgMode
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.feature.readaloud.battery.ReadAloudBatteryOptimizationRoute
import io.legado.app.feature.settings.search.SearchableSetting
import io.legado.app.ui.book.readaloud.cache.TtsCacheViewModel
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioQuickConfigUi
import io.legado.app.ui.book.readaloud.cloudtts.FishAudioQuickStatus
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.modalBottomSheet.OptionCard
import io.legado.app.ui.widget.components.modalBottomSheet.OptionSheet
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton

@Stable
data class GlobalReadAloudSettingsUiState(
    val fish: FishAudioQuickConfigUi = FishAudioQuickConfigUi(),
    val showUpgradeBanner: Boolean = false,
    val narratorVoiceName: String = "",
    val voiceLibraryCount: Int = 0,
    val defaultCastingConfiguredCount: Int = 0,
    val useMultiSpeaker: Boolean = true,
    val enableSpeechEmotion: Boolean = true,
    val contentSplitMode: String = ReadAloudContentSplitMode.SmartMerge.storageValue,
    val aiModelName: String = "",
    val aiConfigured: Boolean = false,
    val concurrency: Int = ReadAloudSettings.TTS_CONCURRENCY_DEFAULT,
    val preDownloadNum: Int = 10,
    val paragraphInterval: Int = 0,
    val cacheSizeBytes: Long = 0L,
    val cacheKeepChapters: Int = ReadAloudSettings.AUDIO_CACHE_KEEP_CHAPTERS_DEFAULT,
    val generalExpanded: Boolean = false,
    val defaultInterface: String = "classic",
    val readChapterTitle: Boolean = true,
    val showReadAloudCapsule: Boolean = true,
    val bgMode: Int = ReadAloudBgMode.Solid,
    val ignoreAudioFocus: Boolean = false,
    val pauseOnPhoneCall: Boolean = true,
    val wakeLock: Boolean = false,
    val keepOnExit: Boolean = false,
    val mediaButtonPerNext: Boolean = false,
    val androidMediaControl: Boolean = false,
    val systemMediaCompat: Boolean = false,
)

sealed interface GlobalReadAloudSettingsIntent {
    data class UpdateBaseUrl(val value: String) : GlobalReadAloudSettingsIntent
    data class UpdateApiKey(val value: String) : GlobalReadAloudSettingsIntent
    data class SelectModel(val model: String) : GlobalReadAloudSettingsIntent
    data class SetCustomModelExpanded(val expanded: Boolean) : GlobalReadAloudSettingsIntent
    data object TestConnection : GlobalReadAloudSettingsIntent
    data object OpenNarratorPicker : GlobalReadAloudSettingsIntent
    data object OpenVoiceLibrary : GlobalReadAloudSettingsIntent
    data object OpenGlobalDefaultCasting : GlobalReadAloudSettingsIntent
    data class SetUseMultiSpeaker(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetEnableSpeechEmotion(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetContentSplitMode(val mode: String) : GlobalReadAloudSettingsIntent
    data object OpenAiModel : GlobalReadAloudSettingsIntent
    data class SetConcurrency(val value: Int) : GlobalReadAloudSettingsIntent
    data class SetPreDownloadNum(val value: Int) : GlobalReadAloudSettingsIntent
    data class SetParagraphInterval(val value: Int) : GlobalReadAloudSettingsIntent
    data object OpenPreDownloadNumPicker : GlobalReadAloudSettingsIntent
    data object OpenParagraphIntervalPicker : GlobalReadAloudSettingsIntent
    data object OpenCacheManagement : GlobalReadAloudSettingsIntent
    data object ToggleGeneralBehavior : GlobalReadAloudSettingsIntent
    data class SetDefaultInterface(val value: String) : GlobalReadAloudSettingsIntent
    data class SetReadChapterTitle(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetShowReadAloudCapsule(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetBgMode(val value: Int) : GlobalReadAloudSettingsIntent
    data class SetIgnoreAudioFocus(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetPauseOnPhoneCall(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetWakeLock(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetKeepOnExit(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetMediaButtonPerNext(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetAndroidMediaControl(val value: Boolean) : GlobalReadAloudSettingsIntent
    data class SetSystemMediaCompat(val value: Boolean) : GlobalReadAloudSettingsIntent
    data object OpenCacheKeepChaptersPicker : GlobalReadAloudSettingsIntent
    data class SetCacheKeepChapters(val value: Int) : GlobalReadAloudSettingsIntent
    data object DismissUpgradeBanner : GlobalReadAloudSettingsIntent
    data object FocusGatewayConfig : GlobalReadAloudSettingsIntent
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlobalReadAloudSettingsScreen(
    state: GlobalReadAloudSettingsUiState,
    onIntent: (GlobalReadAloudSettingsIntent) -> Unit,
    onBackClick: () -> Unit,
    modifier: Modifier = Modifier,
    snackbarHostState: SnackbarHostState? = null,
    focusGatewayRequest: Int = 0,
) {
    val colors = LegadoTheme.colorScheme
    val listState = rememberLazyListState()
    val gatewayFocusRequester = remember { FocusRequester() }
    LaunchedEffect(focusGatewayRequest) {
        if (focusGatewayRequest > 0) {
            listState.animateScrollToItem(0)
            runCatching { gatewayFocusRequester.requestFocus() }
        }
    }
    SearchableSetting("aloud.global_read_aloud_settings") {
    AppScaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = stringResource(R.string.aloud_config),
                navigationIcon = { TopBarNavigationButton(onClick = onBackClick) },
            )
        },
        snackbarHost = {
            if (snackbarHostState != null) {
                SnackbarHost(snackbarHostState)
            }
        },
    ) { padding ->
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("global_read_aloud_list"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.showUpgradeBanner) {
                item(key = "upgrade_banner") {
                    UpgradeBanner(
                        onAction = {
                            onIntent(GlobalReadAloudSettingsIntent.FocusGatewayConfig)
                        },
                        onDismiss = {
                            onIntent(GlobalReadAloudSettingsIntent.DismissUpgradeBanner)
                        },
                    )
                }
            }
            item(key = "voice_service") {
                VoiceServiceCard(
                    state = state,
                    onIntent = onIntent,
                    gatewayFocusRequester = gatewayFocusRequester,
                )
            }
            item(key = "voices_narrator") {
                SettingsCard(
                    title = stringResource(R.string.global_read_aloud_voices_and_narrator),
                ) {
                    GlobalSettingsRow(
                        title = stringResource(R.string.global_read_aloud_default_narrator),
                        trailing = state.narratorVoiceName.ifBlank {
                            stringResource(R.string.global_read_aloud_voice_empty)
                        },
                        onClick = {
                            onIntent(GlobalReadAloudSettingsIntent.OpenNarratorPicker)
                        },
                    )
                    SettingsDivider()
                    GlobalSettingsRow(
                        title = stringResource(R.string.global_read_aloud_my_voices),
                        trailing = stringResource(
                            R.string.global_read_aloud_voice_count,
                            state.voiceLibraryCount,
                        ),
                        onClick = {
                            onIntent(GlobalReadAloudSettingsIntent.OpenVoiceLibrary)
                        },
                    )
                    SettingsDivider()
                    GlobalSettingsRow(
                        title = stringResource(R.string.global_default_casting_title),
                        trailing = stringResource(
                            R.string.global_default_casting_configured_count,
                            state.defaultCastingConfiguredCount.coerceIn(0, 4),
                        ),
                        summary = stringResource(R.string.global_default_casting_entry_summary),
                        modifier = Modifier.testTag("global_default_casting_entry"),
                        onClick = {
                            onIntent(GlobalReadAloudSettingsIntent.OpenGlobalDefaultCasting)
                        },
                    )
                }
            }
            item(key = "ai_section") {
                AiSectionCard(state = state, onIntent = onIntent)
            }
            item(key = "playback_cache") {
                PlaybackCacheCard(state = state, onIntent = onIntent)
            }
        }
    }
    }
}

@Composable
private fun SettingsCard(
    title: String?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    NormalCard(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 16.dp,
        containerColor = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (!title.isNullOrBlank()) {
                Text(
                    text = title,
                    modifier = Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = 14.dp,
                        bottom = 6.dp,
                    ),
                    style = LegadoTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = colors.onSurface,
                )
            }
            content()
        }
    }
}

@Composable
private fun SettingsDivider() {
    val colors = LegadoTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(colors.outlineVariant.copy(alpha = 0.45f)),
    )
}

@Composable
private fun UpgradeBanner(
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.secondaryContainer)
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        androidx.compose.material3.Text(
            text = stringResource(R.string.global_read_aloud_upgrade_banner),
            modifier = Modifier.padding(end = 8.dp),
            style = LegadoTheme.typography.bodySmall,
            color = colors.onSecondaryContainer,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button, onClick = onDismiss)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_upgrade_dismiss),
                    style = LegadoTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = colors.onSecondaryContainer,
                )
            }
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.primary)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("global_upgrade_banner_action"),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_upgrade_action),
                    style = LegadoTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onPrimary,
                )
            }
        }
    }
}

@Composable
private fun VoiceServiceCard(
    state: GlobalReadAloudSettingsUiState,
    onIntent: (GlobalReadAloudSettingsIntent) -> Unit,
    gatewayFocusRequester: FocusRequester,
) {
    val colors = LegadoTheme.colorScheme
    val fish = state.fish
    var showKey by remember { mutableStateOf(false) }
    var customModelText by remember(fish.model, fish.customModelExpanded) {
        mutableStateOf(if (fish.model in CloudTtsFishAudio.MODELS) "" else fish.model)
    }
    SettingsCard(
        title = null,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (fish.status == FishAudioQuickStatus.NotConfigured && !state.showUpgradeBanner) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.read_aloud_gateway_guidance),
                    modifier = Modifier.fillMaxWidth().testTag("global_gateway_guidance"),
                    style = LegadoTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_voice_service),
                    style = LegadoTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    color = colors.onSurface,
                )
                VoiceStatusBadge(fish.status)
            }
            AppTextField(
                value = fish.baseUrl,
                onValueChange = {
                    onIntent(GlobalReadAloudSettingsIntent.UpdateBaseUrl(it))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(gatewayFocusRequester)
                    .testTag("global_gateway_field"),
                label = stringResource(R.string.global_read_aloud_gateway_label),
                placeholderText = CloudTtsFishAudio.GATEWAY_BASE_URL_PLACEHOLDER,
                singleLine = true,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppTextField(
                    value = fish.apiKey,
                    onValueChange = {
                        onIntent(GlobalReadAloudSettingsIntent.UpdateApiKey(it))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("global_api_key_field"),
                    label = stringResource(R.string.global_read_aloud_api_key_label),
                    singleLine = true,
                    visualTransformation = if (showKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        val label = stringResource(
                            if (showKey) R.string.fish_tts_hide_key
                            else R.string.fish_tts_show_key
                        )
                        IconButton(
                            onClick = { showKey = !showKey },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(48.dp)
                                .semantics { contentDescription = label },
                        ) {
                            Icon(
                                imageVector = if (showKey) Icons.Default.Visibility
                                else Icons.Default.VisibilityOff,
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                            )
                        }
                    },
                )
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_api_key_hint),
                    modifier = Modifier.padding(horizontal = 4.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = colors.onSurfaceVariant,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_model_select),
                    style = LegadoTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                ModelGrid(
                    selectedModel = fish.model,
                    onIntent = onIntent,
                )
                if (fish.customModelExpanded || fish.model !in CloudTtsFishAudio.MODELS) {
                    AppTextField(
                        value = customModelText,
                        onValueChange = {
                            customModelText = it
                            if (it.isNotBlank()) {
                                onIntent(GlobalReadAloudSettingsIntent.SelectModel(it))
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("global_custom_model_field"),
                        label = stringResource(R.string.fish_tts_model_custom_field_label),
                        placeholderText = CloudTtsFishAudio.FREE_MODEL,
                        singleLine = true,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
                androidx.compose.material3.Text(
                    text = stringResource(R.string.global_read_aloud_privacy_note),
                    modifier = Modifier.weight(1f),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = colors.onSurfaceVariant,
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (fish.testing) colors.surfaceContainerHigh else colors.primary)
                    .clickable(
                        enabled = !fish.testing,
                        role = Role.Button,
                    ) { onIntent(GlobalReadAloudSettingsIntent.TestConnection) }
                    .testTag("global_test_connection"),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Text(
                    text = stringResource(
                        if (fish.testing) R.string.global_read_aloud_testing
                        else R.string.global_read_aloud_test_connection
                    ),
                    style = LegadoTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (fish.testing) colors.onSurfaceVariant else colors.onPrimary,
                )
            }
        }
    }
}

@Composable
private fun VoiceStatusBadge(status: FishAudioQuickStatus) {
    val colors = LegadoTheme.colorScheme
    val connected = status == FishAudioQuickStatus.Connected
    val invalid = status == FishAudioQuickStatus.InvalidKey
    val configured = status == FishAudioQuickStatus.Configured
    val label = stringResource(
        when {
            connected -> R.string.global_read_aloud_status_connected
            invalid -> R.string.global_read_aloud_status_invalid_key
            configured -> R.string.global_read_aloud_status_configured
            else -> R.string.global_read_aloud_status_not_configured
        }
    )
    val container = when {
        connected -> colors.primaryContainer
        invalid -> colors.errorContainer
        configured -> colors.secondaryContainer
        else -> colors.surfaceVariant
    }
    val content = when {
        connected -> colors.onPrimaryContainer
        invalid -> colors.onErrorContainer
        configured -> colors.onSecondaryContainer
        else -> colors.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(container)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(RoundedCornerShape(50))
                .background(
                    when {
                        connected -> colors.primary
                        invalid -> colors.error
                        configured -> colors.secondary
                        else -> colors.outline
                    }
                ),
        )
        androidx.compose.material3.Text(
            text = label,
            style = LegadoTheme.typography.labelSmall,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = content,
        )
    }
}

@Composable
private fun ModelGrid(
    selectedModel: String,
    onIntent: (GlobalReadAloudSettingsIntent) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    val isCustom = selectedModel !in CloudTtsFishAudio.MODELS
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlobalModelCard(
                namespace = "fishaudio",
                name = "s3-pro-free",
                badge = stringResource(R.string.global_read_aloud_model_free),
                selected = selectedModel == CloudTtsFishAudio.FREE_MODEL,
                onClick = {
                    onIntent(GlobalReadAloudSettingsIntent.SelectModel(CloudTtsFishAudio.FREE_MODEL))
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("global_model_free"),
            )
            GlobalModelCard(
                namespace = "fishaudio",
                name = "s2.1-pro-free",
                badge = null,
                selected = selectedModel == CloudTtsFishAudio.SECONDARY_FREE_MODEL,
                onClick = {
                    onIntent(
                        GlobalReadAloudSettingsIntent.SelectModel(
                            CloudTtsFishAudio.SECONDARY_FREE_MODEL
                        )
                    )
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("global_model_secondary"),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlobalModelCard(
                namespace = "fishaudio",
                name = "s3-pro",
                badge = stringResource(R.string.global_read_aloud_model_paid),
                selected = selectedModel == CloudTtsFishAudio.PAID_MODEL,
                onClick = {
                    onIntent(GlobalReadAloudSettingsIntent.SelectModel(CloudTtsFishAudio.PAID_MODEL))
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("global_model_paid"),
            )
            GlobalModelCard(
                namespace = stringResource(R.string.global_read_aloud_model_custom),
                name = if (isCustom) selectedModel else {
                    stringResource(R.string.global_read_aloud_model_custom_hint)
                },
                badge = null,
                selected = isCustom,
                onClick = {
                    onIntent(GlobalReadAloudSettingsIntent.SetCustomModelExpanded(true))
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("global_model_custom"),
            )
        }
    }
}

@Composable
private fun GlobalModelCard(
    namespace: String,
    name: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 72.dp)
            .clip(shape)
            .background(
                if (selected) colors.primaryContainer.copy(alpha = 0.35f)
                else colors.surfaceContainerHigh
            )
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) colors.primary else colors.outlineVariant,
                shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            androidx.compose.material3.Text(
                text = namespace,
                modifier = Modifier.weight(1f),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 11.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (badge != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.primary)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    androidx.compose.material3.Text(
                        text = badge,
                        style = LegadoTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        color = colors.onPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
        androidx.compose.material3.Text(
            text = name,
            style = LegadoTheme.typography.labelLarge,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AiSectionCard(
    state: GlobalReadAloudSettingsUiState,
    onIntent: (GlobalReadAloudSettingsIntent) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    SettingsCard(title = stringResource(R.string.global_read_aloud_ai_section)) {
        GlobalSwitchRow(
            title = stringResource(R.string.global_read_aloud_ai_master),
            summary = null,
            checked = state.useMultiSpeaker,
            onCheckedChange = {
                onIntent(GlobalReadAloudSettingsIntent.SetUseMultiSpeaker(it))
            },
        )
        SettingsDivider()
        GlobalSwitchRow(
            title = stringResource(R.string.global_read_aloud_ai_emotion),
            summary = stringResource(R.string.global_read_aloud_ai_emotion_summary),
            checked = state.enableSpeechEmotion,
            enabled = state.useMultiSpeaker,
            onCheckedChange = {
                onIntent(GlobalReadAloudSettingsIntent.SetEnableSpeechEmotion(it))
            },
        )
        SettingsDivider()
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.material3.Text(
                text = stringResource(R.string.global_read_aloud_split_title),
                style = LegadoTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                color = colors.onSurface,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SplitModeCard(
                    title = stringResource(R.string.global_read_aloud_split_smart),
                    summary = stringResource(R.string.global_read_aloud_split_smart_summary),
                    selected = state.contentSplitMode ==
                        ReadAloudContentSplitMode.SmartMerge.storageValue,
                    onClick = {
                        onIntent(
                            GlobalReadAloudSettingsIntent.SetContentSplitMode(
                                ReadAloudContentSplitMode.SmartMerge.storageValue
                            )
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("global_split_smart"),
                )
                SplitModeCard(
                    title = stringResource(R.string.global_read_aloud_split_sentence),
                    summary = stringResource(R.string.global_read_aloud_split_sentence_summary),
                    selected = state.contentSplitMode ==
                        ReadAloudContentSplitMode.Sentence.storageValue,
                    onClick = {
                        onIntent(
                            GlobalReadAloudSettingsIntent.SetContentSplitMode(
                                ReadAloudContentSplitMode.Sentence.storageValue
                            )
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("global_split_sentence"),
                )
            }
        }
        SettingsDivider()
        GlobalSettingsRow(
            title = stringResource(R.string.global_read_aloud_ai_model),
            trailing = if (state.aiConfigured && state.aiModelName.isNotBlank()) {
                state.aiModelName
            } else {
                stringResource(R.string.global_read_aloud_ai_model_unset)
            },
            onClick = { onIntent(GlobalReadAloudSettingsIntent.OpenAiModel) },
        )
    }
}

@Composable
private fun SplitModeCard(
    title: String,
    summary: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 72.dp)
            .clip(shape)
            .background(
                if (selected) colors.primaryContainer.copy(alpha = 0.35f)
                else colors.surfaceContainerHigh
            )
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) colors.primary else colors.outlineVariant,
                shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        androidx.compose.material3.Text(
            text = title,
            style = LegadoTheme.typography.labelLarge,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
            maxLines = 2,
        )
        androidx.compose.material3.Text(
            text = summary,
            style = LegadoTheme.typography.labelSmall,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = colors.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PlaybackCacheCard(
    state: GlobalReadAloudSettingsUiState,
    onIntent: (GlobalReadAloudSettingsIntent) -> Unit,
) {
    var showBgSheet by remember { mutableStateOf(false) }
    val bgLabel = stringResource(
        when (state.bgMode) {
            ReadAloudBgMode.Blur -> R.string.read_aloud_bg_blur
            ReadAloudBgMode.FlowingLight -> R.string.read_aloud_bg_flowing_light
            ReadAloudBgMode.Transparent -> R.string.read_aloud_bg_transparent
            else -> R.string.read_aloud_bg_solid
        }
    )
    SettingsCard(title = stringResource(R.string.global_read_aloud_playback_cache)) {
        ConcurrencyRow(
            value = state.concurrency,
            onValueChange = {
                onIntent(GlobalReadAloudSettingsIntent.SetConcurrency(it))
            },
        )
        SettingsDivider()
        GlobalSettingsRow(
            title = stringResource(R.string.global_read_aloud_preload),
            trailing = stringResource(R.string.global_read_aloud_preload_value, state.preDownloadNum),
            onClick = {
                onIntent(GlobalReadAloudSettingsIntent.OpenPreDownloadNumPicker)
            },
        )
        SettingsDivider()
        GlobalSettingsRow(
            title = stringResource(R.string.global_read_aloud_paragraph_interval),
            trailing = stringResource(
                R.string.global_read_aloud_paragraph_interval_value,
                state.paragraphInterval,
            ),
            onClick = {
                onIntent(GlobalReadAloudSettingsIntent.OpenParagraphIntervalPicker)
            },
        )
        SettingsDivider()
        GlobalSettingsRow(
            title = stringResource(R.string.audio_cache_clean_time),
            modifier = Modifier.testTag("global_settings_cache_keep_row"),
            summary = stringResource(
                R.string.audio_cache_clean_time_summary,
                state.cacheKeepChapters,
            ),
            trailing = stringResource(
                R.string.global_read_aloud_cache_clean_value,
                state.cacheKeepChapters,
            ),
            onClick = {
                onIntent(GlobalReadAloudSettingsIntent.OpenCacheKeepChaptersPicker)
            },
        )
        SettingsDivider()
        GlobalSettingsRow(
            title = stringResource(R.string.global_read_aloud_cache_manage),
            modifier = Modifier.testTag("global_settings_cache_manage_row"),
            summary = stringResource(R.string.global_read_aloud_cache_manage_summary),
            trailing = TtsCacheViewModel.formatSize(state.cacheSizeBytes),
            onClick = { onIntent(GlobalReadAloudSettingsIntent.OpenCacheManagement) },
        )
        SettingsDivider()
        Column(modifier = Modifier.fillMaxWidth()) {
            GlobalSettingsRow(
                title = stringResource(R.string.global_read_aloud_general_behavior),
                summary = stringResource(R.string.global_read_aloud_general_summary),
                trailingIcon = {
                    Icon(
                        imageVector = Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                },
                onClick = { onIntent(GlobalReadAloudSettingsIntent.ToggleGeneralBehavior) },
            )
            if (state.generalExpanded) {
                SettingsDivider()
                GlobalSettingsRow(
                    title = stringResource(R.string.read_aloud_player_background),
                    trailing = bgLabel,
                    onClick = { showBgSheet = true },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.global_read_aloud_fullscreen),
                    summary = null,
                    checked = state.defaultInterface == "player",
                    onCheckedChange = { checked ->
                        onIntent(
                            GlobalReadAloudSettingsIntent.SetDefaultInterface(
                                if (checked) "player" else "classic"
                            )
                        )
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.global_read_aloud_read_title),
                    summary = null,
                    checked = state.readChapterTitle,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetReadChapterTitle(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.global_read_aloud_show_capsule),
                    summary = null,
                    checked = state.showReadAloudCapsule,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetShowReadAloudCapsule(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.ignore_audio_focus_title),
                    summary = stringResource(R.string.ignore_audio_focus_summary),
                    checked = state.ignoreAudioFocus,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetIgnoreAudioFocus(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.pause_read_aloud_while_phone_calls_title),
                    summary = stringResource(R.string.pause_read_aloud_while_phone_calls_summary),
                    checked = state.pauseOnPhoneCall,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetPauseOnPhoneCall(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.read_aloud_wake_lock),
                    summary = stringResource(R.string.read_aloud_wake_lock_summary),
                    checked = state.wakeLock,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetWakeLock(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.read_aloud_keep_on_exit),
                    summary = stringResource(R.string.read_aloud_keep_on_exit_summary),
                    checked = state.keepOnExit,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetKeepOnExit(it))
                    },
                )
                SettingsDivider()
                ReadAloudBatteryOptimizationRoute()
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.pref_media_button_per_next),
                    summary = stringResource(R.string.pref_media_button_per_next_summary),
                    checked = state.mediaButtonPerNext,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetMediaButtonPerNext(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.read_aloud_android_media_control),
                    summary = stringResource(R.string.read_aloud_android_media_control_summary),
                    checked = state.androidMediaControl,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetAndroidMediaControl(it))
                    },
                )
                SettingsDivider()
                GlobalSwitchRow(
                    title = stringResource(R.string.system_media_control_compatibility_change),
                    summary = stringResource(
                        R.string.system_media_control_compatibility_change_summary
                    ),
                    checked = state.systemMediaCompat,
                    onCheckedChange = {
                        onIntent(GlobalReadAloudSettingsIntent.SetSystemMediaCompat(it))
                    },
                )
            }
        }
    }
    OptionSheet(
        show = showBgSheet,
        onDismissRequest = { showBgSheet = false },
        title = stringResource(R.string.read_aloud_player_background),
    ) {
        listOf(
            ReadAloudBgMode.Solid to R.string.read_aloud_bg_solid,
            ReadAloudBgMode.Blur to R.string.read_aloud_bg_blur,
            ReadAloudBgMode.FlowingLight to R.string.read_aloud_bg_flowing_light,
            ReadAloudBgMode.Transparent to R.string.read_aloud_bg_transparent,
        ).forEach { (mode, labelRes) ->
            OptionCard(
                icon = Icons.Default.Check,
                text = stringResource(labelRes),
                onClick = {
                    showBgSheet = false
                    onIntent(GlobalReadAloudSettingsIntent.SetBgMode(mode))
                },
            )
        }
    }
}

@Composable
private fun GlobalSettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    summary: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            androidx.compose.material3.Text(
                text = title,
                style = LegadoTheme.typography.bodyMedium,
                color = colors.onSurface,
            )
            if (!summary.isNullOrBlank()) {
                androidx.compose.material3.Text(
                    text = summary,
                    modifier = Modifier.padding(top = 2.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        if (!trailing.isNullOrBlank()) {
            androidx.compose.material3.Text(
                text = trailing,
                modifier = Modifier.widthIn(max = 140.dp),
                style = LegadoTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (trailingIcon != null) {
            trailingIcon()
        } else {
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun GlobalSwitchRow(
    title: String,
    summary: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = LegadoTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            androidx.compose.material3.Text(
                text = title,
                style = LegadoTheme.typography.bodyMedium,
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
            )
            if (!summary.isNullOrBlank()) {
                androidx.compose.material3.Text(
                    text = summary,
                    modifier = Modifier.padding(top = 2.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = if (enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.38f),
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
    }
}

@Composable
private fun ConcurrencyRow(
    value: Int,
    onValueChange: (Int) -> Unit,
) {
    val min = ReadAloudSettings.TTS_CONCURRENCY_MIN
    val max = ReadAloudSettings.TTS_CONCURRENCY_MAX
    val clamped = value.coerceIn(min, max)
    val colors = LegadoTheme.colorScheme
    val decreaseLabel = stringResource(R.string.a11y_decrease)
    val increaseLabel = stringResource(R.string.a11y_increase)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            androidx.compose.material3.Text(
                text = stringResource(R.string.global_read_aloud_concurrency_title),
                style = LegadoTheme.typography.bodyMedium,
                color = colors.onSurface,
            )
            androidx.compose.material3.Text(
                text = stringResource(R.string.global_read_aloud_concurrency_summary),
                modifier = Modifier.padding(top = 2.dp),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 12.sp,
                color = colors.onSurfaceVariant,
            )
        }
        IconButton(
            onClick = { onValueChange(clamped - 1) },
            enabled = clamped > min,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .semantics { contentDescription = decreaseLabel },
        ) {
            Icon(
                imageVector = Icons.Default.Remove,
                contentDescription = null,
                tint = if (clamped > min) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.4f),
            )
        }
        androidx.compose.material3.Text(
            text = clamped.toString(),
            modifier = Modifier.sizeIn(minWidth = 28.dp),
            style = LegadoTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = colors.onSurface,
        )
        IconButton(
            onClick = { onValueChange(clamped + 1) },
            enabled = clamped < max,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(48.dp)
                .semantics { contentDescription = increaseLabel },
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = null,
                tint = if (clamped < max) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.4f),
            )
        }
    }
}

@Composable
private fun Text(
    text: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle,
    fontWeight: FontWeight? = null,
    fontSize: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    lineHeight: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
) {
    androidx.compose.material3.Text(
        text = text,
        modifier = modifier,
        style = style,
        fontWeight = fontWeight,
        fontSize = fontSize,
        lineHeight = lineHeight,
        color = color,
        maxLines = maxLines,
        overflow = overflow,
    )
}
