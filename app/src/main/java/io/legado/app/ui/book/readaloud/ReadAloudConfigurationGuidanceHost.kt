package io.legado.app.ui.book.readaloud

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import io.legado.app.R
import io.legado.app.model.ReadAloud
import io.legado.app.model.ReadAloudConfigurationIssue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest

/**
 * 朗读起播或合成因网关/密钥不可用而失败时，在任意朗读入口上方显示可执行的配置引导。
 * 宿主只挂一份，避免阅读页与播放浮层同时弹两条提示。
 */
@Composable
fun ReadAloudConfigurationGuidanceHost(
    onOpenGatewaySettings: () -> Unit,
    modifier: Modifier = Modifier,
    guidance: Flow<ReadAloudConfigurationIssue> = ReadAloud.configurationGuidance,
) {
    val resources = LocalResources.current
    val hostState = remember { SnackbarHostState() }
    val currentOpenGatewaySettings by rememberUpdatedState(onOpenGatewaySettings)
    LaunchedEffect(guidance, resources) {
        // 连续起播只保留最新提示，取消旧 showSnackbar，避免串行积压。
        guidance.collectLatest { issue ->
            val messageRes = when (issue) {
                ReadAloudConfigurationIssue.GatewayNotConfigured ->
                    R.string.read_aloud_gateway_guidance
                ReadAloudConfigurationIssue.ApiKeyInvalid ->
                    R.string.read_aloud_api_key_invalid_guidance
            }
            val result = hostState.showSnackbar(
                message = resources.getString(messageRes),
                actionLabel = resources.getString(R.string.read_aloud_guidance_configure),
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) {
                currentOpenGatewaySettings()
            }
        }
    }
    SnackbarHost(hostState = hostState, modifier = modifier)
}
