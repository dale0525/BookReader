package io.legado.app.ui.book.readaloud.cloudtts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.IconButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.legado.app.R
import io.legado.app.domain.model.readaloud.CloudTtsFishAudio
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.text.AppText

/**
 * Fish Audio 快捷配置卡：内嵌在云 TTS 页「引擎配置」Tab 顶部，即使引擎列表为空也恒常可见。
 * 输入 Key / 切换模型会经 CloudTtsViewModel 防抖落库（CloudTtsEngineRepository 加密存储），
 * 连接测试走极短文本直合成，浏览在线音色打开复用选择器（AddToPool 模式）。
 */
@Composable
internal fun FishAudioQuickConfigCard(
    fish: FishAudioQuickConfigUi,
    onIntent: (CloudTtsIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val isDark = LegadoTheme.isDark
    val cardContainer = if (isDark) colors.surfaceContainerLow else colors.surfaceContainerLowest
    val modelContainer = if (isDark) colors.surfaceContainerHigh else colors.surfaceContainerLow
    val insetContainer = if (isDark) colors.surfaceContainerHigh else colors.surfaceContainerLow
    val amberBg = if (isDark) Color(0xFF2A2210) else Color(0xFFFFF1CC)
    val amberBorder = if (isDark) Color(0xFF6B531D) else Color(0xFFD9A93F)
    val amberText = if (isDark) Color(0xFFF4C46A) else Color(0xFF6B4E00)
    val shape = RoundedCornerShape(16.dp)
    var showKey by remember { mutableStateOf(false) }
    val isCustomModel = fish.model !in CloudTtsFishAudio.MODELS
    var customModelText by remember { mutableStateOf(if (isCustomModel) fish.model else "") }
    LaunchedEffect(fish.model) {
        if (fish.model !in CloudTtsFishAudio.MODELS) {
            customModelText = fish.model
        } else if (!fish.customModelExpanded) {
            customModelText = ""
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(cardContainer)
            .border(1.dp, colors.outlineVariant, shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                AppText(
                    text = stringResource(R.string.fish_tts_title),
                    style = LegadoTheme.typography.titleLarge,
                    fontSize = 18.sp,
                    lineHeight = 24.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                AppText(
                    text = stringResource(R.string.fish_tts_subtitle),
                    modifier = Modifier.padding(top = 2.dp),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = colors.onSurfaceVariant,
                )
            }
            FishAudioStatusBadge(fish.status)
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppTextField(
                value = fish.baseUrl,
                onValueChange = { onIntent(CloudTtsIntent.UpdateFishAudioBaseUrl(it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fish_base_url_field"),
                label = stringResource(R.string.fish_tts_base_url_label),
                placeholderText = CloudTtsFishAudio.GATEWAY_BASE_URL_PLACEHOLDER,
                placeholder = {
                    AppText(
                        text = CloudTtsFishAudio.GATEWAY_BASE_URL_PLACEHOLDER,
                        style = LegadoTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                },
                singleLine = true,
            )
            AppText(
                text = stringResource(R.string.fish_tts_base_url_hint),
                modifier = Modifier.padding(horizontal = 4.dp),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = colors.onSurfaceVariant,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppTextField(
                value = fish.apiKey,
                onValueChange = { onIntent(CloudTtsIntent.UpdateFishAudioApiKey(it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("fish_api_key_field"),
                label = stringResource(R.string.fish_tts_api_key_label),
                singleLine = true,
                visualTransformation = if (showKey) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                trailingIcon = {
                    IconButton(
                        onClick = { showKey = !showKey },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .size(48.dp)
                            .testTag("fish_api_key_visibility"),
                    ) {
                        AppIcon(
                            imageVector = if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = stringResource(
                                if (showKey) R.string.fish_tts_hide_key else R.string.fish_tts_show_key
                            ),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                },
            )
            AppText(
                text = stringResource(R.string.fish_tts_api_key_hint),
                modifier = Modifier.padding(horizontal = 4.dp),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = colors.onSurfaceVariant,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppText(
                text = stringResource(R.string.fish_tts_model_title),
                style = LegadoTheme.typography.titleSmall,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FishAudioModelOption(
                    title = CloudTtsFishAudio.FREE_MODEL,
                    description = stringResource(R.string.fish_tts_model_free_desc),
                    badge = stringResource(R.string.fish_tts_model_free_badge),
                    selected = fish.model == CloudTtsFishAudio.FREE_MODEL,
                    onClick = {
                        onIntent(CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.FREE_MODEL))
                    },
                    containerColor = modelContainer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag("fish_model_free"),
                )
                FishAudioModelOption(
                    title = CloudTtsFishAudio.SECONDARY_FREE_MODEL,
                    description = stringResource(R.string.fish_tts_model_secondary_desc),
                    badge = stringResource(R.string.fish_tts_model_secondary_badge),
                    selected = fish.model == CloudTtsFishAudio.SECONDARY_FREE_MODEL,
                    onClick = {
                        onIntent(
                            CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.SECONDARY_FREE_MODEL)
                        )
                    },
                    containerColor = modelContainer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag("fish_model_secondary"),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FishAudioModelOption(
                    title = CloudTtsFishAudio.PAID_MODEL,
                    description = stringResource(R.string.fish_tts_model_paid_desc),
                    badge = null,
                    selected = fish.model == CloudTtsFishAudio.PAID_MODEL,
                    onClick = {
                        onIntent(CloudTtsIntent.SelectFishAudioModel(CloudTtsFishAudio.PAID_MODEL))
                    },
                    containerColor = modelContainer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag("fish_model_paid"),
                )
                FishAudioModelOption(
                    title = stringResource(R.string.fish_tts_model_custom_title),
                    description = stringResource(R.string.fish_tts_model_custom_desc),
                    badge = null,
                    selected = isCustomModel,
                    onClick = {
                        onIntent(CloudTtsIntent.SetFishAudioCustomModelExpanded(true))
                    },
                    containerColor = modelContainer,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag("fish_model_custom"),
                )
            }
            if (fish.customModelExpanded || isCustomModel) {
                AppTextField(
                    value = customModelText,
                    onValueChange = { raw ->
                        customModelText = raw
                        if (raw.isNotBlank()) {
                            onIntent(CloudTtsIntent.SelectFishAudioModel(raw))
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fish_custom_model_field"),
                    label = stringResource(R.string.fish_tts_model_custom_field_label),
                    placeholderText = CloudTtsFishAudio.FREE_MODEL,
                    singleLine = true,
                )
                if (customModelText.isBlank()) {
                    AppText(
                        text = stringResource(R.string.fish_tts_model_custom_empty_hint),
                        modifier = Modifier.padding(horizontal = 4.dp),
                        style = LegadoTheme.typography.labelSmall,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = colors.error,
                    )
                }
            }
            val paidSelected = fish.model == CloudTtsFishAudio.PAID_MODEL
            // 免费模型（含 -free 后缀）不产生余额计费，付费提示条只在付费/自定义非免费模型下展示。
            val showBillingHint = fish.model.isNotBlank() &&
                !CloudTtsFishAudio.isSlowFreeModel(fish.model)
            if (showBillingHint) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("fish_billing_hint")
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (paidSelected) amberBg else Color.Transparent)
                        .then(
                            if (paidSelected) {
                                Modifier.border(1.dp, amberBorder, RoundedCornerShape(12.dp))
                            } else {
                                Modifier
                            }
                        )
                        .padding(
                            horizontal = if (paidSelected) 10.dp else 2.dp,
                            vertical = if (paidSelected) 8.dp else 0.dp,
                        ),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    if (paidSelected) {
                        AppIcon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = amberText,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    AppText(
                        text = stringResource(R.string.fish_tts_billing_hint),
                        modifier = Modifier.weight(1f),
                        style = LegadoTheme.typography.labelSmall,
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = if (paidSelected) amberText else colors.onSurfaceVariant,
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(insetContainer)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            AppIcon(
                imageVector = Icons.Outlined.Info,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            AppText(
                text = stringResource(R.string.fish_tts_privacy_note),
                modifier = Modifier.weight(1f),
                style = LegadoTheme.typography.labelSmall,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = colors.onSurfaceVariant,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FishAudioActionButton(
                onClick = { onIntent(CloudTtsIntent.TestFishAudioConnection) },
                enabled = !fish.testing,
                icon = Icons.Default.WifiTethering,
                text = stringResource(
                    if (fish.testing) R.string.fish_tts_testing else R.string.fish_tts_test_connection
                ),
                containerColor = colors.secondaryContainer,
                contentColor = colors.onSecondaryContainer,
                modifier = Modifier
                    .weight(1f)
                    .testTag("fish_test_connection"),
            )
            FishAudioActionButton(
                onClick = { onIntent(CloudTtsIntent.OpenFishAudioVoiceBrowser) },
                text = stringResource(R.string.fish_tts_browse_voices),
                icon = Icons.Default.GraphicEq,
                containerColor = colors.primary,
                contentColor = colors.onPrimary,
                modifier = Modifier
                    .weight(1f)
                    .testTag("fish_browse_voices"),
            )
        }
    }
}

@Composable
private fun FishAudioStatusBadge(status: FishAudioQuickStatus) {
    val colors = LegadoTheme.colorScheme
    val label = stringResource(
        when (status) {
            FishAudioQuickStatus.Connected -> R.string.fish_tts_status_connected
            FishAudioQuickStatus.Configured -> R.string.fish_tts_status_configured
            FishAudioQuickStatus.NotConfigured -> R.string.fish_tts_status_not_configured
            FishAudioQuickStatus.InvalidKey -> R.string.fish_tts_status_invalid_key
        }
    )
    val container = when (status) {
        FishAudioQuickStatus.Connected -> colors.primaryContainer
        FishAudioQuickStatus.Configured -> colors.surfaceContainerHigh
        FishAudioQuickStatus.InvalidKey -> colors.errorContainer
        FishAudioQuickStatus.NotConfigured -> colors.surfaceContainerHigh
    }
    val content = when (status) {
        FishAudioQuickStatus.Connected -> colors.onPrimaryContainer
        FishAudioQuickStatus.Configured -> colors.onSurfaceVariant
        FishAudioQuickStatus.InvalidKey -> colors.onErrorContainer
        FishAudioQuickStatus.NotConfigured -> colors.onSurfaceVariant
    }
    val dot = when (status) {
        FishAudioQuickStatus.Connected -> colors.primary
        FishAudioQuickStatus.Configured -> colors.outline
        FishAudioQuickStatus.InvalidKey -> colors.error
        FishAudioQuickStatus.NotConfigured -> colors.outline
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(container)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dot),
        )
        AppText(
            text = label,
            style = LegadoTheme.typography.labelMedium,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = content,
        )
    }
}

@Composable
private fun FishAudioModelOption(
    title: String,
    description: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit,
    containerColor: Color,
    modifier: Modifier = Modifier,
) {
    val colors = LegadoTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    val background = if (selected) colors.primaryContainer.copy(alpha = 0.35f) else containerColor
    val borderColor = if (selected) colors.primary else colors.outlineVariant
    val borderWidth = if (selected) 2.dp else 1.dp
    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 64.dp)
            .clip(shape)
            .background(background)
            .border(borderWidth, borderColor, shape)
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val slashIndex = title.lastIndexOf('/')
        if (slashIndex >= 0) {
            // 模型名分两行展示：命名空间弱化、模型本体完整可读，窄屏也不截断省略。
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                AppText(
                    text = title.substring(0, slashIndex + 1),
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
                AppText(
                    text = title.substring(slashIndex + 1),
                    style = LegadoTheme.typography.labelLarge,
                    fontSize = 14.sp,
                    lineHeight = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 2,
                )
            }
        } else {
            AppText(
                text = title,
                style = LegadoTheme.typography.titleSmall,
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 2,
            )
        }
        if (badge != null) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.primary)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                AppText(
                    text = badge,
                    style = LegadoTheme.typography.labelSmall,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.onPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        AppText(
            text = description,
            style = LegadoTheme.typography.labelSmall,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun FishAudioActionButton(
    onClick: () -> Unit,
    text: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = LegadoTheme.colorScheme
    val resolvedContainer = if (enabled) containerColor else colors.surfaceContainerHigh
    val resolvedContent = if (enabled) contentColor else colors.onSurfaceVariant
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .background(resolvedContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AppIcon(
                imageVector = icon,
                contentDescription = null,
                tint = resolvedContent,
                modifier = Modifier.size(18.dp),
            )
            AppText(
                text = text,
                style = LegadoTheme.typography.labelLarge,
                fontSize = 14.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.Medium,
                color = resolvedContent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
