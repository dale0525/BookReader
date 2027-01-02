package io.legado.app.ui.book.readaloud.global

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.legado.app.ui.book.readaloud.rememberUnifiedVoicePickerData
import kotlinx.collections.immutable.toImmutableSet
import org.koin.androidx.compose.koinViewModel

@Composable
fun GlobalDefaultCastingRouteScreen(
    onBack: () -> Unit,
    onOpenGlobalSettings: () -> Unit,
) {
    val viewModel: GlobalDefaultCastingViewModel = koinViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pickerData = rememberUnifiedVoicePickerData(bookUrl = "", bookTtsEngine = null)
    GlobalDefaultCastingScreen(
        state = state,
        onIntent = viewModel::onIntent,
        effects = viewModel.effects,
        onBack = onBack,
        onOpenGlobalSettings = onOpenGlobalSettings,
        fishEngine = pickerData.fishEngine,
        configuredEngineIds = pickerData.configuredEngineIds.toImmutableSet(),
    )
}
